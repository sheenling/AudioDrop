// Package client is a small reusable AudioDrop Relay v1 (ARP/1) client used by
// the Go tests and by audiodrop-agent. It pins the server certificate to one
// CA certificate and verifies the connected host name/IP against the SANs.
package client

import (
	"bufio"
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"io"
	"net"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"google.golang.org/protobuf/proto"

	"github.com/sheenling/AudioDrop/relay/internal/pb"
	"github.com/sheenling/AudioDrop/relay/internal/tlsutil"
	"github.com/sheenling/AudioDrop/relay/internal/wire"
)

// DefaultTimeout bounds dialing, the TLS handshake and the AUTH/WELCOME
// exchange in Dial.
const DefaultTimeout = 10 * time.Second

// DefaultWriteTimeout bounds each frame write.
const DefaultWriteTimeout = 10 * time.Second

// Errors returned through Conn.Err.
var (
	ErrClosed       = errors.New("client: connection closed by local side")
	ErrRemoteClosed = errors.New("client: connection closed by server without ERROR")
)

// ServerError is an ERROR frame received from the server.
type ServerError struct {
	Code    pb.Error_Code
	Message string
}

func (e *ServerError) Error() string {
	return fmt.Sprintf("server error %s: %s", e.Code.String(), e.Message)
}

// AsServerError extracts a *ServerError from err, if any.
func AsServerError(err error) (*ServerError, bool) {
	var se *ServerError
	if errors.As(err, &se) {
		return se, true
	}
	return nil, false
}

// MediaFrame is a MEDIA frame received from the server.
type MediaFrame struct {
	StreamID uint16
	Header   [wire.V2HeaderLen]byte
	Payload  []byte
	Raw      []byte // complete wire frame: u32le len | 0x10 | body
}

// Handlers are optional callbacks invoked sequentially from the connection's
// reader goroutine. A slow handler stops reading from the socket (flow
// control), so keep handlers fast or hand work to another goroutine.
type Handlers struct {
	OnEvent func(*pb.StreamEvent)
	OnMedia func(MediaFrame)
	OnPing  func(nonce uint64)
	OnPong  func(nonce uint64)
	OnError func(code pb.Error_Code, message string)
}

// DialOptions configures Dial.
type DialOptions struct {
	// Host is the server IP or DNS name from the invite (used both to connect
	// and for TLS SAN verification).
	Host string
	Port int
	// CA is the pinned root certificate (from the invite).
	CA *x509.Certificate
	// Token is the "ad1...." relay token from the invite.
	Token string
	// Room and Identity are optional AUTH fields; when non-empty they must
	// match the token claims.
	Room     string
	Identity string
	Device   string
	// ProtoMin/ProtoMax are the offered ARP protocol range. Both zero means
	// "1..1" (the ARP/1 default).
	ProtoMin uint32
	ProtoMax uint32
	Caps     uint32

	// Timeout bounds connect + TLS handshake + AUTH/WELCOME. Zero means
	// DefaultTimeout.
	Timeout time.Duration
	// WriteTimeout bounds each frame write. Zero means DefaultWriteTimeout.
	WriteTimeout time.Duration
	// DisableAutoPong stops the client from answering server PING frames
	// (used to test heartbeat timeouts).
	DisableAutoPong bool
	// ReadBuffer/WriteBuffer optionally shrink the TCP socket buffers
	// (bytes); zero keeps the OS default.
	ReadBuffer  int
	WriteBuffer int

	Handlers Handlers
}

// Conn is an authenticated relay client connection.
type Conn struct {
	c            net.Conn
	br           *bufio.Reader
	welcome      *pb.Welcome
	handlers     Handlers
	autoPong     bool
	writeTimeout time.Duration

	wmu       sync.Mutex
	pubMu     sync.Mutex
	publishCh chan *pb.PublishResult

	done       chan struct{}
	closeOnce  sync.Once
	userClosed atomic.Bool
	inHandler  atomic.Int32 // > 0 while a handler runs on the reader goroutine

	errMu sync.Mutex
	err   error
}

// Dial connects to the relay server, performs the TLS handshake (pinned to
// opts.CA), sends AUTH and waits for WELCOME. On success a reader goroutine
// is running and the returned Conn is ready for use.
func Dial(ctx context.Context, opts DialOptions) (*Conn, error) {
	if opts.Host == "" || opts.Port <= 0 || opts.Port > 65535 {
		return nil, fmt.Errorf("client: invalid server address %q:%d", opts.Host, opts.Port)
	}
	if opts.CA == nil {
		return nil, errors.New("client: CA certificate is required")
	}
	if opts.Token == "" {
		return nil, errors.New("client: token is required")
	}
	if opts.ProtoMin == 0 && opts.ProtoMax == 0 {
		opts.ProtoMin, opts.ProtoMax = 1, 1
	}
	timeout := opts.Timeout
	if timeout <= 0 {
		timeout = DefaultTimeout
	}
	writeTimeout := opts.WriteTimeout
	if writeTimeout <= 0 {
		writeTimeout = DefaultWriteTimeout
	}

	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()

	addr := net.JoinHostPort(opts.Host, strconv.Itoa(opts.Port))
	dialer := &net.Dialer{Timeout: timeout, KeepAlive: 30 * time.Second}
	raw, err := dialer.DialContext(ctx, "tcp", addr)
	if err != nil {
		return nil, fmt.Errorf("client: dial %s: %w", addr, err)
	}
	if tc, ok := raw.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
		if opts.ReadBuffer > 0 {
			_ = tc.SetReadBuffer(opts.ReadBuffer)
		}
		if opts.WriteBuffer > 0 {
			_ = tc.SetWriteBuffer(opts.WriteBuffer)
		}
	}

	tlsCfg, err := tlsutil.ClientConfig(opts.CA, opts.Host)
	if err != nil {
		_ = raw.Close()
		return nil, err
	}
	tlsConn := tls.Client(raw, tlsCfg)
	deadline, _ := ctx.Deadline()
	_ = tlsConn.SetDeadline(deadline)
	if err := tlsConn.HandshakeContext(ctx); err != nil {
		_ = tlsConn.Close()
		return nil, fmt.Errorf("client: TLS handshake: %w", err)
	}

	c := &Conn{
		c:            tlsConn,
		br:           bufio.NewReaderSize(tlsConn, 32*1024),
		handlers:     opts.Handlers,
		autoPong:     !opts.DisableAutoPong,
		writeTimeout: writeTimeout,
		publishCh:    make(chan *pb.PublishResult, 8),
		done:         make(chan struct{}),
	}

	// AUTH must be the first frame.
	if err := c.writeFrame(wire.TypeAuth, &pb.AuthRequest{
		Token:    opts.Token,
		Room:     opts.Room,
		Identity: opts.Identity,
		Device:   opts.Device,
		ProtoMin: opts.ProtoMin,
		ProtoMax: opts.ProtoMax,
		Caps:     opts.Caps,
	}); err != nil {
		_ = tlsConn.Close()
		return nil, fmt.Errorf("client: send AUTH: %w", err)
	}

	fr, err := wire.ReadFrame(c.br, wire.MaxFrameBytes)
	if err != nil {
		_ = tlsConn.Close()
		if wire.IsTimeout(err) {
			return nil, fmt.Errorf("client: waiting for WELCOME: %w", context.DeadlineExceeded)
		}
		return nil, fmt.Errorf("client: waiting for WELCOME: %w", err)
	}
	switch fr.Type {
	case wire.TypeWelcome:
		var w pb.Welcome
		if err := proto.Unmarshal(fr.Body, &w); err != nil {
			_ = tlsConn.Close()
			return nil, fmt.Errorf("client: malformed WELCOME: %w", err)
		}
		if w.GetSessionId() == 0 {
			_ = tlsConn.Close()
			return nil, errors.New("client: WELCOME has zero session_id")
		}
		c.welcome = &w
	case wire.TypeError:
		var e pb.Error
		_ = proto.Unmarshal(fr.Body, &e)
		_ = tlsConn.Close()
		return nil, &ServerError{Code: e.GetCode(), Message: e.GetMessage()}
	default:
		_ = tlsConn.Close()
		return nil, fmt.Errorf("client: expected WELCOME, got %s", wire.TypeName(fr.Type))
	}
	// Clear the handshake deadline; writes set their own deadlines and reads
	// are liveness-checked by the server heartbeat.
	_ = tlsConn.SetDeadline(time.Time{})

	go c.readLoop()
	return c, nil
}

// Welcome returns the WELCOME message received during Dial.
func (c *Conn) Welcome() *pb.Welcome { return c.welcome }

// Done is closed when the connection has ended (server ERROR, remote close,
// network error or Close).
func (c *Conn) Done() <-chan struct{} { return c.done }

// Err returns the reason the connection ended, or nil while it is still open.
func (c *Conn) Err() error {
	c.errMu.Lock()
	defer c.errMu.Unlock()
	return c.err
}

func (c *Conn) setErr(err error) {
	c.errMu.Lock()
	if c.err == nil {
		c.err = err
	}
	c.errMu.Unlock()
}

func (c *Conn) finish() {
	if c.userClosed.Load() {
		c.setErr(ErrClosed)
	} else if c.Err() == nil {
		c.setErr(ErrRemoteClosed)
	}
	_ = c.c.Close()
	close(c.done)
}

func (c *Conn) readLoop() {
	defer c.finish()
	for {
		fr, err := wire.ReadFrame(c.br, wire.MaxFrameBytes)
		if err != nil {
			if c.userClosed.Load() {
				c.setErr(ErrClosed)
			} else if errors.Is(err, io.EOF) || errors.Is(err, net.ErrClosed) {
				c.setErr(ErrRemoteClosed)
			} else {
				c.setErr(fmt.Errorf("client: read: %w", err))
			}
			return
		}
		switch fr.Type {
		case wire.TypeStreamEvent:
			var ev pb.StreamEvent
			if err := proto.Unmarshal(fr.Body, &ev); err != nil {
				c.setErr(fmt.Errorf("client: malformed STREAM_EVENT: %w", err))
				return
			}
			if c.handlers.OnEvent != nil {
				c.callHandler(func() { c.handlers.OnEvent(&ev) })
			}
		case wire.TypeMedia:
			// docs/19 §8 client receive validation: MEDIA must satisfy the 1500-byte limit and
			// the v2 header / Opus payload rules; a violation is a protocol error (close).
			if _, err := wire.ValidateRelayMediaBody(fr.Body); err != nil {
				c.setErr(fmt.Errorf("client: invalid MEDIA frame: %w", err))
				return
			}
			var mf MediaFrame
			mf.StreamID = uint16(fr.Body[0]) | uint16(fr.Body[1])<<8
			copy(mf.Header[:], fr.Body[2:wire.MediaHeaderLen])
			mf.Payload = fr.Body[wire.MediaHeaderLen:]
			mf.Raw = fr.Raw
			if c.handlers.OnMedia != nil {
				c.callHandler(func() { c.handlers.OnMedia(mf) })
			}
		case wire.TypePing:
			var m pb.Ping
			if err := proto.Unmarshal(fr.Body, &m); err != nil {
				c.setErr(fmt.Errorf("client: malformed PING: %w", err))
				return
			}
			if c.handlers.OnPing != nil {
				c.callHandler(func() { c.handlers.OnPing(m.GetNonce()) })
			}
			if c.autoPong {
				if err := c.writeFrame(wire.TypePong, &pb.Pong{Nonce: m.GetNonce()}); err != nil {
					c.setErr(fmt.Errorf("client: send PONG: %w", err))
					return
				}
			}
		case wire.TypePong:
			var m pb.Pong
			if err := proto.Unmarshal(fr.Body, &m); err != nil {
				c.setErr(fmt.Errorf("client: malformed PONG: %w", err))
				return
			}
			if c.handlers.OnPong != nil {
				c.callHandler(func() { c.handlers.OnPong(m.GetNonce()) })
			}
		case wire.TypePublishResult:
			var m pb.PublishResult
			if err := proto.Unmarshal(fr.Body, &m); err != nil {
				c.setErr(fmt.Errorf("client: malformed PUBLISH_RESULT: %w", err))
				return
			}
			select {
			case c.publishCh <- proto.Clone(&m).(*pb.PublishResult):
			default:
			}
		case wire.TypeError:
			var m pb.Error
			_ = proto.Unmarshal(fr.Body, &m)
			se := &ServerError{Code: m.GetCode(), Message: m.GetMessage()}
			c.setErr(se)
			if c.handlers.OnError != nil {
				c.callHandler(func() { c.handlers.OnError(se.Code, se.Message) })
			}
			return
		default:
			// Unknown control frames (and duplicate WELCOME) are ignored.
		}
	}
}

func (c *Conn) writeFrame(typ byte, msg proto.Message) error {
	body, err := proto.Marshal(msg)
	if err != nil {
		return err
	}
	return c.writeRaw(wire.BuildFrame(typ, body))
}

func (c *Conn) writeRaw(frame []byte) error {
	c.wmu.Lock()
	defer c.wmu.Unlock()
	if err := c.c.SetWriteDeadline(time.Now().Add(c.writeTimeout)); err != nil {
		return err
	}
	_, err := c.c.Write(frame)
	if err != nil {
		return fmt.Errorf("client: write: %w", err)
	}
	return nil
}

// SendRawFrame builds a frame of type typ with an arbitrary body (no
// validation) and writes it. Intended for protocol tests.
func (c *Conn) SendRawFrame(typ byte, body []byte) error {
	return c.writeRaw(wire.BuildFrame(typ, body))
}

// WriteRaw writes pre-built bytes to the connection (protocol tests).
func (c *Conn) WriteRaw(b []byte) error {
	return c.writeRaw(b)
}

// Publish sends PUBLISH_REQ and waits for the matching PUBLISH_OK or
// PUBLISH_ERR result. Calls are serialized.
func (c *Conn) Publish(ctx context.Context, req *pb.PublishRequest) (*pb.PublishResult, error) {
	c.pubMu.Lock()
	defer c.pubMu.Unlock()
	// Drop a late result from an earlier Publish whose ctx expired before the reply arrived:
	// PUBLISH_RESULT carries no request id, so this call must not consume it.
	for len(c.publishCh) > 0 {
		<-c.publishCh
	}
	if err := c.writeFrame(wire.TypePublishReq, req); err != nil {
		return nil, err
	}
	select {
	case res := <-c.publishCh:
		return res, nil
	case <-c.done:
		if err := c.Err(); err != nil {
			return nil, err
		}
		return nil, ErrClosed
	case <-ctx.Done():
		// PUBLISH_RESULT carries no request id: the late result of this request cannot be told
		// apart from a later call's on the same connection. Close the connection (the server
		// frees the request's stream when it ends) so a retry must Dial again and no later
		// Publish can consume the stale result.
		_ = c.Close()
		return nil, ctx.Err()
	}
}

// Unpublish sends UNPUBLISH for streamID.
func (c *Conn) Unpublish(streamID uint32) error {
	return c.writeFrame(wire.TypeUnpublish, &pb.Unpublish{StreamId: streamID})
}

// Subscribe sends SUBSCRIBE{add, remove}. There is no reply on success.
func (c *Conn) Subscribe(add, remove []uint32) error {
	return c.writeFrame(wire.TypeSubscribe, &pb.Subscribe{Add: add, Remove: remove})
}

// SendPing sends PING{nonce}; the server answers with PONG{nonce}.
func (c *Conn) SendPing(nonce uint64) error {
	return c.writeFrame(wire.TypePing, &pb.Ping{Nonce: nonce})
}

// SendMedia validates nothing locally and writes a MEDIA frame built from
// streamID, the 14-byte v2 header and the Opus payload.
func (c *Conn) SendMedia(streamID uint16, header [wire.V2HeaderLen]byte, payload []byte) error {
	return c.writeRaw(wire.BuildFrame(wire.TypeMedia, wire.BuildMediaBody(streamID, header, payload)))
}

// SendMediaFrame writes an already encoded MEDIA wire frame.
func (c *Conn) SendMediaFrame(raw []byte) error {
	return c.writeRaw(raw)
}

// Close closes the connection and waits for the reader goroutine to exit — except when it is
// called from (or while) a handler running on the reader goroutine, where waiting would
// deadlock: the socket is already closed and the reader exits as soon as the handler returns.
func (c *Conn) Close() error {
	c.userClosed.Store(true)
	c.closeOnce.Do(func() { _ = c.c.Close() })
	if c.inHandler.Load() == 0 {
		<-c.done
	}
	return nil
}

// callHandler runs a handler with inHandler set, so Close() called from inside it returns
// instead of waiting for the reader goroutine (itself) to finish.
func (c *Conn) callHandler(fn func()) {
	c.inHandler.Add(1)
	defer c.inHandler.Add(-1)
	fn()
}
