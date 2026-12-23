package server_test

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"io"
	"log/slog"
	"math/big"
	"net"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"google.golang.org/protobuf/proto"

	"github.com/sheenling/AudioDrop/relay/internal/certgen"
	"github.com/sheenling/AudioDrop/relay/internal/client"
	"github.com/sheenling/AudioDrop/relay/internal/pb"
	"github.com/sheenling/AudioDrop/relay/internal/server"
	"github.com/sheenling/AudioDrop/relay/internal/token"
	"github.com/sheenling/AudioDrop/relay/internal/wire"
)

// craftToken signs arbitrary claims without the token.Issue validation so
// tests can send tokens the server must reject.
func craftToken(key []byte, claims map[string]any) string {
	payload, _ := json.Marshal(claims)
	pb64 := base64.RawURLEncoding.EncodeToString(payload)
	mac := hmac.New(sha256.New, key)
	mac.Write([]byte("ad1." + pb64))
	return "ad1." + pb64 + "." + base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
}

func TestAuthFailures(t *testing.T) {
	e := newEnv(t, server.Limits{}, server.Options{})
	now := time.Now()
	goodClaims := token.Claims{Room: "home", ID: "alice", Pub: true, Sub: true, Iat: now.Unix(), Exp: now.Add(time.Hour).Unix()}
	goodTok := e.signToken(goodClaims)
	inv := func(tok string) string {
		code, err := token.EncodeInvite(e.host, e.port, e.ca.Cert.Raw, tok)
		if err != nil {
			t.Fatal(err)
		}
		return code
	}
	// Invite parsing requires a syntactically valid token, so build a
	// structurally valid invite for tokens we expect Dial to send to the
	// server: ParseInvite only peeks claims.
	tryTok := func(t *testing.T, tok string, mods ...func(*client.DialOptions)) error {
		t.Helper()
		opts := dialOpts(t, inv(goodTok), nil, mods...)
		opts.Token = tok
		_, err := client.Dial(context.Background(), opts)
		return err
	}

	t.Run("tampered_signature", func(t *testing.T) {
		// Flip the FIRST signature character: the final base64url character of a
		// 32-byte signature only carries 4 significant bits (the low 2 bits are
		// ignored by decoders), so tampering only there can be a no-op.
		parts := strings.Split(goodTok, ".")
		first := byte('A')
		if parts[2][0] == 'A' {
			first = 'B'
		}
		bad := parts[0] + "." + parts[1] + "." + string(first) + parts[2][1:]
		if bad == goodTok {
			t.Fatal("test bug: tampered token equals the original")
		}
		expectDialServerError(t, tryTok(t, bad), pb.Error_AUTH_FAILED)
	})

	t.Run("signed_with_wrong_key", func(t *testing.T) {
		wrong := make([]byte, token.KeySize)
		for i := range wrong {
			wrong[i] = 0xAA
		}
		tok, err := token.Issue(wrong, goodClaims)
		if err != nil {
			t.Fatal(err)
		}
		expectDialServerError(t, tryTok(t, tok), pb.Error_AUTH_FAILED)
	})

	t.Run("tampered_payload", func(t *testing.T) {
		parts := bytes.Split([]byte(goodTok), []byte("."))
		other := goodClaims
		other.Room = "other"
		payload, _ := json.Marshal(other)
		tok := "ad1." + base64.RawURLEncoding.EncodeToString(payload) + "." + string(parts[2])
		expectDialServerError(t, tryTok(t, tok), pb.Error_AUTH_FAILED)
	})

	t.Run("expired", func(t *testing.T) {
		tok := e.signToken(token.Claims{Room: "home", ID: "alice", Pub: true, Sub: true, Iat: now.Add(-2 * time.Hour).Unix(), Exp: now.Add(-time.Hour).Unix()})
		expectDialServerError(t, tryTok(t, tok), pb.Error_AUTH_FAILED)
	})

	t.Run("empty_token", func(t *testing.T) {
		expectDialServerError(t, tryTok(t, "garbage"), pb.Error_AUTH_FAILED)
	})

	t.Run("room_mismatch", func(t *testing.T) {
		err := tryTok(t, goodTok, func(o *client.DialOptions) { o.Room = "other" })
		expectDialServerError(t, err, pb.Error_AUTH_FAILED)
	})

	t.Run("identity_mismatch", func(t *testing.T) {
		err := tryTok(t, goodTok, func(o *client.DialOptions) { o.Identity = "bob" })
		expectDialServerError(t, err, pb.Error_AUTH_FAILED)
	})

	t.Run("matching_room_identity_ok", func(t *testing.T) {
		err := tryTok(t, goodTok, func(o *client.DialOptions) { o.Room = "home"; o.Identity = "alice" })
		if err != nil {
			t.Fatalf("matching room/identity should authenticate: %v", err)
		}
	})

	t.Run("no_grants", func(t *testing.T) {
		tok := craftToken(e.tokenKey, map[string]any{"room": "home", "id": "x", "pub": false, "sub": false, "iat": now.Unix(), "exp": now.Add(time.Hour).Unix()})
		expectDialServerError(t, tryTok(t, tok), pb.Error_AUTH_FAILED)
	})

	t.Run("empty_room_claim", func(t *testing.T) {
		tok := craftToken(e.tokenKey, map[string]any{"room": "", "id": "x", "pub": true, "sub": true, "iat": now.Unix(), "exp": now.Add(time.Hour).Unix()})
		expectDialServerError(t, tryTok(t, tok), pb.Error_AUTH_FAILED)
	})

	t.Run("unsupported_protocol_range", func(t *testing.T) {
		err := tryTok(t, goodTok, func(o *client.DialOptions) { o.ProtoMin = 2; o.ProtoMax = 2 })
		expectDialServerError(t, err, pb.Error_UNSUPPORTED)
	})

	t.Run("unsupported_protocol_range_zero", func(t *testing.T) {
		// Raw AUTH: the Go client turns (0,0) into the 1..1 default, so the zero range can
		// only be exercised on the wire (docs/19 §6.1: zero range -> UNSUPPORTED).
		tok := e.signToken(token.Claims{Room: "home", ID: "rawzero", Sub: true, Iat: time.Now().Unix(), Exp: time.Now().Add(time.Hour).Unix()})
		tc := e.rawTLS(t)
		body, _ := proto.Marshal(&pb.AuthRequest{Token: tok, Device: "raw", ProtoMin: 0, ProtoMax: 0})
		if _, err := tc.Write(wire.BuildFrame(wire.TypeAuth, body)); err != nil {
			t.Fatal(err)
		}
		readRawError(t, tc, pb.Error_UNSUPPORTED)
	})

	t.Run("unsupported_protocol_range_above_one", func(t *testing.T) {
		err := tryTok(t, goodTok, func(o *client.DialOptions) { o.ProtoMin = 3; o.ProtoMax = 4 })
		expectDialServerError(t, err, pb.Error_UNSUPPORTED)
	})

	t.Run("valid_range_containing_one", func(t *testing.T) {
		err := tryTok(t, goodTok, func(o *client.DialOptions) { o.ProtoMin = 0; o.ProtoMax = 5 })
		if err != nil {
			t.Fatalf("range [0,5] contains 1 and must be accepted: %v", err)
		}
	})

	t.Run("non_auth_first_frame", func(t *testing.T) {
		tc := e.rawTLS(t)
		body, _ := proto.Marshal(&pb.Ping{Nonce: 1})
		_, _ = tc.Write(wire.BuildFrame(wire.TypePing, body))
		readRawError(t, tc, pb.Error_BAD_REQUEST)
	})

	t.Run("malformed_auth_protobuf", func(t *testing.T) {
		tc := e.rawTLS(t)
		_, _ = tc.Write(wire.BuildFrame(wire.TypeAuth, []byte{0xFF, 0xFF, 0xFF, 0xFF}))
		readRawError(t, tc, pb.Error_BAD_REQUEST)
	})

	t.Run("zero_length_frame", func(t *testing.T) {
		tc := e.rawTLS(t)
		_, _ = tc.Write([]byte{0, 0, 0, 0})
		readRawError(t, tc, pb.Error_BAD_REQUEST)
	})

	t.Run("auth_timeout", func(t *testing.T) {
		e2 := newEnv(t, server.Limits{}, server.Options{AuthTimeout: 150 * time.Millisecond})
		tc := e2.rawTLS(t)
		_ = tc.SetReadDeadline(time.Now().Add(3 * time.Second))
		fr, err := wire.ReadFrame(tc, wire.MaxFrameBytes)
		if err != nil {
			t.Fatalf("reading ERROR after auth timeout: %v", err)
		}
		if fr.Type != wire.TypeError {
			t.Fatalf("got %s, want ERROR", wire.TypeName(fr.Type))
		}
		var pe pb.Error
		_ = proto.Unmarshal(fr.Body, &pe)
		if pe.GetCode() != pb.Error_AUTH_TIMEOUT {
			t.Fatalf("code = %s, want AUTH_TIMEOUT", pe.GetCode())
		}
	})

	t.Run("auth_timeout_also_for_partial_frame", func(t *testing.T) {
		e2 := newEnv(t, server.Limits{}, server.Options{AuthTimeout: 150 * time.Millisecond})
		tc := e2.rawTLS(t)
		// Send the length prefix of a frame but no body; the auth deadline
		// must still fire and produce AUTH_TIMEOUT.
		_, _ = tc.Write([]byte{50, 0, 0, 0, 0x01})
		readRawError(t, tc, pb.Error_AUTH_TIMEOUT)
	})
}

func TestPublishValidationAndForbidden(t *testing.T) {
	e := newEnv(t, server.Limits{MaxStreamsPerClient: 8, MaxStreamsPerRoom: 16}, server.Options{})
	colA := newCollector()
	a := e.dial(t, e.invite("home", "pub", true, true), colA)

	invalid := []struct {
		name string
		mod  func(*pb.PublishRequest)
	}{
		{"unspecified codec", func(r *pb.PublishRequest) { r.Codec = pb.Codec_CODEC_UNSPECIFIED }},
		{"unknown codec", func(r *pb.PublishRequest) { r.Codec = pb.Codec(7) }},
		{"sample rate 44100", func(r *pb.PublishRequest) { r.SampleRate = 44100 }},
		{"sample rate 0", func(r *pb.PublishRequest) { r.SampleRate = 0 }},
		{"channels 0", func(r *pb.PublishRequest) { r.Channels = 0 }},
		{"channels 3", func(r *pb.PublishRequest) { r.Channels = 3 }},
		{"frame_ms 5", func(r *pb.PublishRequest) { r.FrameMs = 5 }},
		{"frame_ms 40", func(r *pb.PublishRequest) { r.FrameMs = 40 }},
		{"bitrate too low", func(r *pb.PublishRequest) { r.BitrateBps = 5999 }},
		{"bitrate too high", func(r *pb.PublishRequest) { r.BitrateBps = 256001 }},
		// label/source_kind are embedded in WELCOME/STREAM_EVENT control frames; an unbounded
		// value would exceed wire.MaxFrameBytes and break every subscriber in the room.
		{"label too long", func(r *pb.PublishRequest) { r.Label = strings.Repeat("x", 256) }},
		{"source_kind too long", func(r *pb.PublishRequest) { r.SourceKind = strings.Repeat("y", 65) }},
	}
	for _, tc := range invalid {
		res, err := a.Publish(context.Background(), validPublish(tc.mod))
		if err != nil {
			t.Fatalf("%s: Publish returned transport error (connection must stay open): %v", tc.name, err)
		}
		if res.GetOk() || res.GetReason() == "" || res.GetStreamId() != 0 {
			t.Fatalf("%s: PUBLISH_ERR = %+v", tc.name, res)
		}
	}
	// The connection survived all PUBLISH_ERR replies.
	barrier(t, a, colA, 1)
	// Boundary values are accepted.
	valid := []struct {
		name string
		mod  func(*pb.PublishRequest)
		want uint32
	}{
		{"mono 20ms 6000", func(r *pb.PublishRequest) { r.Channels = 1; r.FrameMs = 20; r.BitrateBps = 6000 }, 1},
		{"stereo 10ms 256000", func(r *pb.PublishRequest) { r.Channels = 2; r.FrameMs = 10; r.BitrateBps = 256000 }, 2},
	}
	for _, tc := range valid {
		res, err := a.Publish(context.Background(), validPublish(tc.mod))
		if err != nil {
			t.Fatalf("%s: %v", tc.name, err)
		}
		if !res.GetOk() || res.GetStreamId() != tc.want || res.GetReason() != "" {
			t.Fatalf("%s: PUBLISH_OK = %+v", tc.name, res)
		}
	}

	// Subscriber-only client publishing → ERROR{FORBIDDEN} + close.
	b := e.dial(t, e.invite("home", "subonly", false, true), newCollector())
	_, err := b.Publish(context.Background(), validPublish())
	se, ok := client.AsServerError(err)
	if !ok || se.Code != pb.Error_FORBIDDEN {
		t.Fatalf("sub-only publish err = %v, want FORBIDDEN", err)
	}
	expectServerError(t, b, pb.Error_FORBIDDEN)

	// Publisher-only client subscribing → ERROR{FORBIDDEN} + close.
	colC := newCollector()
	c := e.dial(t, e.invite("home", "pubonly", true, false), colC)
	// Unknown UNPUBLISH is ignored for a pub-only connection.
	if err := c.Unpublish(555); err != nil {
		t.Fatal(err)
	}
	barrier(t, c, colC, 2)
	if err := c.Subscribe([]uint32{1}, nil); err != nil {
		t.Fatal(err)
	}
	expectServerError(t, c, pb.Error_FORBIDDEN)
}

func TestBadMedia(t *testing.T) {
	e := newEnv(t, server.Limits{}, server.Options{})

	// MEDIA before any PUBLISH_REQ → PROTOCOL_ERROR (stream not owned).
	t.Run("media_before_publish", func(t *testing.T) {
		c := e.dial(t, e.invite("home", "m0", true, true), newCollector())
		if err := c.SendMedia(1, makeHeader(1, 480, 2, 0), []byte{1, 2}); err != nil {
			t.Fatal(err)
		}
		expectServerError(t, c, pb.Error_PROTOCOL_ERROR)
	})

	// Subscriber-only connection sending MEDIA → PROTOCOL_ERROR.
	t.Run("media_from_subscriber_only", func(t *testing.T) {
		c := e.dial(t, e.invite("home", "m1", false, true), newCollector())
		if err := c.SendMedia(1, makeHeader(1, 480, 2, 0), []byte{1, 2}); err != nil {
			t.Fatal(err)
		}
		expectServerError(t, c, pb.Error_PROTOCOL_ERROR)
	})

	// Each malformed body case uses a fresh publisher connection (id reuse is
	// fine because stream ids are freed when the connection closes).
	mkBody := func(streamID uint16, mutate func([]byte)) []byte {
		hdr := makeHeader(1, 480, 4, 0)
		payload := []byte{1, 2, 3, 4}
		body := wire.BuildMediaBody(streamID, hdr, payload)
		if mutate != nil {
			mutate(body)
		}
		return body
	}
	cases := []struct {
		name string
		body []byte
		raw  []byte // optional complete frame instead of body
		hdr  [wire.V2HeaderLen]byte
		pay  []byte
	}{
		{
			name: "pcm_only_flags",
			body: func() []byte {
				return wire.BuildMediaBody(1, makeHeaderNoOpus(0x01), []byte{1, 2, 3, 4})
			}(),
		},
		{
			name: "flags_zero",
			body: wire.BuildMediaBody(1, makeHeaderNoOpus(0x00), []byte{1, 2, 3, 4}),
		},
		{
			name: "bad_magic",
			body: mkBody(1, func(b []byte) { b[2] = 0x00; b[3] = 0x00 }),
		},
		{
			name: "bad_version",
			body: mkBody(1, func(b []byte) { b[4] = 1 }),
		},
		{
			name: "payload_len_too_large",
			body: wire.BuildMediaBody(1, wire.V2Header{Magic: wire.V2Magic, Version: 2, Flags: wire.V2FlagOpus, PayloadLen: 5}.Marshal(), []byte{1, 2, 3, 4}),
		},
		{
			name: "payload_len_too_small",
			body: wire.BuildMediaBody(1, wire.V2Header{Magic: wire.V2Magic, Version: 2, Flags: wire.V2FlagOpus, PayloadLen: 3}.Marshal(), []byte{1, 2, 3, 4}),
		},
		{
			name: "empty_payload",
			body: wire.BuildMediaBody(1, wire.V2Header{Magic: wire.V2Magic, Version: 2, Flags: wire.V2FlagOpus, PayloadLen: 0}.Marshal(), nil),
		},
		{
			name: "truncated_body",
			body: []byte{1, 0, 0x41, 0x44, 2, 0x08},
		},
		{
			name: "payload_1441",
			body: func() []byte {
				pl := bytes.Repeat([]byte{0x5A}, 1441)
				return wire.BuildMediaBody(1, makeHeader(1, 480, len(pl), 0), pl)
			}(),
		},
		{
			name: "media_frame_over_1500",
			body: func() []byte {
				// Body 1500 bytes → frame len 1501 > 1500.
				b := mkBody(1, nil)
				return append(b, make([]byte, 1500-len(b))...)
			}(),
		},
		{
			name: "unknown_stream_id",
			body: mkBody(2, nil),
		},
		{
			name: "stream_id_zero",
			body: mkBody(0, nil),
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			c := e.dial(t, e.invite("home", "pub-"+tc.name, true, false), newCollector())
			res, err := c.Publish(context.Background(), validPublish())
			if err != nil || !res.GetOk() || res.GetStreamId() != 1 {
				t.Fatalf("publish: %+v, %v", res, err)
			}
			if err := c.SendRawFrame(wire.TypeMedia, tc.body); err != nil {
				t.Fatalf("send bad media: %v", err)
			}
			expectServerError(t, c, pb.Error_PROTOCOL_ERROR)
			waitUntil(t, 2*time.Second, "room drained", func() bool {
				_, streams, _, _ := e.srv.RoomCounts("home")
				return streams == 0
			})
		})
	}
	// The server is still healthy after all malformed input.
	c := e.dial(t, e.invite("home", "healthy", true, false), newCollector())
	res, err := c.Publish(context.Background(), validPublish())
	if err != nil || !res.GetOk() {
		t.Fatalf("server unhealthy after bad media: %+v, %v", res, err)
	}
}

func makeHeaderNoOpus(flags uint8) [wire.V2HeaderLen]byte {
	return wire.V2Header{
		Magic:      wire.V2Magic,
		Version:    wire.V2Version,
		Flags:      flags, // Opus bit deliberately not forced
		Seq:        1,
		Timestamp:  480,
		PayloadLen: 4,
	}.Marshal()
}

func TestSlowSubscriberDropsOldest(t *testing.T) {
	const total = 700
	e := newEnv(t, server.Limits{}, server.Options{MediaQueueSize: 8, WriteTimeout: 2 * time.Second})
	colA := newCollector()
	a := e.dial(t, e.invite("home", "pub", true, false), colA)
	res, err := a.Publish(context.Background(), validPublish())
	if err != nil || !res.GetOk() || res.GetStreamId() != 1 {
		t.Fatalf("publish: %+v, %v", res, err)
	}

	colFast := newCollector()
	fast := e.dial(t, e.invite("home", "fast", false, true), colFast)
	if err := fast.Subscribe([]uint32{1}, nil); err != nil {
		t.Fatal(err)
	}
	barrier(t, fast, colFast, 1)

	// The slow subscriber blocks inside OnMedia on the first frame, stops
	// reading and has a tiny socket receive buffer so the server's writer
	// blocks and the bounded media queue overflows.
	colSlow := newCollector()
	colSlow.gate = make(chan struct{})
	slow := e.dial(t, e.invite("home", "slow", false, true), colSlow, func(o *client.DialOptions) { o.ReadBuffer = 4096 })
	// Registered after dial so it runs before the dial's cleanup (LIFO): the
	// client reader blocks in OnMedia until the gate is closed, and Close waits
	// for the reader goroutine. This keeps test failures from hanging cleanup.
	var gateOnce sync.Once
	releaseSlow := func() { gateOnce.Do(func() { close(colSlow.gate) }) }
	t.Cleanup(releaseSlow)
	if err := slow.Subscribe([]uint32{1}, nil); err != nil {
		t.Fatal(err)
	}
	barrier(t, slow, colSlow, 2)

	payload := bytes.Repeat([]byte{0x5A}, 1400)
	frames := make([][]byte, total)
	for i := 0; i < total; i++ {
		frames[i] = makeMediaRaw(1, uint32(i), payload, 0)
	}
	slowSession := slow.Welcome().GetSessionId()

	start := time.Now()
	for i := 0; i < total; i++ {
		if err := a.SendMedia(1, makeHeader(uint32(i), uint32(i)*480, len(payload), 0), payload); err != nil {
			t.Fatalf("publisher SendMedia %d: %v", i, err)
		}
		if i%8 == 7 {
			time.Sleep(time.Millisecond)
		}
	}
	sendElapsed := time.Since(start)
	if sendElapsed > 10*time.Second {
		t.Fatalf("publisher was blocked for %v (must never block on a slow subscriber)", sendElapsed)
	}

	// Wait until the server reports drops for the slow subscriber.
	waitUntil(t, 8*time.Second, "slow subscriber drops", func() bool {
		return e.srv.DroppedForSession(slowSession) > 0
	})

	// The fast subscriber receives every frame intact and in order.
	for i := 0; i < total; i++ {
		mf := waitCh(t, colFast.media, "fast subscriber frame")
		if !bytes.Equal(mf.Raw, frames[i]) {
			t.Fatalf("fast subscriber frame %d corrupted or out of order", i)
		}
	}
	expectNoCh(t, colFast.media, 100*time.Millisecond, "extra frame for fast subscriber")

	// Release the slow subscriber and drain what the server kept for it.
	releaseSlow()
	got := drainMedia(colSlow, 500*time.Millisecond)
	dropped := e.srv.DroppedForSession(slowSession)
	if dropped == 0 {
		t.Fatal("expected dropped frames for slow subscriber")
	}
	if len(got) == 0 {
		t.Fatal("slow subscriber received nothing")
	}
	if uint64(len(got)) >= total {
		t.Fatalf("slow subscriber received all %d frames; expected drops", len(got))
	}
	var prevSeq uint32
	for i, mf := range got {
		seq := uint32(mf.Header[4]) | uint32(mf.Header[5])<<8 | uint32(mf.Header[6])<<16 | uint32(mf.Header[7])<<24
		if i > 0 && seq <= prevSeq {
			t.Fatalf("slow frames not strictly increasing: %d after %d", seq, prevSeq)
		}
		prevSeq = seq
		if !bytes.Equal(mf.Raw, frames[seq]) {
			t.Fatalf("slow frame seq %d corrupted", seq)
		}
	}
	// Oldest were dropped, newest survived: the last frame is the final one.
	if prevSeq != total-1 {
		t.Fatalf("slow subscriber last seq = %d, want %d (newest frame must survive)", prevSeq, total-1)
	}
	// Delivered + dropped == sent (after the slow client fully drained).
	waitUntil(t, 3*time.Second, "slow drained count consistent", func() bool {
		return uint64(len(got))+e.srv.DroppedForSession(slowSession) == total
	})
}

func TestHeartbeatPingPongAndTimeout(t *testing.T) {
	t.Run("healthy_client_gets_ping_and_answers", func(t *testing.T) {
		e := newEnv(t, server.Limits{}, server.Options{Heartbeat: 80 * time.Millisecond, IdleTimeout: 320 * time.Millisecond})
		col := newCollector()
		c := e.dial(t, e.invite("home", "idle", false, true), col)
		if got := c.Welcome().GetHeartbeatMs(); got != 80 {
			t.Fatalf("Welcome.heartbeat_ms = %d, want 80 (test-injected heartbeat)", got)
		}
		// No client traffic: the server pings after ~heartbeat.
		select {
		case <-col.pings:
		case <-time.After(2 * time.Second):
			t.Fatal("no server PING received")
		}
		// Client auto-PONG keeps the connection alive beyond IdleTimeout.
		time.Sleep(450 * time.Millisecond)
		if err := c.SendPing(4242); err != nil {
			t.Fatalf("connection died despite auto-PONG: %v", err)
		}
		waitForPong := func() {
			t.Helper()
			for {
				select {
				case n := <-col.pongs:
					if n == 4242 {
						return
					}
				case <-time.After(2 * time.Second):
					t.Fatal("no PONG for client PING")
				}
			}
		}
		waitForPong()
		// Server pings keep coming while the client is quiet.
		select {
		case <-col.pings:
		case <-time.After(2 * time.Second):
			t.Fatal("no second server PING received")
		}
	})

	t.Run("silent_client_times_out", func(t *testing.T) {
		e := newEnv(t, server.Limits{}, server.Options{Heartbeat: 80 * time.Millisecond, IdleTimeout: 320 * time.Millisecond})
		col := newCollector()
		c := e.dial(t, e.invite("home", "mute", false, true), col, func(o *client.DialOptions) { o.DisableAutoPong = true })
		start := time.Now()
		// The server pings at least once and eventually sends ERROR{TIMEOUT}.
		select {
		case <-col.pings:
		case <-time.After(2 * time.Second):
			t.Fatal("no server PING before timeout")
		}
		se := expectServerError(t, c, pb.Error_TIMEOUT)
		elapsed := time.Since(start)
		if elapsed < 250*time.Millisecond {
			t.Fatalf("timeout fired too early: %v (idle timeout is 320ms)", elapsed)
		}
		if elapsed > 3*time.Second {
			t.Fatalf("timeout fired too late: %v", elapsed)
		}
		if se.Message == "" {
			t.Log("TIMEOUT error carries no message")
		}
		select {
		case code := <-col.errCodes:
			if code != pb.Error_TIMEOUT {
				t.Fatalf("OnError code = %s, want TIMEOUT", code)
			}
		case <-time.After(time.Second):
			t.Fatal("OnError callback not invoked for ERROR frame")
		}
	})

	t.Run("any_traffic_resets_idle_timer", func(t *testing.T) {
		e := newEnv(t, server.Limits{}, server.Options{Heartbeat: 80 * time.Millisecond, IdleTimeout: 320 * time.Millisecond})
		col := newCollector()
		c := e.dial(t, e.invite("home", "chatty", false, true), col, func(o *client.DialOptions) { o.DisableAutoPong = true })
		// Send client PINGs every 60ms for 500ms (> IdleTimeout): alive.
		for i := 0; i < 8; i++ {
			time.Sleep(60 * time.Millisecond)
			if err := c.SendPing(uint64(100 + i)); err != nil {
				t.Fatalf("SendPing %d: %v", i, err)
			}
		}
		select {
		case <-c.Done():
			t.Fatalf("connection closed despite regular traffic: %v", c.Err())
		default:
		}
		// Now go silent: the server must eventually time it out.
		expectServerError(t, c, pb.Error_TIMEOUT)
		// The server answered our PINGs with PONGs echoing the nonces.
		seen := map[uint64]bool{}
		for len(seen) < 8 {
			select {
			case n := <-col.pongs:
				seen[n] = true
			case <-time.After(2 * time.Second):
				t.Fatalf("only received %d/8 PONGs", len(seen))
			}
		}
		for i := 0; i < 8; i++ {
			if !seen[uint64(100+i)] {
				t.Fatalf("missing PONG for nonce %d", 100+i)
			}
		}
	})
}

func TestShutdownClosesConnections(t *testing.T) {
	e := newEnv(t, server.Limits{}, server.Options{})
	c := e.dial(t, e.invite("home", "a", false, true), newCollector())
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	if err := e.srv.Shutdown(ctx); err != nil {
		t.Fatalf("Shutdown: %v", err)
	}
	select {
	case <-c.Done():
	case <-time.After(2 * time.Second):
		t.Fatal("client connection not closed by Shutdown")
	}
	select {
	case err := <-e.serveErr:
		if err != nil {
			t.Fatalf("Serve returned %v after Shutdown, want nil", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Serve did not return after Shutdown")
	}
	// New connections are refused.
	_, err := e.tryDial(t, e.invite("home", "b", false, true), nil)
	if err == nil {
		t.Fatal("dial after Shutdown unexpectedly succeeded")
	}
	if se, ok := client.AsServerError(err); ok && se.Code == pb.Error_LIMIT_EXCEEDED {
		t.Fatalf("dial after Shutdown got LIMIT_EXCEEDED, want a connection failure")
	}
}

func TestUnknownFramesAndFieldsIgnored(t *testing.T) {
	e := newEnv(t, server.Limits{}, server.Options{})
	colA := newCollector()
	a := e.dial(t, e.invite("home", "a", true, true), colA)

	// Unknown non-media frame type is ignored.
	if err := a.SendRawFrame(0x7F, []byte("whatever")); err != nil {
		t.Fatal(err)
	}
	if err := a.SendRawFrame(0x00, nil); err != nil {
		t.Fatal(err)
	}
	// PING with an unknown protobuf field appended (field 15, varint 1):
	// proto3 decoders ignore unknown fields.
	pingBody, _ := proto.Marshal(&pb.Ping{Nonce: 777})
	pingBody = append(pingBody, 0x78, 0x01)
	if err := a.SendRawFrame(wire.TypePing, pingBody); err != nil {
		t.Fatal(err)
	}
	select {
	case n := <-colA.pongs:
		if n != 777 {
			t.Fatalf("PONG nonce = %d, want 777", n)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("no PONG for PING with unknown field")
	}
	// SUBSCRIBE with an unknown field appended still works.
	subBody, _ := proto.Marshal(&pb.Subscribe{Add: []uint32{}})
	subBody = append(subBody, 0x78, 0x01)
	if err := a.SendRawFrame(wire.TypeSubscribe, subBody); err != nil {
		t.Fatal(err)
	}
	barrier(t, a, colA, 778)

	// Publish normally and verify the connection stayed healthy.
	res, err := a.Publish(context.Background(), validPublish())
	if err != nil || !res.GetOk() {
		t.Fatalf("publish after unknown frames: %+v, %v", res, err)
	}

	// Raw AUTH with an unknown field appended is accepted.
	tc := e.rawTLS(t)
	tok := e.signToken(token.Claims{Room: "home", ID: "raw", Pub: false, Sub: true, Iat: time.Now().Unix(), Exp: time.Now().Add(time.Hour).Unix()})
	authBody, _ := proto.Marshal(&pb.AuthRequest{Token: tok, Device: "raw", ProtoMin: 1, ProtoMax: 1})
	authBody = append(authBody, 0x78, 0x01)
	if _, err := tc.Write(wire.BuildFrame(wire.TypeAuth, authBody)); err != nil {
		t.Fatal(err)
	}
	_ = tc.SetReadDeadline(time.Now().Add(3 * time.Second))
	fr, err := wire.ReadFrame(tc, wire.MaxFrameBytes)
	if err != nil {
		t.Fatalf("read WELCOME: %v", err)
	}
	if fr.Type != wire.TypeWelcome {
		t.Fatalf("got %s, want WELCOME", wire.TypeName(fr.Type))
	}
}

func TestProtocolViolationsClose(t *testing.T) {
	e := newEnv(t, server.Limits{}, server.Options{})

	t.Run("duplicate_auth", func(t *testing.T) {
		c := e.dial(t, e.invite("home", "dup", false, true), newCollector())
		tok := e.signToken(token.Claims{Room: "home", ID: "dup", Sub: true, Iat: time.Now().Unix(), Exp: time.Now().Add(time.Hour).Unix()})
		body, _ := proto.Marshal(&pb.AuthRequest{Token: tok, ProtoMin: 1, ProtoMax: 1})
		if err := c.SendRawFrame(wire.TypeAuth, body); err != nil {
			t.Fatal(err)
		}
		expectServerError(t, c, pb.Error_PROTOCOL_ERROR)
	})

	t.Run("server_only_frame_from_client", func(t *testing.T) {
		c := e.dial(t, e.invite("home", "srvonly", false, true), newCollector())
		if err := c.SendRawFrame(wire.TypeWelcome, nil); err != nil {
			t.Fatal(err)
		}
		expectServerError(t, c, pb.Error_PROTOCOL_ERROR)
	})

	t.Run("invalid_utf8_label_is_bad_request", func(t *testing.T) {
		// proto3 string validation: invalid UTF-8 fails proto.Unmarshal, so the request is
		// rejected as BAD_REQUEST + close (not PUBLISH_RESULT{ok=false}).
		c := e.dial(t, e.invite("home", "utf8label", true, true), newCollector())
		raw, err := proto.Marshal(validPublish())
		if err != nil {
			t.Fatal(err)
		}
		raw = append(raw, 0x32, 0x02, 0xFF, 0xFE) // field 6 (label) = invalid UTF-8
		if err := c.SendRawFrame(wire.TypePublishReq, raw); err != nil {
			t.Fatal(err)
		}
		expectServerError(t, c, pb.Error_BAD_REQUEST)
	})

	t.Run("malformed_subscribe_protobuf", func(t *testing.T) {
		c := e.dial(t, e.invite("home", "badsub", false, true), newCollector())
		if err := c.SendRawFrame(wire.TypeSubscribe, []byte{0xFF, 0xFF, 0xFF}); err != nil {
			t.Fatal(err)
		}
		expectServerError(t, c, pb.Error_BAD_REQUEST)
	})

	t.Run("malformed_ping_protobuf", func(t *testing.T) {
		c := e.dial(t, e.invite("home", "badping", false, true), newCollector())
		if err := c.SendRawFrame(wire.TypePing, []byte{0xFF, 0xFF, 0xFF}); err != nil {
			t.Fatal(err)
		}
		expectServerError(t, c, pb.Error_BAD_REQUEST)
	})

	t.Run("oversized_control_frame", func(t *testing.T) {
		c := e.dial(t, e.invite("home", "big", false, true), newCollector())
		// Manually write a frame header claiming 16385 bytes (over the 16384 limit).
		hdr := []byte{0x01, 0x40, 0x00, 0x00, wire.TypePing} // 0x4001 = 16385
		if err := c.WriteRaw(hdr); err != nil {
			t.Fatal(err)
		}
		expectServerError(t, c, pb.Error_BAD_REQUEST)
	})

	t.Run("zero_length_frame", func(t *testing.T) {
		c := e.dial(t, e.invite("home", "zero", false, true), newCollector())
		if err := c.WriteRaw([]byte{0, 0, 0, 0}); err != nil {
			t.Fatal(err)
		}
		expectServerError(t, c, pb.Error_BAD_REQUEST)
	})

	t.Run("client_disconnect_cleans_up", func(t *testing.T) {
		col := newCollector()
		c := e.dial(t, e.invite("cleanup", "c", true, false), col)
		if res, err := c.Publish(context.Background(), validPublish()); err != nil || !res.GetOk() {
			t.Fatalf("publish: %+v, %v", res, err)
		}
		if _, streams, pubs, ok := e.srv.RoomCounts("cleanup"); !ok || streams != 1 || pubs != 1 {
			t.Fatalf("counts before close: ok=%v streams=%d pubs=%d", ok, streams, pubs)
		}
		_ = c.Close()
		waitUntil(t, 2*time.Second, "cleanup room removed", func() bool {
			_, _, _, ok := e.srv.RoomCounts("cleanup")
			return !ok
		})
	})
}

func TestDialRejectsWrongCAOrHost(t *testing.T) {
	e := newEnv(t, server.Limits{}, server.Options{})
	inv := e.invite("home", "a", false, true)
	parsed, _, err := token.ParseInvite(inv)
	if err != nil {
		t.Fatal(err)
	}

	// Wrong pinned CA: the client must refuse the server certificate.
	otherCA, err := certgen.GenerateCA(time.Now())
	if err != nil {
		t.Fatal(err)
	}
	opts := client.DialOptions{Host: parsed.Host, Port: parsed.Port, CA: otherCA.Cert, Token: parsed.Token, Timeout: 3 * time.Second}
	if _, err := client.Dial(context.Background(), opts); err == nil {
		t.Fatal("dial with wrong pinned CA unexpectedly succeeded")
	} else if _, isServer := client.AsServerError(err); isServer {
		t.Fatalf("expected TLS verification failure, got %v", err)
	}

	// Server certificate without 127.0.0.1 in its SANs: pinned CA alone is not
	// enough, host verification must also fail.
	ca2, err := certgen.GenerateCA(time.Now())
	if err != nil {
		t.Fatal(err)
	}
	leafKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{
		SerialNumber:          big.NewInt(42),
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(24 * time.Hour),
		KeyUsage:              x509.KeyUsageDigitalSignature,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		DNSNames:              []string{"other.example.com"},
		BasicConstraintsValid: true,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, ca2.Cert, &leafKey.PublicKey, ca2.Key)
	if err != nil {
		t.Fatal(err)
	}
	leafCertPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	keyDER, err := x509.MarshalECPrivateKey(leafKey)
	if err != nil {
		t.Fatal(err)
	}
	leafKeyPEM := pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER})
	tlsCert, err := tls.X509KeyPair(leafCertPEM, leafKeyPEM)
	if err != nil {
		t.Fatal(err)
	}
	srv2, err := server.New(server.Limits{}, tlsCert, e.tokenKey, server.Options{Logger: slog.New(slog.NewTextHandler(io.Discard, nil))})
	if err != nil {
		t.Fatal(err)
	}
	ln2, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	go func() { _ = srv2.Serve(ln2) }()
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		_ = srv2.Shutdown(ctx)
	})
	_, portStr, _ := net.SplitHostPort(ln2.Addr().String())
	port2, _ := strconv.Atoi(portStr)
	tok2 := e.signToken(token.Claims{Room: "home", ID: "a", Sub: true, Iat: time.Now().Unix(), Exp: time.Now().Add(time.Hour).Unix()})
	badHost := client.DialOptions{Host: "127.0.0.1", Port: port2, CA: ca2.Cert, Token: tok2, Timeout: 3 * time.Second}
	if _, err := client.Dial(context.Background(), badHost); err == nil {
		t.Fatal("dial to certificate without matching IP SAN unexpectedly succeeded")
	} else if !strings.Contains(err.Error(), "certificate") {
		t.Fatalf("expected certificate verification error, got %v", err)
	}
}
