package server

import (
	"bufio"
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"net"
	"sync"
	"sync/atomic"
	"time"
	"unicode/utf8"

	"google.golang.org/protobuf/proto"

	"github.com/sheenling/AudioDrop/relay/internal/pb"
	"github.com/sheenling/AudioDrop/relay/internal/token"
	"github.com/sheenling/AudioDrop/relay/internal/version"
	"github.com/sheenling/AudioDrop/relay/internal/wire"
)

// conn is one TCP/TLS connection. Its reader (run) owns protocol state
// transitions; a dedicated writer goroutine drains the outbound queues so a
// slow subscriber never blocks a publisher or another subscriber.
type conn struct {
	srv       *Server
	raw       net.Conn
	tls       *tls.Conn
	br        *bufio.Reader
	remote    string
	sessionID uint64

	// Protocol state, only touched by the reader goroutine and, for detach,
	// under srv.mu.
	authed   bool
	room     *room
	identity string
	device   string
	grants   *pb.Grants
	streams  map[uint32]*stream
	subs     map[uint32]struct{}
	detached bool

	// Outbound queues (see queue.go).
	qmu        sync.Mutex
	qcond      *sync.Cond
	ctrl       [][]byte
	mediaRing  [][]byte
	mediaHead  int
	mediaCount int
	mediaCap   int
	closing    bool
	closingAt  time.Time // when closing was set; bounds the whole ERROR flush (qmu)
	qclosed    bool
	dropped    atomic.Uint64

	done       chan struct{}
	writerDone chan struct{} // non-nil once writeLoop has been started
	cleanOnce  sync.Once
	lastRecv   atomic.Int64
	pingSeq    atomic.Uint64
}

func newConn(s *Server, raw net.Conn) *conn {
	remote := ""
	if raw != nil {
		remote = remoteString(raw.RemoteAddr())
	}
	// The TLS wrapper is created here (before the conn is published to s.conns) so
	// forceClose/Shutdown can safely read c.tls from another goroutine.
	var tlsConn *tls.Conn
	if raw != nil {
		tlsConn = tls.Server(raw, s.tlsConfig)
	}
	c := &conn{
		srv:       s,
		raw:       raw,
		tls:       tlsConn,
		remote:    remote,
		sessionID: s.sessionSeq.Add(1),
		streams:   make(map[uint32]*stream),
		subs:      make(map[uint32]struct{}),
		mediaCap:  s.opts.MediaQueueSize,
		done:      make(chan struct{}),
	}
	c.mediaRing = make([][]byte, c.mediaCap)
	c.qcond = sync.NewCond(&c.qmu)
	return c
}

// run performs the TLS handshake, authentication and then the frame loop. Its
// deferred cleanup is the single idempotent close path.
func (c *conn) run() {
	defer c.srv.wg.Done()
	defer c.cleanup()

	s := c.srv
	tlsConn := c.tls
	if tlsConn == nil {
		tlsConn = tls.Server(c.raw, s.tlsConfig)
		c.tls = tlsConn
	}
	ctx, cancel := context.WithTimeout(context.Background(), s.opts.HandshakeTimeout)
	err := tlsConn.HandshakeContext(ctx)
	cancel()
	if err != nil {
		s.log.Debug("tls handshake failed", "remote", c.remote, "err", err)
		return
	}
	c.br = bufio.NewReaderSize(tlsConn, 32*1024)

	// The writer runs from here on so authentication failures can be reported
	// as ERROR frames.
	c.writerDone = make(chan struct{})
	go c.writeLoop()

	if !c.authenticate() {
		return
	}
	c.lastRecv.Store(time.Now().UnixNano())
	go c.heartbeatLoop()
	c.readLoop()
}

// authenticate reads and validates the mandatory first AUTH frame within the
// auth window (measured from the completed TLS handshake). On failure it has
// already queued the appropriate ERROR frame and returns false.
func (c *conn) authenticate() bool {
	s := c.srv
	_ = c.tls.SetReadDeadline(time.Now().Add(s.opts.AuthTimeout))

	fr, err := wire.ReadFrame(c.br, wire.MaxFrameBytes)
	if err != nil {
		switch {
		case wire.IsTimeout(err):
			c.fail(pb.Error_AUTH_TIMEOUT, "no AUTH frame within the auth window")
		case errors.Is(err, wire.ErrLengthZero), errors.Is(err, wire.ErrFrameTooLarge):
			c.fail(pb.Error_BAD_REQUEST, err.Error())
		default:
			s.log.Debug("connection closed before AUTH", "remote", c.remote, "err", err)
		}
		return false
	}
	if fr.Type != wire.TypeAuth {
		c.fail(pb.Error_BAD_REQUEST, "first frame must be AUTH")
		return false
	}
	var req pb.AuthRequest
	if err := proto.Unmarshal(fr.Body, &req); err != nil {
		c.fail(pb.Error_BAD_REQUEST, "malformed AuthRequest")
		return false
	}

	claims, err := token.Parse(s.key, req.GetToken(), time.Now())
	if err != nil {
		s.log.Warn("auth failed", "remote", c.remote, "reason", err.Error(),
			"claimed_room", req.GetRoom(), "claimed_identity", MaskIdentity(req.GetIdentity()))
		c.fail(pb.Error_AUTH_FAILED, "authentication failed: "+err.Error())
		return false
	}
	if req.GetRoom() != "" && req.GetRoom() != claims.Room {
		s.log.Warn("auth failed", "remote", c.remote, "reason", "room mismatch",
			"room", claims.Room, "identity", MaskIdentity(claims.ID))
		c.fail(pb.Error_AUTH_FAILED, "authentication failed: room does not match token")
		return false
	}
	if req.GetIdentity() != "" && req.GetIdentity() != claims.ID {
		s.log.Warn("auth failed", "remote", c.remote, "reason", "identity mismatch",
			"room", claims.Room, "identity", MaskIdentity(claims.ID))
		c.fail(pb.Error_AUTH_FAILED, "authentication failed: identity does not match token")
		return false
	}
	// The offered protocol range must contain the server's protocol version.
	if req.GetProtoMin() > version.Protocol || req.GetProtoMax() < version.Protocol {
		s.log.Warn("auth failed", "remote", c.remote, "reason", "unsupported protocol range",
			"room", claims.Room, "identity", MaskIdentity(claims.ID),
			"proto_min", req.GetProtoMin(), "proto_max", req.GetProtoMax())
		c.fail(pb.Error_UNSUPPORTED, fmt.Sprintf("unsupported protocol range [%d,%d]; server speaks %d",
			req.GetProtoMin(), req.GetProtoMax(), version.Protocol))
		return false
	}

	// Auth deadline no longer applies; the heartbeat loop owns liveness now.
	_ = c.tls.SetReadDeadline(time.Time{})
	return s.register(c, &req, claims)
}

// readLoop processes frames until the connection closes or a fatal protocol
// error is raised.
func (c *conn) readLoop() {
	for {
		fr, err := wire.ReadFrame(c.br, wire.MaxFrameBytes)
		if err != nil {
			if c.isClosing() {
				return
			}
			switch {
			case errors.Is(err, wire.ErrLengthZero), errors.Is(err, wire.ErrFrameTooLarge):
				c.fail(pb.Error_BAD_REQUEST, err.Error())
			case wire.IsTimeout(err):
				c.fail(pb.Error_TIMEOUT, "read deadline exceeded")
			default:
				if !isClosedOrEOF(err) {
					c.srv.log.Debug("read ended", "session", c.sessionID, "err", err)
				}
			}
			return
		}
		// Any complete frame proves the client is alive.
		c.lastRecv.Store(time.Now().UnixNano())
		if c.isClosing() {
			return
		}
		c.handleFrame(fr)
		if c.isClosing() {
			return
		}
	}
}

func (c *conn) handleFrame(fr wire.Frame) {
	switch fr.Type {
	case wire.TypePublishReq:
		var m pb.PublishRequest
		if err := proto.Unmarshal(fr.Body, &m); err != nil {
			c.fail(pb.Error_BAD_REQUEST, "malformed PublishRequest")
			return
		}
		c.handlePublish(&m)
	case wire.TypeSubscribe:
		var m pb.Subscribe
		if err := proto.Unmarshal(fr.Body, &m); err != nil {
			c.fail(pb.Error_BAD_REQUEST, "malformed Subscribe")
			return
		}
		c.handleSubscribe(&m)
	case wire.TypeUnpublish:
		var m pb.Unpublish
		if err := proto.Unmarshal(fr.Body, &m); err != nil {
			c.fail(pb.Error_BAD_REQUEST, "malformed Unpublish")
			return
		}
		c.handleUnpublish(&m)
	case wire.TypePing:
		var m pb.Ping
		if err := proto.Unmarshal(fr.Body, &m); err != nil {
			c.fail(pb.Error_BAD_REQUEST, "malformed Ping")
			return
		}
		_ = c.sendProto(wire.TypePong, &pb.Pong{Nonce: m.GetNonce()})
	case wire.TypePong:
		var m pb.Pong
		if err := proto.Unmarshal(fr.Body, &m); err != nil {
			c.fail(pb.Error_BAD_REQUEST, "malformed Pong")
			return
		}
		// Receiving the PONG already refreshed lastRecv; nothing else to do.
	case wire.TypeMedia:
		c.handleMedia(fr)
	case wire.TypeAuth:
		c.fail(pb.Error_PROTOCOL_ERROR, "duplicate AUTH frame")
	case wire.TypeWelcome, wire.TypePublishResult, wire.TypeStreamEvent, wire.TypeError:
		c.fail(pb.Error_PROTOCOL_ERROR, "unexpected server-to-client frame "+wire.TypeName(fr.Type))
	default:
		// Unknown non-media frame types are ignored for forward compatibility.
		c.srv.log.Debug("ignoring unknown frame type", "session", c.sessionID, "type", fr.Type)
	}
}

// Protocol limits for publish metadata. Clients truncate labels to 48 bytes; the server accepts
// a little more but must keep every control frame inside wire.MaxFrameBytes.
const (
	maxPublishLabelBytes      = 255
	maxPublishSourceKindBytes = 64
)

// validatePublishRequest returns an empty string when m is acceptable, or a
// PUBLISH_ERR reason otherwise.
func validatePublishRequest(m *pb.PublishRequest) string {
	switch {
	case m.GetCodec() != pb.Codec_CODEC_OPUS:
		return "unsupported codec (only CODEC_OPUS is supported)"
	case m.GetSampleRate() != 48000:
		return "sample_rate must be 48000"
	case m.GetChannels() != 1 && m.GetChannels() != 2:
		return "channels must be 1 or 2"
	case m.GetFrameMs() != 10 && m.GetFrameMs() != 20:
		return "frame_ms must be 10 or 20"
	case m.GetBitrateBps() < 6000 || m.GetBitrateBps() > 256000:
		return "bitrate_bps must be in [6000, 256000]"
	// label / source_kind are copied into StreamInfo, which is embedded in WELCOME and
	// STREAM_EVENT control frames (bounded to wire.MaxFrameBytes = 16384). Without a bound an
	// oversized label would make every subscriber's control frame oversize and break the room.
	case len(m.GetLabel()) > maxPublishLabelBytes:
		return fmt.Sprintf("label must be at most %d bytes", maxPublishLabelBytes)
	case !utf8.ValidString(m.GetLabel()):
		return "label must be valid UTF-8"
	case len(m.GetSourceKind()) > maxPublishSourceKindBytes:
		return fmt.Sprintf("source_kind must be at most %d bytes", maxPublishSourceKindBytes)
	case !utf8.ValidString(m.GetSourceKind()):
		return "source_kind must be valid UTF-8"
	}
	return ""
}

func (c *conn) handlePublish(m *pb.PublishRequest) {
	if c.grants == nil || !c.grants.Pub {
		c.fail(pb.Error_FORBIDDEN, "publish role not granted")
		return
	}
	// Invalid PUBLISH_REQ parameters are the one non-fatal error: reply with
	// PUBLISH_ERR and keep the connection open.
	if reason := validatePublishRequest(m); reason != "" {
		_ = c.sendProto(wire.TypePublishResult, &pb.PublishResult{Ok: false, Reason: reason})
		return
	}

	s := c.srv
	s.mu.Lock()
	defer s.mu.Unlock()
	// A replaced connection may still be inside handleFrame after its readLoop passed the
	// isClosing() check: register() detached it and set closing under s.mu. Such a connection
	// must not add streams (or increment room counters) — cleanup skips detachLocked for
	// detached conns, so the stream would stay in the room for good.
	if c.detached || c.isClosing() {
		return
	}
	r := c.room
	if r == nil {
		c.fail(pb.Error_PROTOCOL_ERROR, "connection is not in a room")
		return
	}
	var reason string
	switch {
	case len(c.streams) >= s.limits.MaxStreamsPerClient:
		reason = "max_streams_per_client limit reached"
	case len(c.streams) == 0 && r.publishers >= s.limits.MaxPublishersPerRoom:
		reason = "max_publishers_per_room limit reached"
	case len(r.streams) >= s.limits.MaxStreamsPerRoom:
		reason = "max_streams_per_room limit reached"
	}
	if reason != "" {
		c.fail(pb.Error_LIMIT_EXCEEDED, reason)
		return
	}
	id := r.allocStreamIDLocked()
	if id == 0 {
		c.fail(pb.Error_LIMIT_EXCEEDED, "no free stream id in room")
		return
	}
	info := &pb.StreamInfo{
		StreamId:   id,
		Identity:   c.identity,
		Label:      m.GetLabel(),
		SourceKind: m.GetSourceKind(),
		Channels:   m.GetChannels(),
		FrameMs:    m.GetFrameMs(),
		BitrateBps: m.GetBitrateBps(),
	}
	st := &stream{id: id, info: info, owner: c, subs: make(map[*conn]struct{})}
	c.streams[id] = st
	r.streams[id] = st
	if len(c.streams) == 1 {
		r.publishers++
	}
	_ = c.sendProto(wire.TypePublishResult, &pb.PublishResult{StreamId: id, Ok: true})
	r.broadcastLocked(c, wire.TypeStreamEvent, &pb.StreamEvent{
		Kind:     pb.StreamEvent_JOINED,
		StreamId: id,
		Identity: c.identity,
		Stream:   info,
	})
	s.log.Info("stream published", "session", c.sessionID, "room", r.name,
		"identity", MaskIdentity(c.identity), "stream_id", id, "label", m.GetLabel(),
		"source_kind", m.GetSourceKind(), "channels", m.GetChannels(),
		"frame_ms", m.GetFrameMs(), "bitrate_bps", m.GetBitrateBps(),
		"room_clients", len(r.conns), "room_publishers", r.publishers, "room_streams", len(r.streams))
}

func (c *conn) handleUnpublish(m *pb.Unpublish) {
	s := c.srv
	s.mu.Lock()
	defer s.mu.Unlock()
	st := c.streams[m.GetStreamId()]
	if st == nil {
		// Unknown or not-owned ids are ignored.
		return
	}
	c.removeStreamLocked(st, pb.StreamEvent_LEFT)
}

func (c *conn) handleSubscribe(m *pb.Subscribe) {
	if c.grants == nil || !c.grants.Sub {
		c.fail(pb.Error_FORBIDDEN, "subscribe role not granted")
		return
	}
	s := c.srv
	s.mu.Lock()
	defer s.mu.Unlock()
	// See handlePublish: a connection detached by a replacement (or already closing) must not
	// re-enter the room's subscription maps; its cleanup will not detach it again.
	if c.detached || c.isClosing() {
		return
	}
	r := c.room
	if r == nil {
		return
	}
	// Removals are applied first so one message can atomically replace the
	// subscription set (remove old ids, add new ones).
	for _, id := range m.GetRemove() {
		if _, ok := c.subs[id]; !ok {
			continue
		}
		delete(c.subs, id)
		if st := r.streams[id]; st != nil {
			delete(st.subs, c)
		}
	}
	for _, id := range m.GetAdd() {
		if _, ok := c.subs[id]; ok {
			continue
		}
		st := r.streams[id]
		if st == nil {
			// Unknown stream ids are ignored.
			continue
		}
		if len(c.subs) >= s.limits.MaxSubsPerClient {
			c.fail(pb.Error_LIMIT_EXCEEDED, "max_subs_per_client limit reached")
			return
		}
		c.subs[id] = struct{}{}
		st.subs[c] = struct{}{}
	}
}

func (c *conn) handleMedia(fr wire.Frame) {
	info, err := wire.ValidateRelayMediaBody(fr.Body)
	if err != nil {
		c.fail(pb.Error_PROTOCOL_ERROR, "bad MEDIA frame: "+err.Error())
		return
	}
	s := c.srv
	s.mu.RLock()
	st := c.streams[uint32(info.StreamID)]
	if st == nil {
		s.mu.RUnlock()
		c.fail(pb.Error_PROTOCOL_ERROR, fmt.Sprintf("MEDIA references stream_id %d not owned by this connection", info.StreamID))
		return
	}
	// Forward the exact wire bytes unchanged. enqueueMedia never blocks.
	for sub := range st.subs {
		sub.enqueueMedia(fr.Raw)
	}
	s.mu.RUnlock()
}

// heartbeatLoop pings idle clients every Heartbeat interval and closes the
// connection with ERROR{TIMEOUT} when nothing has been received for
// IdleTimeout.
func (c *conn) heartbeatLoop() {
	s := c.srv
	hb := s.opts.Heartbeat
	idle := s.opts.IdleTimeout
	tick := hb / 4
	if tick < 2*time.Millisecond {
		tick = 2 * time.Millisecond
	}
	if tick > hb {
		tick = hb
	}
	t := time.NewTicker(tick)
	defer t.Stop()
	var lastPing time.Time
	for {
		select {
		case <-c.done:
			return
		case now := <-t.C:
			if c.isClosing() {
				return
			}
			last := time.Unix(0, c.lastRecv.Load())
			if now.Sub(last) >= idle {
				c.fail(pb.Error_TIMEOUT, "heartbeat timeout: nothing received from client")
				return
			}
			if now.Sub(last) >= hb && now.Sub(lastPing) >= hb {
				lastPing = now
				nonce := (c.sessionID << 20) ^ c.pingSeq.Add(1)
				_ = c.sendProto(wire.TypePing, &pb.Ping{Nonce: nonce})
			}
		}
	}
}

// cleanup is the single idempotent close path: it stops the writer, closes
// the socket, detaches the connection from its room and logs the close.
//
// If an ERROR frame was queued via fail, the writer is allowed to flush it
// (bounded by errorFlushTimeout) before the socket is torn down; only then
// does cleanup return.
func (c *conn) cleanup() {
	c.cleanOnce.Do(func() {
		close(c.done)
		c.qmu.Lock()
		// If closing was not requested via fail, tell the writer to exit now.
		// When closing is set the writer flushes the remaining control frames
		// (ERROR first) and then closes the socket itself.
		if !c.closing {
			c.qclosed = true
		}
		c.qcond.Broadcast()
		c.qmu.Unlock()

		if c.writerDone != nil {
			<-c.writerDone
		}
		if c.tls != nil {
			_ = c.tls.Close()
		} else if c.raw != nil {
			_ = c.raw.Close()
		}

		s := c.srv
		s.mu.Lock()
		if c.authed && !c.detached {
			s.detachLocked(c, pb.StreamEvent_GONE)
		}
		delete(s.conns, c)
		dropped := c.dropped.Load()
		if dropped > 0 {
			if len(s.closedDropped) >= 4096 {
				s.closedDropped = make(map[uint64]uint64)
			}
			s.closedDropped[c.sessionID] = dropped
		}
		roomName := ""
		if c.room != nil {
			roomName = c.room.name
		}
		s.mu.Unlock()

		if c.authed {
			s.log.Info("connection closed", "session", c.sessionID, "room", roomName,
				"identity", MaskIdentity(c.identity), "dropped_frames", dropped)
		} else {
			s.log.Debug("connection closed before authentication", "remote", c.remote, "session", c.sessionID)
		}
	})
}

// forceClose aborts the connection immediately (used by Shutdown).
func (c *conn) forceClose() {
	c.qmu.Lock()
	c.qclosed = true
	c.qcond.Broadcast()
	c.qmu.Unlock()
	if c.tls != nil {
		_ = c.tls.Close()
	} else if c.raw != nil {
		_ = c.raw.Close()
	}
}
