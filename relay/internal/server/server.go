// Package server implements the AudioDrop Relay v1 (ARP/1) TLS relay server.
//
// A Server accepts TLS/TCP connections, authenticates each connection with a
// relay token (see internal/token), tracks rooms, streams and subscriptions,
// and forwards MEDIA frames from publishers to their subscribers without
// touching the Opus payload or the 14-byte AudioDrop v2 header.
package server

import (
	"context"
	"crypto/rand"
	"crypto/tls"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"os"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unicode/utf8"

	"google.golang.org/protobuf/proto"

	"github.com/sheenling/AudioDrop/relay/internal/pb"
	"github.com/sheenling/AudioDrop/relay/internal/tlsutil"
	"github.com/sheenling/AudioDrop/relay/internal/token"
	"github.com/sheenling/AudioDrop/relay/internal/wire"
)

// Default timing parameters (overridable through Options for tests).
const (
	DefaultHeartbeat        = 5 * time.Second
	DefaultIdleTimeout      = 20 * time.Second
	DefaultAuthTimeout      = 10 * time.Second
	DefaultHandshakeTimeout = 10 * time.Second
	DefaultWriteTimeout     = 10 * time.Second
	DefaultMediaQueueSize   = 40

	// errorFlushTimeout bounds the write of the final ERROR frame(s) so a stuck
	// peer cannot delay closing indefinitely.
	errorFlushTimeout = 2 * time.Second
)

// Options carries optional server tuning. Zero values mean use the default.
type Options struct {
	Limits           Limits
	Heartbeat        time.Duration
	IdleTimeout      time.Duration
	AuthTimeout      time.Duration
	HandshakeTimeout time.Duration
	WriteTimeout     time.Duration
	MediaQueueSize   int
	Logger           *slog.Logger
}

func (o Options) normalized() Options {
	o.Limits = o.Limits.WithDefaults()
	if o.Heartbeat <= 0 {
		o.Heartbeat = DefaultHeartbeat
	}
	if o.IdleTimeout <= 0 {
		o.IdleTimeout = DefaultIdleTimeout
	}
	if o.AuthTimeout <= 0 {
		o.AuthTimeout = DefaultAuthTimeout
	}
	if o.HandshakeTimeout <= 0 {
		o.HandshakeTimeout = DefaultHandshakeTimeout
	}
	if o.WriteTimeout <= 0 {
		o.WriteTimeout = DefaultWriteTimeout
	}
	if o.MediaQueueSize <= 0 {
		o.MediaQueueSize = DefaultMediaQueueSize
	}
	if o.Logger == nil {
		o.Logger = slog.New(slog.NewTextHandler(os.Stderr, nil))
	}
	return o
}

type peerKey struct {
	room     string
	identity string
}

type room struct {
	name       string
	conns      map[*conn]struct{}
	streams    map[uint32]*stream
	publishers int
}

type stream struct {
	id    uint32
	info  *pb.StreamInfo
	owner *conn
	subs  map[*conn]struct{}
}

// Server is the relay server core.
type Server struct {
	limits    Limits
	tlsConfig *tls.Config
	key       []byte
	opts      Options
	log       *slog.Logger

	mu            sync.RWMutex
	conns         map[*conn]struct{}
	rooms         map[string]*room
	peers         map[peerKey]*conn
	closedDropped map[uint64]uint64
	sessionSeq    atomic.Uint64

	lnMu           sync.Mutex
	ln             net.Listener
	shutdown       atomic.Bool
	shutdownCtx    context.Context
	shutdownCancel context.CancelFunc
	rejectSem      chan struct{} // bounds concurrent over-limit rejection handshakes
	wg             sync.WaitGroup
}

// maxConcurrentRejects bounds over-limit TLS rejections (connections accepted while
// max_clients is already full). Each needs a goroutine and socket for up to the handshake
// timeout; unbounded, a flood of extra connections could exhaust the process fd limit.
const maxConcurrentRejects = 16

// New creates a Server from an already loaded TLS certificate and token key.
func New(limits Limits, cert tls.Certificate, tokenKey []byte, opts Options) (*Server, error) {
	if len(tokenKey) != token.KeySize {
		return nil, fmt.Errorf("server: token key must be %d bytes", token.KeySize)
	}
	if len(cert.Certificate) == 0 {
		return nil, errors.New("server: TLS certificate is required")
	}
	opts.Limits = limits
	opts = opts.normalized()
	var seed [8]byte
	if _, err := rand.Read(seed[:]); err != nil {
		return nil, fmt.Errorf("server: random seed: %w", err)
	}
	shutdownCtx, shutdownCancel := context.WithCancel(context.Background())
	s := &Server{
		limits:         opts.Limits,
		tlsConfig:      tlsutil.ServerConfig(cert),
		key:            append([]byte(nil), tokenKey...),
		opts:           opts,
		log:            opts.Logger,
		conns:          make(map[*conn]struct{}),
		rooms:          make(map[string]*room),
		peers:          make(map[peerKey]*conn),
		closedDropped:  make(map[uint64]uint64),
		shutdownCtx:    shutdownCtx,
		shutdownCancel: shutdownCancel,
		rejectSem:      make(chan struct{}, maxConcurrentRejects),
	}
	s.sessionSeq.Store(binary.LittleEndian.Uint64(seed[:]) & 0x7FFFFFFFFFFFFFFF)
	return s, nil
}

// NewFromConfig loads the certificate, private key and token key referenced by
// cfg and returns a ready Server. Nothing else is read from disk after this.
func NewFromConfig(cfg *Config, opts Options) (*Server, error) {
	if cfg == nil {
		return nil, errors.New("server: nil config")
	}
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	cert, err := tls.LoadX509KeyPair(cfg.CertFile, cfg.KeyFile)
	if err != nil {
		return nil, fmt.Errorf("server: load TLS certificate: %w", err)
	}
	key, err := token.LoadKeyFile(cfg.TokenKeyFile)
	if err != nil {
		return nil, fmt.Errorf("server: load token key: %w", err)
	}
	opts.Limits = cfg.Limits
	return New(cfg.Limits, cert, key, opts)
}

// Limits returns the effective limits.
func (s *Server) Limits() Limits { return s.limits }

// Serve accepts connections on ln until ln is closed or Shutdown is called.
// It does not return until the accept loop stops; connection goroutines drain
// in the background and are awaited by Shutdown.
func (s *Server) Serve(ln net.Listener) error {
	s.lnMu.Lock()
	if s.shutdown.Load() {
		s.lnMu.Unlock()
		_ = ln.Close()
		return errors.New("server: shutting down")
	}
	s.ln = ln
	s.lnMu.Unlock()

	s.log.Info("relay listening", "addr", ln.Addr().String(),
		"max_clients", s.limits.MaxClients, "max_rooms", s.limits.MaxRooms,
		"max_clients_per_room", s.limits.MaxClientsPerRoom,
		"max_publishers_per_room", s.limits.MaxPublishersPerRoom,
		"max_streams_per_room", s.limits.MaxStreamsPerRoom,
		"max_streams_per_client", s.limits.MaxStreamsPerClient,
		"max_subs_per_client", s.limits.MaxSubsPerClient)

	for {
		raw, err := ln.Accept()
		if err != nil {
			if errors.Is(err, net.ErrClosed) || s.shutdown.Load() {
				return nil
			}
			var ne net.Error
			if errors.As(err, &ne) && ne.Timeout() {
				continue
			}
			return err
		}
		if tc, ok := raw.(*net.TCPConn); ok {
			// Small control frames and real-time media should not wait for
			// Nagle coalescing.
			_ = tc.SetNoDelay(true)
		}
		if !s.acceptConn(raw) {
			s.rejectOverLimitAsync(raw)
		}
	}
}

// rejectOverLimitAsync runs rejectOverLimit on a bounded slot, or closes the socket right away
// when maxConcurrentRejects rejections are already in flight. Rejections are tracked in s.wg and
// their handshake context is cancelled by Shutdown (shutdownCtx).
func (s *Server) rejectOverLimitAsync(raw net.Conn) {
	if s.shutdown.Load() {
		_ = raw.Close()
		return
	}
	select {
	case s.rejectSem <- struct{}{}:
	default:
		_ = raw.Close()
		return
	}
	s.wg.Add(1)
	go func() {
		defer s.wg.Done()
		defer func() { <-s.rejectSem }()
		s.rejectOverLimit(raw)
	}()
}

// acceptConn reserves a client slot for raw. It returns false when the global
// max_clients limit is already reached (the caller then rejects the socket
// with ERROR{LIMIT_EXCEEDED}).
func (s *Server) acceptConn(raw net.Conn) bool {
	s.mu.Lock()
	if s.shutdown.Load() || len(s.conns) >= s.limits.MaxClients {
		s.mu.Unlock()
		if s.shutdown.Load() {
			_ = raw.Close()
			return true
		}
		return false
	}
	c := newConn(s, raw)
	s.conns[c] = struct{}{}
	s.wg.Add(1)
	s.mu.Unlock()
	go c.run()
	return true
}

// rejectOverLimit completes the TLS handshake (bounded by the handshake
// timeout) and sends ERROR{LIMIT_EXCEEDED} before closing.
func (s *Server) rejectOverLimit(raw net.Conn) {
	defer raw.Close()
	remote := remoteString(raw.RemoteAddr())
	tlsConn := tls.Server(raw, s.tlsConfig)
	ctx, cancel := context.WithTimeout(s.shutdownCtx, s.opts.HandshakeTimeout)
	err := tlsConn.HandshakeContext(ctx)
	cancel()
	if err != nil {
		s.log.Warn("rejected connection over max_clients (handshake failed)", "remote", remote, "err", err)
		return
	}
	frame := errorFrame(pb.Error_LIMIT_EXCEEDED, "server max_clients limit reached")
	_ = tlsConn.SetWriteDeadline(time.Now().Add(errorFlushTimeout))
	if _, err := tlsConn.Write(frame); err == nil {
		// Half-close and briefly drain the peer's pending bytes (typically its
		// AUTH frame). Closing a socket that still has unread data sends a TCP
		// RST, which can make the peer lose the ERROR frame before it reads it.
		_ = tlsConn.CloseWrite()
		_ = tlsConn.SetReadDeadline(time.Now().Add(errorFlushTimeout))
		buf := make([]byte, 512)
		for i := 0; i < 8; i++ {
			if _, rerr := tlsConn.Read(buf); rerr != nil {
				break
			}
		}
	}
	_ = tlsConn.Close()
	s.log.Warn("rejected connection over max_clients", "remote", remote, "code", pb.Error_LIMIT_EXCEEDED.String())
}

// Shutdown stops accepting new connections, closes every live connection and
// waits for the connection goroutines to finish or ctx to expire.
func (s *Server) Shutdown(ctx context.Context) error {
	s.shutdown.Store(true)
	if s.shutdownCancel != nil {
		s.shutdownCancel() // aborts in-flight over-limit rejection handshakes
	}
	s.lnMu.Lock()
	if s.ln != nil {
		_ = s.ln.Close()
	}
	s.lnMu.Unlock()

	s.mu.RLock()
	conns := make([]*conn, 0, len(s.conns))
	for c := range s.conns {
		conns = append(conns, c)
	}
	s.mu.RUnlock()
	for _, c := range conns {
		c.forceClose()
	}
	done := make(chan struct{})
	go func() {
		s.wg.Wait()
		close(done)
	}()
	select {
	case <-done:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

// Stats is a point-in-time snapshot of server counters.
type Stats struct {
	Connections  int    // live TCP connections including pre-auth ones
	Rooms        int    // rooms with at least one authenticated client
	DroppedTotal uint64 // media frames dropped because a subscriber queue was full
}

// Stats returns a snapshot of the server counters.
func (s *Server) Stats() Stats {
	s.mu.RLock()
	defer s.mu.RUnlock()
	st := Stats{Connections: len(s.conns), Rooms: len(s.rooms)}
	for c := range s.conns {
		st.DroppedTotal += c.dropped.Load()
	}
	for _, d := range s.closedDropped {
		st.DroppedTotal += d
	}
	return st
}

// DroppedForSession returns how many media frames were dropped for the
// connection identified by sessionID (the Welcome.session_id). It also works
// shortly after the connection closed.
func (s *Server) DroppedForSession(sessionID uint64) uint64 {
	s.mu.RLock()
	defer s.mu.RUnlock()
	for c := range s.conns {
		if c.sessionID == sessionID {
			return c.dropped.Load()
		}
	}
	return s.closedDropped[sessionID]
}

// RoomCounts returns (clients, streams, publishers) for a room; used by tests.
func (s *Server) RoomCounts(name string) (clients, streams, publishers int, ok bool) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	r := s.rooms[name]
	if r == nil {
		return 0, 0, 0, false
	}
	return len(r.conns), len(r.streams), r.publishers, true
}

// register places an authenticated connection into its room, replacing any
// existing connection for the same (room, identity). It enqueues WELCOME
// before releasing the lock so no event or media frame can overtake it.
func (s *Server) register(c *conn, req *pb.AuthRequest, claims token.Claims) bool {
	key := peerKey{room: claims.Room, identity: claims.ID}
	s.mu.Lock()
	defer s.mu.Unlock()

	if old := s.peers[key]; old != nil && old != c {
		s.detachLocked(old, pb.StreamEvent_GONE)
		old.fail(pb.Error_REPLACED, "replaced by a newer connection")
		s.log.Info("connection replaced", "room", claims.Room, "identity", MaskIdentity(claims.ID),
			"old_session", old.sessionID, "new_session", c.sessionID)
	}

	r := s.rooms[claims.Room]
	if r == nil {
		if len(s.rooms) >= s.limits.MaxRooms {
			c.fail(pb.Error_LIMIT_EXCEEDED, "max_rooms limit reached")
			return false
		}
		r = &room{
			name:    claims.Room,
			conns:   make(map[*conn]struct{}),
			streams: make(map[uint32]*stream),
		}
		s.rooms[claims.Room] = r
	} else if len(r.conns) >= s.limits.MaxClientsPerRoom {
		c.fail(pb.Error_LIMIT_EXCEEDED, "max_clients_per_room limit reached")
		return false
	}

	c.room = r
	c.identity = claims.ID
	c.device = sanitizeDevice(req.GetDevice())
	c.grants = &pb.Grants{Pub: claims.Pub, Sub: claims.Sub}
	c.authed = true
	r.conns[c] = struct{}{}
	s.peers[key] = c

	welcome := &pb.Welcome{
		SessionId:     c.sessionID,
		HeartbeatMs:   uint32(s.opts.Heartbeat / time.Millisecond),
		MaxFrameBytes: wire.MaxFrameBytes,
		Grants:        c.grants,
		Streams:       r.streamListLocked(),
		Peers:         r.peerListLocked(c),
	}
	if err := c.sendProto(wire.TypeWelcome, welcome); err != nil {
		// WELCOME does not fit in one control frame (huge identity or room state): fail the
		// connection instead of leaving a phantom authenticated client in the room that never
		// receives WELCOME.
		s.log.Error("WELCOME too large", "session", c.sessionID, "err", err)
		s.detachLocked(c, pb.StreamEvent_GONE)
		c.fail(pb.Error_INTERNAL, "WELCOME does not fit in a control frame")
		return false
	}

	s.log.Info("client authenticated", "session", c.sessionID, "room", r.name,
		"identity", MaskIdentity(c.identity), "device", c.device,
		"grants", grantsString(c.grants),
		"room_clients", len(r.conns), "room_publishers", r.publishers, "room_streams", len(r.streams))
	return true
}

// detachLocked removes c from its room, frees its streams (broadcasting kind
// for each), drops its subscriptions and forgets its (room, identity) slot.
// It is idempotent and must be called with s.mu held for writing.
func (s *Server) detachLocked(c *conn, kind pb.StreamEvent_Kind) {
	if c.detached {
		return
	}
	c.detached = true
	r := c.room
	if r == nil {
		return
	}
	s.log.Info("detaching connection", "session", c.sessionID, "room", r.name,
		"identity", MaskIdentity(c.identity), "reason", kind.String(),
		"streams", len(c.streams), "subs", len(c.subs))
	for _, st := range c.streams {
		c.removeStreamLocked(st, kind)
	}
	// Subscriptions held by c on other publishers' streams.
	for id := range c.subs {
		if st := r.streams[id]; st != nil {
			delete(st.subs, c)
		}
	}
	c.subs = make(map[uint32]struct{})

	delete(r.conns, c)
	key := peerKey{room: r.name, identity: c.identity}
	if s.peers[key] == c {
		delete(s.peers, key)
	}
	if len(r.conns) == 0 {
		delete(s.rooms, r.name)
		s.log.Info("room empty", "room", r.name)
	} else {
		s.log.Info("room updated", "room", r.name, "room_clients", len(r.conns),
			"room_publishers", r.publishers, "room_streams", len(r.streams))
	}
}

// removeStreamLocked removes one stream owned by c, purges subscriptions to
// it (so a later stream reusing the id is never auto-subscribed) and
// broadcasts kind to the other peers in the room. s.mu must be held.
func (c *conn) removeStreamLocked(st *stream, kind pb.StreamEvent_Kind) {
	r := c.room
	delete(c.streams, st.id)
	delete(r.streams, st.id)
	for sub := range st.subs {
		delete(sub.subs, st.id)
	}
	st.subs = nil
	if len(c.streams) == 0 && r.publishers > 0 {
		r.publishers--
	}
	r.broadcastLocked(c, wire.TypeStreamEvent, &pb.StreamEvent{
		Kind:     kind,
		StreamId: st.id,
		Identity: c.identity,
	})
	c.srv.log.Info("stream removed", "session", c.sessionID, "room", r.name,
		"identity", MaskIdentity(c.identity), "stream_id", st.id, "reason", kind.String(),
		"room_streams", len(r.streams), "room_publishers", r.publishers)
}

// broadcastLocked enqueues a control message to every connection in r except
// `except`. s.mu must be held (read or write) so room membership is stable.
// A body that would exceed wire.MaxFrameBytes is dropped instead of breaking
// every recipient's framing (WELCOME/STREAM_EVENT carry stream metadata).
func (r *room) broadcastLocked(except *conn, typ byte, msg proto.Message) {
	body, err := proto.Marshal(msg)
	if err != nil {
		return
	}
	if len(body)+1 > wire.MaxFrameBytes {
		return
	}
	frame := wire.BuildFrame(typ, body)
	for c := range r.conns {
		if c != except {
			c.sendControl(frame)
		}
	}
}

func (r *room) streamListLocked() []*pb.StreamInfo {
	if len(r.streams) == 0 {
		return nil
	}
	ids := make([]uint32, 0, len(r.streams))
	for id := range r.streams {
		ids = append(ids, id)
	}
	sort.Slice(ids, func(i, j int) bool { return ids[i] < ids[j] })
	out := make([]*pb.StreamInfo, 0, len(ids))
	for _, id := range ids {
		out = append(out, proto.Clone(r.streams[id].info).(*pb.StreamInfo))
	}
	return out
}

func (r *room) peerListLocked(self *conn) []*pb.PeerInfo {
	others := make([]*conn, 0, len(r.conns))
	for c := range r.conns {
		if c != self {
			others = append(others, c)
		}
	}
	sort.Slice(others, func(i, j int) bool { return others[i].identity < others[j].identity })
	out := make([]*pb.PeerInfo, 0, len(others))
	for _, c := range others {
		out = append(out, &pb.PeerInfo{
			Identity: c.identity,
			Device:   c.device,
			Grants:   &pb.Grants{Pub: c.grants.Pub, Sub: c.grants.Sub},
		})
	}
	return out
}

// allocStreamIDLocked returns the lowest free room-local stream id in
// [1, 65535], or 0 when the room is full.
func (r *room) allocStreamIDLocked() uint32 {
	for id := uint32(1); id <= 65535; id++ {
		if r.streams[id] == nil {
			return id
		}
	}
	return 0
}

// MaskIdentity returns a log-safe masked form of a client identity (for
// example "phone-1" becomes "ph***").
func MaskIdentity(id string) string {
	if id == "" {
		return "***"
	}
	r := []rune(id)
	if len(r) <= 2 {
		return string(r[:1]) + "***"
	}
	return string(r[:2]) + "***"
}

// sanitizeDevice trims a device description and bounds its length.
func sanitizeDevice(device string) string {
	device = strings.TrimSpace(device)
	if utf8.RuneCountInString(device) <= 64 {
		return device
	}
	r := []rune(device)
	return string(r[:64])
}

func grantsString(g *pb.Grants) string {
	if g == nil {
		return "none"
	}
	switch {
	case g.Pub && g.Sub:
		return "pub,sub"
	case g.Pub:
		return "pub"
	case g.Sub:
		return "sub"
	default:
		return "none"
	}
}

func remoteString(addr net.Addr) string {
	if addr == nil {
		return ""
	}
	return addr.String()
}

func errorFrame(code pb.Error_Code, msg string) []byte {
	body, err := proto.Marshal(&pb.Error{Code: code, Message: msg})
	if err != nil {
		// proto.Marshal of this message cannot fail.
		body = nil
	}
	return wire.BuildFrame(wire.TypeError, body)
}

func isClosedOrEOF(err error) bool {
	return errors.Is(err, io.EOF) || errors.Is(err, net.ErrClosed)
}
