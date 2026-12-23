package server_test

import (
	"context"
	"crypto/tls"
	"io"
	"log/slog"
	"net"
	"strconv"
	"testing"
	"time"

	"google.golang.org/protobuf/proto"

	"github.com/sheenling/AudioDrop/relay/internal/certgen"
	"github.com/sheenling/AudioDrop/relay/internal/client"
	"github.com/sheenling/AudioDrop/relay/internal/pb"
	"github.com/sheenling/AudioDrop/relay/internal/server"
	"github.com/sheenling/AudioDrop/relay/internal/tlsutil"
	"github.com/sheenling/AudioDrop/relay/internal/token"
	"github.com/sheenling/AudioDrop/relay/internal/wire"
)

// env is a self-contained TLS relay server on 127.0.0.1 with a fresh CA.
type env struct {
	t        *testing.T
	srv      *server.Server
	ln       net.Listener
	host     string
	port     int
	ca       *certgen.KeyPair
	tokenKey []byte
	serveErr chan error
}

func newEnv(t *testing.T, limits server.Limits, opts server.Options) *env {
	t.Helper()
	ca, err := certgen.GenerateCA(time.Now())
	if err != nil {
		t.Fatalf("GenerateCA: %v", err)
	}
	leaf, err := certgen.IssueServerCert(ca, []string{"127.0.0.1"}, time.Now())
	if err != nil {
		t.Fatalf("IssueServerCert: %v", err)
	}
	key, err := token.GenerateKey()
	if err != nil {
		t.Fatalf("GenerateKey: %v", err)
	}
	cert, err := tls.X509KeyPair(leaf.CertPEM, leaf.KeyPEM)
	if err != nil {
		t.Fatalf("X509KeyPair: %v", err)
	}
	if opts.Logger == nil {
		opts.Logger = slog.New(slog.NewTextHandler(io.Discard, nil))
	}
	srv, err := server.New(limits, cert, key, opts)
	if err != nil {
		t.Fatalf("server.New: %v", err)
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	host, portStr, err := net.SplitHostPort(ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	port, err := strconv.Atoi(portStr)
	if err != nil {
		t.Fatal(err)
	}
	e := &env{t: t, srv: srv, ln: ln, host: host, port: port, ca: ca, tokenKey: key, serveErr: make(chan error, 1)}
	go func() { e.serveErr <- srv.Serve(ln) }()
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		_ = srv.Shutdown(ctx)
	})
	return e
}

func (e *env) addr() string {
	return net.JoinHostPort(e.host, strconv.Itoa(e.port))
}

func (e *env) signToken(claims token.Claims) string {
	e.t.Helper()
	tok, err := token.Issue(e.tokenKey, claims)
	if err != nil {
		e.t.Fatalf("token.Issue: %v", err)
	}
	return tok
}

// invite builds an AD1 invite for room/id with the given grants and lifetime.
func (e *env) invite(room, id string, pub, sub bool) string {
	e.t.Helper()
	tok, err := token.Issue(e.tokenKey, token.Claims{
		Room: room, ID: id, Pub: pub, Sub: sub,
		Iat: time.Now().Unix(), Exp: time.Now().Add(24 * time.Hour).Unix(),
	})
	if err != nil {
		e.t.Fatalf("token.Issue: %v", err)
	}
	code, err := token.EncodeInvite(e.host, e.port, e.ca.Cert.Raw, tok)
	if err != nil {
		e.t.Fatalf("token.EncodeInvite: %v", err)
	}
	return code
}

// collector captures asynchronous client events in buffered channels.
type collector struct {
	events   chan *pb.StreamEvent
	media    chan client.MediaFrame
	pings    chan uint64
	pongs    chan uint64
	errCodes chan pb.Error_Code

	gate chan struct{} // when non-nil, OnMedia blocks on <-gate before recording
}

func newCollector() *collector {
	return &collector{
		events:   make(chan *pb.StreamEvent, 128),
		media:    make(chan client.MediaFrame, 2048),
		pings:    make(chan uint64, 64),
		pongs:    make(chan uint64, 64),
		errCodes: make(chan pb.Error_Code, 8),
	}
}

func (c *collector) handlers() client.Handlers {
	return client.Handlers{
		OnEvent: func(ev *pb.StreamEvent) {
			c.events <- proto.Clone(ev).(*pb.StreamEvent)
		},
		OnMedia: func(mf client.MediaFrame) {
			if c.gate != nil {
				<-c.gate
			}
			c.media <- mf
		},
		OnPing: func(nonce uint64) { c.pings <- nonce },
		OnPong: func(nonce uint64) { c.pongs <- nonce },
		OnError: func(code pb.Error_Code, _ string) {
			select {
			case c.errCodes <- code:
			default:
			}
		},
	}
}

func waitCh[T any](t *testing.T, ch <-chan T, what string) T {
	t.Helper()
	select {
	case v := <-ch:
		return v
	case <-time.After(4 * time.Second):
		t.Fatalf("timed out waiting for %s", what)
		var zero T
		return zero
	}
}

func expectNoCh[T any](t *testing.T, ch <-chan T, d time.Duration, what string) {
	t.Helper()
	select {
	case v := <-ch:
		t.Fatalf("unexpected %s: %+v", what, v)
	case <-time.After(d):
	}
}

func (c *collector) nextEvent(t *testing.T) *pb.StreamEvent {
	t.Helper()
	return waitCh(t, c.events, "STREAM_EVENT")
}

func (c *collector) expectNoEvent(t *testing.T, d time.Duration) {
	t.Helper()
	expectNoCh(t, c.events, d, "STREAM_EVENT")
}

// dialOpts turns an invite code into DialOptions for this test server.
func dialOpts(t *testing.T, inv string, col *collector, mods ...func(*client.DialOptions)) client.DialOptions {
	t.Helper()
	parsed, caCert, err := token.ParseInvite(inv)
	if err != nil {
		t.Fatalf("ParseInvite: %v", err)
	}
	opts := client.DialOptions{
		Host:     parsed.Host,
		Port:     parsed.Port,
		CA:       caCert,
		Token:    parsed.Token,
		Device:   "test-client",
		Timeout:  4 * time.Second,
		Handlers: client.Handlers{},
	}
	if col != nil {
		opts.Handlers = col.handlers()
	}
	for _, m := range mods {
		m(&opts)
	}
	return opts
}

func (e *env) tryDial(t *testing.T, inv string, col *collector, mods ...func(*client.DialOptions)) (*client.Conn, error) {
	t.Helper()
	opts := dialOpts(t, inv, col, mods...)
	return client.Dial(context.Background(), opts)
}

// dial connects expecting success and registers cleanup.
func (e *env) dial(t *testing.T, inv string, col *collector, mods ...func(*client.DialOptions)) *client.Conn {
	t.Helper()
	c, err := e.tryDial(t, inv, col, mods...)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	t.Cleanup(func() { _ = c.Close() })
	return c
}

// barrier sends PING and waits for the matching PONG, proving that every frame
// written earlier on this connection has been processed by the server.
func barrier(t *testing.T, c *client.Conn, col *collector, nonce uint64) {
	t.Helper()
	if err := c.SendPing(nonce); err != nil {
		t.Fatalf("SendPing: %v", err)
	}
	deadline := time.After(4 * time.Second)
	for {
		select {
		case got := <-col.pongs:
			if got == nonce {
				return
			}
		case <-c.Done():
			t.Fatalf("connection closed while waiting for PONG: %v", c.Err())
		case <-deadline:
			t.Fatalf("timed out waiting for PONG nonce %d", nonce)
		}
	}
}

func expectServerError(t *testing.T, c *client.Conn, want pb.Error_Code) *client.ServerError {
	t.Helper()
	select {
	case <-c.Done():
	case <-time.After(4 * time.Second):
		t.Fatalf("connection did not close; waiting for ERROR{%s}", want)
	}
	se, ok := client.AsServerError(c.Err())
	if !ok {
		t.Fatalf("expected ERROR{%s}, got %v", want, c.Err())
	}
	if se.Code != want {
		t.Fatalf("ERROR code = %s (%q), want %s", se.Code, se.Message, want)
	}
	return se
}

func expectDialServerError(t *testing.T, err error, want pb.Error_Code) {
	t.Helper()
	if err == nil {
		t.Fatalf("dial unexpectedly succeeded; want ERROR{%s}", want)
	}
	se, ok := client.AsServerError(err)
	if !ok {
		t.Fatalf("expected ServerError %s, got %v", want, err)
	}
	if se.Code != want {
		t.Fatalf("ERROR code = %s (%q), want %s", se.Code, se.Message, want)
	}
}

// rawTLS connects and completes only the TLS handshake, for tests that need
// to send arbitrary bytes instead of AUTH.
func (e *env) rawTLS(t *testing.T) *tls.Conn {
	t.Helper()
	cfg, err := tlsutil.ClientConfig(e.ca.Cert, e.host)
	if err != nil {
		t.Fatal(err)
	}
	raw, err := net.DialTimeout("tcp", e.addr(), 3*time.Second)
	if err != nil {
		t.Fatalf("raw dial: %v", err)
	}
	tc := tls.Client(raw, cfg)
	_ = tc.SetDeadline(time.Now().Add(4 * time.Second))
	if err := tc.Handshake(); err != nil {
		_ = tc.Close()
		t.Fatalf("raw TLS handshake: %v", err)
	}
	_ = tc.SetDeadline(time.Time{})
	t.Cleanup(func() { _ = tc.Close() })
	return tc
}

// readRawError reads one frame from tc, asserts it is ERROR with want, and
// verifies the server then closes the connection.
func readRawError(t *testing.T, tc *tls.Conn, want pb.Error_Code) *pb.Error {
	t.Helper()
	_ = tc.SetReadDeadline(time.Now().Add(4 * time.Second))
	fr, err := wire.ReadFrame(tc, wire.MaxFrameBytes)
	if err != nil {
		t.Fatalf("reading ERROR frame: %v", err)
	}
	if fr.Type != wire.TypeError {
		t.Fatalf("got frame type %s, want ERROR", wire.TypeName(fr.Type))
	}
	var pe pb.Error
	if err := proto.Unmarshal(fr.Body, &pe); err != nil {
		t.Fatalf("unmarshal ERROR: %v", err)
	}
	if pe.GetCode() != want {
		t.Fatalf("ERROR code = %s (%q), want %s", pe.GetCode(), pe.GetMessage(), want)
	}
	// The server must close the connection right after ERROR.
	_ = tc.SetReadDeadline(time.Now().Add(3 * time.Second))
	buf := make([]byte, 1)
	n, err := tc.Read(buf)
	if err == nil {
		t.Fatalf("connection stayed open after ERROR (read %d bytes)", n)
	}
	if wire.IsTimeout(err) {
		t.Fatalf("connection not closed after ERROR (read timed out)")
	}
	return &pe
}

func validPublish(co ...func(*pb.PublishRequest)) *pb.PublishRequest {
	req := &pb.PublishRequest{
		Codec:      pb.Codec_CODEC_OPUS,
		SampleRate: 48000,
		Channels:   2,
		FrameMs:    10,
		BitrateBps: 96000,
		Label:      "test",
		SourceKind: "tone",
	}
	for _, f := range co {
		f(req)
	}
	return req
}

func makeHeader(seq, ts uint32, payloadLen int, flags uint8) [wire.V2HeaderLen]byte {
	return wire.V2Header{
		Magic:      wire.V2Magic,
		Version:    wire.V2Version,
		Flags:      flags | wire.V2FlagOpus,
		Seq:        seq,
		Timestamp:  ts,
		PayloadLen: uint16(payloadLen),
	}.Marshal()
}

func makeMediaRaw(streamID uint16, seq uint32, payload []byte, flags uint8) []byte {
	hdr := makeHeader(seq, seq*480, len(payload), flags)
	return wire.BuildFrame(wire.TypeMedia, wire.BuildMediaBody(streamID, hdr, payload))
}

// waitUntil polls cond until it returns true or the timeout expires.
func waitUntil(t *testing.T, timeout time.Duration, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", what)
}

// drainMedia collects media frames until the channel is quiet for quiet.
func drainMedia(col *collector, quiet time.Duration) []client.MediaFrame {
	var out []client.MediaFrame
	for {
		select {
		case mf := <-col.media:
			out = append(out, mf)
		case <-time.After(quiet):
			return out
		}
	}
}
