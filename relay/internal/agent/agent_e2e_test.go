package agent

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/binary"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"sync"
	"testing"
	"time"

	"github.com/sheenling/AudioDrop/relay/internal/certgen"
	"github.com/sheenling/AudioDrop/relay/internal/client"
	"github.com/sheenling/AudioDrop/relay/internal/pb"
	"github.com/sheenling/AudioDrop/relay/internal/server"
	"github.com/sheenling/AudioDrop/relay/internal/token"
	"github.com/sheenling/AudioDrop/relay/internal/wire"
)

// fakeEncoder produces deterministic pseudo-Opus packets (the relay never
// looks inside the payload) and records the PCM it was asked to encode. It
// lets the full agent stack run on Windows where libopus is unavailable.
type fakeEncoder struct {
	channels int
	bitrate  int
	mu       sync.Mutex
	frames   [][]int16
}

func (f *fakeEncoder) SetBitrate(bps int) error {
	f.bitrate = bps
	return nil
}

func (f *fakeEncoder) Encode(pcm []int16, frameSamples int) ([]byte, error) {
	if len(pcm) != frameSamples*f.channels {
		return nil, fmt.Errorf("fake encoder: got %d samples, want %d", len(pcm), frameSamples*f.channels)
	}
	f.mu.Lock()
	seq := len(f.frames)
	f.frames = append(f.frames, append([]int16(nil), pcm...))
	f.mu.Unlock()
	pkt := make([]byte, 24)
	pkt[0] = 0xF8
	pkt[1] = byte(seq)
	pkt[2] = byte(seq >> 8)
	for i := 3; i < len(pkt); i++ {
		pkt[i] = byte(seq*3 + i)
	}
	return pkt, nil
}

func (f *fakeEncoder) Close() error { return nil }

func (f *fakeEncoder) snapshot() [][]int16 {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([][]int16, len(f.frames))
	copy(out, f.frames)
	return out
}

type relayEnv struct {
	t    *testing.T
	ca   *certgen.KeyPair
	key  []byte
	srv  *server.Server
	host string
	port int
	addr string
}

func newTestKey() []byte {
	key := make([]byte, token.KeySize)
	for i := range key {
		key[i] = byte(0x10 + i*3)
	}
	return key
}

// startRelay starts a relay server on listenAddr (retrying briefly so a
// restart on the same port is reliable) and registers cleanup.
func startRelay(t *testing.T, ca *certgen.KeyPair, key []byte, listenAddr string) (*server.Server, string) {
	t.Helper()
	leaf, err := certgen.IssueServerCert(ca, []string{"127.0.0.1"}, time.Now())
	if err != nil {
		t.Fatalf("IssueServerCert: %v", err)
	}
	cert, err := tls.X509KeyPair(leaf.CertPEM, leaf.KeyPEM)
	if err != nil {
		t.Fatalf("X509KeyPair: %v", err)
	}
	srv, err := server.New(server.Limits{}, cert, key, server.Options{Logger: discardLogger()})
	if err != nil {
		t.Fatalf("server.New: %v", err)
	}
	var ln net.Listener
	deadline := time.Now().Add(3 * time.Second)
	for {
		ln, err = net.Listen("tcp", listenAddr)
		if err == nil {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("listen %s: %v", listenAddr, err)
		}
		time.Sleep(25 * time.Millisecond)
	}
	go func() { _ = srv.Serve(ln) }()
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		_ = srv.Shutdown(ctx)
	})
	return srv, ln.Addr().String()
}

func stopRelay(srv *server.Server) {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	_ = srv.Shutdown(ctx)
}

func newRelayEnv(t *testing.T) *relayEnv {
	t.Helper()
	ca, err := certgen.GenerateCA(time.Now())
	if err != nil {
		t.Fatal(err)
	}
	key := newTestKey()
	srv, addr := startRelay(t, ca, key, "127.0.0.1:0")
	host, portStr, err := net.SplitHostPort(addr)
	if err != nil {
		t.Fatal(err)
	}
	port, _ := strconv.Atoi(portStr)
	return &relayEnv{t: t, ca: ca, key: key, srv: srv, host: host, port: port, addr: addr}
}

func (e *relayEnv) invite(room, id string, pub, sub bool) string {
	e.t.Helper()
	tok, err := token.Issue(e.key, token.Claims{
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

// spyClient is a test relay client capturing events/media in channels.
type spyClient struct {
	conn   *client.Conn
	events chan *pb.StreamEvent
	media  chan client.MediaFrame
	pongs  chan uint64
}

func (e *relayEnv) dialSpy(inv, device string) *spyClient {
	e.t.Helper()
	parsed, caCert, err := token.ParseInvite(inv)
	if err != nil {
		e.t.Fatalf("ParseInvite: %v", err)
	}
	spy := &spyClient{
		events: make(chan *pb.StreamEvent, 64),
		media:  make(chan client.MediaFrame, 512),
		pongs:  make(chan uint64, 16),
	}
	c, err := client.Dial(context.Background(), client.DialOptions{
		Host: parsed.Host, Port: parsed.Port, CA: caCert, Token: parsed.Token,
		Device: device, Timeout: 4 * time.Second,
		Handlers: client.Handlers{
			OnEvent: func(ev *pb.StreamEvent) { spy.events <- ev },
			OnMedia: func(mf client.MediaFrame) { spy.media <- mf },
			OnPong:  func(n uint64) { spy.pongs <- n },
		},
	})
	if err != nil {
		e.t.Fatalf("dial %s: %v", device, err)
	}
	spy.conn = c
	e.t.Cleanup(func() { _ = c.Close() })
	return spy
}

func (s *spyClient) barrier(t *testing.T, nonce uint64) {
	t.Helper()
	if err := s.conn.SendPing(nonce); err != nil {
		t.Fatalf("SendPing: %v", err)
	}
	deadline := time.After(4 * time.Second)
	for {
		select {
		case n := <-s.pongs:
			if n == nonce {
				return
			}
		case <-s.conn.Done():
			t.Fatalf("connection closed during barrier: %v", s.conn.Err())
		case <-deadline:
			t.Fatalf("barrier timeout for nonce %d", nonce)
		}
	}
}

func (s *spyClient) nextEvent(t *testing.T) *pb.StreamEvent {
	t.Helper()
	select {
	case ev := <-s.events:
		return ev
	case <-time.After(5 * time.Second):
		t.Fatal("timed out waiting for STREAM_EVENT")
		return nil
	}
}

func (s *spyClient) nextMedia(t *testing.T) client.MediaFrame {
	t.Helper()
	select {
	case mf := <-s.media:
		return mf
	case <-time.After(5 * time.Second):
		t.Fatal("timed out waiting for MEDIA")
		return client.MediaFrame{}
	}
}

type fakeEncState struct {
	mu       sync.Mutex
	encoders []*fakeEncoder
}

func (f *fakeEncState) factory() EncoderFactory {
	return func(sampleRate, channels int) (Encoder, error) {
		if sampleRate != 48000 {
			return nil, fmt.Errorf("unexpected sample rate %d", sampleRate)
		}
		e := &fakeEncoder{channels: channels}
		f.mu.Lock()
		f.encoders = append(f.encoders, e)
		f.mu.Unlock()
		return e, nil
	}
}

func (f *fakeEncState) list() []*fakeEncoder {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]*fakeEncoder(nil), f.encoders...)
}

// startAgent runs ag.Run in the background and returns a stop function.
func startAgent(t *testing.T, ag *Agent) (stop func()) {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- ag.Run(ctx) }()
	var once sync.Once
	stop = func() {
		once.Do(func() {
			cancel()
			select {
			case err := <-done:
				if err != nil {
					t.Errorf("agent.Run returned error: %v", err)
				}
			case <-time.After(8 * time.Second):
				t.Error("agent did not stop in time")
			}
		})
	}
	t.Cleanup(stop)
	return stop
}

func TestAgentPublishToneEndToEnd(t *testing.T) {
	e := newRelayEnv(t)
	agentInv := e.invite("studio", "agent", true, true)
	listenerInv := e.invite("studio", "listener", false, true)
	cfg := &Config{
		Invite:  agentInv,
		Publish: []PublishConfig{{Label: "tone", Source: "tone", FreqHz: 440, Channels: 2}},
	}
	encs := &fakeEncState{}
	ag, err := New(cfg, Options{
		Logger:     discardLogger(),
		NewEncoder: encs.factory(),
		MinBackoff: 30 * time.Millisecond,
		MaxBackoff: 100 * time.Millisecond,
	})
	if err != nil {
		t.Fatalf("agent.New: %v", err)
	}
	stop := startAgent(t, ag)
	defer stop()

	spy := e.dialSpy(listenerInv, "listener")
	ev := spy.nextEvent(t)
	if ev.GetKind() != pb.StreamEvent_JOINED || ev.GetStreamId() != 1 || ev.GetIdentity() != "agent" {
		t.Fatalf("JOINED = %+v", ev)
	}
	si := ev.GetStream()
	if si.GetLabel() != "tone" || si.GetSourceKind() != "tone" || si.GetChannels() != 2 || si.GetFrameMs() != 10 || si.GetBitrateBps() != 96000 {
		t.Fatalf("JOINED stream info = %+v", si)
	}
	if err := spy.conn.Subscribe([]uint32{1}, nil); err != nil {
		t.Fatalf("Subscribe: %v", err)
	}
	spy.barrier(t, 1)

	// Collect 10 consecutive frames from the fake encoder.
	var got []client.MediaFrame
	deadline := time.After(6 * time.Second)
	for len(got) < 10 {
		select {
		case mf := <-spy.media:
			got = append(got, mf)
		case <-deadline:
			t.Fatalf("only received %d/10 frames", len(got))
		}
	}
	// Allow the recorded stream to start at some base seq: JOINED is delivered
	// asynchronously, so frames sent before our SUBSCRIBE reached the server
	// are legitimately not forwarded. From the first received frame on, seq
	// and timestamp must be strictly consecutive and payloads must match the
	// fake encoder output for that seq.
	base := uint32(0)
	for i, mf := range got {
		if mf.StreamID != 1 {
			t.Fatalf("frame %d stream id = %d", i, mf.StreamID)
		}
		hdr, err := wire.ParseV2Header(mf.Header[:])
		if err != nil {
			t.Fatalf("frame %d header: %v", i, err)
		}
		if hdr.Magic != wire.V2Magic || hdr.Version != 2 || !hdr.Opus() {
			t.Fatalf("frame %d header fields = %+v", i, hdr)
		}
		if i == 0 {
			base = hdr.Seq
			if base > 5 {
				t.Fatalf("first received frame has seq %d; subscriber started too late for this test", base)
			}
		}
		if hdr.Seq != base+uint32(i) || hdr.Timestamp != hdr.Seq*480 {
			t.Fatalf("frame %d seq=%d ts=%d, want seq=%d ts=%d", i, hdr.Seq, hdr.Timestamp, base+uint32(i), (base+uint32(i))*480)
		}
		hasReset := hdr.Flags&wire.V2FlagReset != 0
		if hasReset != (hdr.Seq == 0) {
			t.Fatalf("frame seq %d flags=%02X: reset bit must be set exactly on seq 0", hdr.Seq, hdr.Flags)
		}
		if int(hdr.PayloadLen) != len(mf.Payload) || len(mf.Payload) != 24 {
			t.Fatalf("frame %d payload len header=%d actual=%d", i, hdr.PayloadLen, len(mf.Payload))
		}
		// Payload must be the fake encoder output for this sequence number.
		for j := 0; j < 24; j++ {
			var wantB byte
			switch j {
			case 0:
				wantB = 0xF8
			case 1:
				wantB = byte(hdr.Seq)
			case 2:
				wantB = byte(hdr.Seq >> 8)
			default:
				wantB = byte(hdr.Seq*3 + uint32(j))
			}
			if mf.Payload[j] != wantB {
				t.Fatalf("frame seq %d payload[%d] = %02X, want %02X", hdr.Seq, j, mf.Payload[j], wantB)
			}
		}
		// Exact wire bytes: relaying must not alter anything.
		want := wire.BuildFrame(wire.TypeMedia, wire.BuildMediaBody(1, mf.Header, mf.Payload))
		if !bytes.Equal(mf.Raw, want) {
			t.Fatalf("frame %d raw bytes mismatch", i)
		}
	}
	// Fake encoder saw real PCM from the tone generator: 960 samples per frame
	// (480 x 2 channels), non-silent and within the 0.25 amplitude.
	encList := encs.list()
	if len(encList) != 1 {
		t.Fatalf("encoders created = %d, want 1", len(encList))
	}
	if encList[0].bitrate != 96000 {
		t.Fatalf("encoder bitrate = %d, want 96000", encList[0].bitrate)
	}
	frames := encList[0].snapshot()
	if len(frames) < 10 {
		t.Fatalf("encoder frames = %d, want >= 10", len(frames))
	}
	for i := 0; i < 10; i++ {
		if len(frames[i]) != 960 {
			t.Fatalf("encoder frame %d len = %d, want 960", i, len(frames[i]))
		}
	}
	nonZero := 0
	for _, s := range frames[0] {
		if s != 0 {
			nonZero++
		}
		if s > 8192 || s < -8192 {
			t.Fatalf("tone sample %d out of amplitude bounds", s)
		}
	}
	if nonZero < 100 {
		t.Fatalf("tone frame looks silent (%d non-zero samples)", nonZero)
	}

	// Stopping the agent closes the connection: listener receives GONE.
	stop()
	select {
	case ev := <-spy.events:
		for ev != nil {
			if ev.GetKind() == pb.StreamEvent_GONE && ev.GetStreamId() == 1 && ev.GetIdentity() == "agent" {
				return
			}
			ev = spy.nextEvent(t)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("no GONE event after agent stopped")
	}
}

func TestAgentRecordsStreamsToOggOpus(t *testing.T) {
	e := newRelayEnv(t)
	recDir := filepath.Join(t.TempDir(), "recordings")
	agentInv := e.invite("room1", "recorder", true, true)
	cfg := &Config{
		Invite: agentInv,
		Record: RecordConfig{Enabled: true, Dir: recDir, Streams: []string{"*"}},
	}
	ag, err := New(cfg, Options{Logger: discardLogger(), MinBackoff: 30 * time.Millisecond, MaxBackoff: 100 * time.Millisecond})
	if err != nil {
		t.Fatalf("agent.New: %v", err)
	}
	stop := startAgent(t, ag)
	defer stop()

	// Wait until the agent has authenticated into the room (room exists in
	// server stats with at least one client).
	waitFor(t, 4*time.Second, "agent joined room", func() bool {
		clients, _, _, ok := e.srv.RoomCounts("room1")
		return ok && clients >= 1
	})

	speaker := e.dialSpy(e.invite("room1", "speaker", true, false), "speaker")
	req := &pb.PublishRequest{Codec: pb.Codec_CODEC_OPUS, SampleRate: 48000, Channels: 2, FrameMs: 10, BitrateBps: 96000, Label: "mic", SourceKind: "mic"}
	res, err := speaker.conn.Publish(context.Background(), req)
	if err != nil || !res.GetOk() || res.GetStreamId() != 1 {
		t.Fatalf("speaker publish: %+v, %v", res, err)
	}
	// Give the agent time to process JOINED and send SUBSCRIBE.
	time.Sleep(300 * time.Millisecond)

	const n = 12
	sent := make([][]byte, n)
	for i := 0; i < n; i++ {
		pkt := make([]byte, 30+i)
		pkt[0] = 0xF8
		pkt[1] = byte(i)
		for j := 2; j < len(pkt); j++ {
			pkt[j] = byte(i + j)
		}
		sent[i] = pkt
		hdr := wire.V2Header{Magic: wire.V2Magic, Version: wire.V2Version, Flags: wire.V2FlagOpus, Seq: uint32(i), Timestamp: uint32(i * 480), PayloadLen: uint16(len(pkt))}.Marshal()
		if err := speaker.conn.SendMedia(1, hdr, pkt); err != nil {
			t.Fatalf("SendMedia %d: %v", i, err)
		}
		time.Sleep(4 * time.Millisecond)
	}
	speaker.barrier(t, 50)
	if err := speaker.conn.Unpublish(1); err != nil {
		t.Fatalf("Unpublish: %v", err)
	}

	// Wait for the finalized recording file.
	var files []string
	waitFor(t, 5*time.Second, "recording file", func() bool {
		entries, err := os.ReadDir(recDir)
		if err != nil {
			return false
		}
		files = files[:0]
		for _, en := range entries {
			if filepath.Ext(en.Name()) == ".opus" {
				files = append(files, filepath.Join(recDir, en.Name()))
			}
		}
		return len(files) == 1
	})
	pages := parseOggFile(t, files[0])
	if len(pages) < 3 {
		t.Fatalf("recording pages = %d", len(pages))
	}
	head := pages[0].data
	if string(head[0:8]) != "OpusHead" || head[9] != 2 {
		t.Fatalf("OpusHead = % x", head)
	}
	if pages[len(pages)-1].headerType&0x04 == 0 {
		t.Fatal("recording lacks EOS page (not finalized)")
	}
	pkts := oggPackets(t, pages)[2:]
	if len(pkts) == 0 || len(pkts) > n {
		t.Fatalf("recorded packets = %d, want 1..%d", len(pkts), n)
	}
	// Recorded packets must be a contiguous suffix of what the speaker sent
	// (the agent's SUBSCRIBE may race with the first frames).
	start := n - len(pkts)
	for i, p := range pkts {
		if !bytes.Equal(p, sent[start+i]) {
			t.Fatalf("recorded packet %d does not match sent packet %d", i, start+i)
		}
	}
	if pages[len(pages)-1].granule != int64(len(pkts)*480) {
		t.Fatalf("final granule = %d, want %d", pages[len(pages)-1].granule, len(pkts)*480)
	}

	// Second session for the same stream id/label produces a second file.
	res, err = speaker.conn.Publish(context.Background(), req)
	if err != nil || !res.GetOk() || res.GetStreamId() != 1 {
		t.Fatalf("second publish: %+v, %v", res, err)
	}
	time.Sleep(300 * time.Millisecond)
	for i := 0; i < 5; i++ {
		pkt := []byte{0xF8, byte(100 + i), 1, 2, 3}
		hdr := wire.V2Header{Magic: wire.V2Magic, Version: wire.V2Version, Flags: wire.V2FlagOpus, Seq: uint32(i), Timestamp: uint32(i * 480), PayloadLen: uint16(len(pkt))}.Marshal()
		if err := speaker.conn.SendMedia(1, hdr, pkt); err != nil {
			t.Fatalf("SendMedia %d: %v", i, err)
		}
		time.Sleep(4 * time.Millisecond)
	}
	speaker.barrier(t, 51)
	if err := speaker.conn.Unpublish(1); err != nil {
		t.Fatal(err)
	}
	waitFor(t, 5*time.Second, "second recording file", func() bool {
		entries, _ := os.ReadDir(recDir)
		count := 0
		for _, en := range entries {
			if filepath.Ext(en.Name()) == ".opus" {
				count++
			}
		}
		return count == 2
	})
	// Stopping the agent finalizes everything cleanly.
	stop()
}

func TestAgentExecSourcePublishAndUnpublishOnEOF(t *testing.T) {
	t.Setenv("AD_AGENT_HELPER", "1")
	t.Setenv("AD_AGENT_HELPER_SAMPLES", "9600") // 20 frames of 480 mono samples
	e := newRelayEnv(t)
	agentInv := e.invite("pipe", "agent", true, false)
	listenerInv := e.invite("pipe", "listener", false, true)
	cfg := &Config{
		Invite: agentInv,
		Publish: []PublishConfig{{
			Label:    "pipe",
			Source:   "exec",
			Cmd:      []string{os.Args[0], "-test.run=^TestAgentHelperProcess$"},
			Channels: 1,
		}},
	}
	encs := &fakeEncState{}
	ag, err := New(cfg, Options{Logger: discardLogger(), NewEncoder: encs.factory(), MinBackoff: 30 * time.Millisecond, MaxBackoff: 100 * time.Millisecond})
	if err != nil {
		t.Fatalf("agent.New: %v", err)
	}
	stop := startAgent(t, ag)
	defer stop()

	spy := e.dialSpy(listenerInv, "listener")
	ev := spy.nextEvent(t)
	if ev.GetKind() != pb.StreamEvent_JOINED || ev.GetStreamId() != 1 || ev.GetStream().GetSourceKind() != "exec" || ev.GetStream().GetChannels() != 1 {
		t.Fatalf("JOINED = %+v", ev)
	}
	if err := spy.conn.Subscribe([]uint32{1}, nil); err != nil {
		t.Fatal(err)
	}
	// Wait for LEFT: the helper emits 20 frames then exits; the agent must
	// unpublish the stream when the source reaches EOF.
	var left *pb.StreamEvent
	deadline := time.After(6 * time.Second)
	for left == nil {
		select {
		case ev := <-spy.events:
			if ev.GetKind() == pb.StreamEvent_LEFT && ev.GetStreamId() == 1 {
				left = ev
			}
		case <-deadline:
			t.Fatal("timed out waiting for LEFT after exec source EOF")
		}
	}
	var frames []client.MediaFrame
	for {
		select {
		case mf := <-spy.media:
			frames = append(frames, mf)
			continue
		default:
		}
		break
	}
	// The fake encoder must have seen all 20 frames of 480 samples each.
	var enc *fakeEncoder
	waitFor(t, 3*time.Second, "encoder to finish 20 frames", func() bool {
		list := encs.list()
		if len(list) != 1 {
			return false
		}
		enc = list[0]
		return len(enc.snapshot()) >= 20
	})
	pcm := enc.snapshot()
	if len(pcm) > 20 {
		t.Fatalf("encoder frames = %d, want 20", len(pcm))
	}
	if len(pcm[0]) != 480 || len(pcm[19]) != 480 {
		t.Fatalf("mono frame sample counts: %d, %d", len(pcm[0]), len(pcm[19]))
	}
	// Helper sample k has value int16(k - 4800).
	if pcm[0][0] != -4800 || pcm[0][479] != -4321 {
		t.Fatalf("frame 0 content = %d..%d", pcm[0][0], pcm[0][479])
	}
	if pcm[19][0] != 4320 || pcm[19][479] != 4799 {
		t.Fatalf("frame 19 content = %d..%d", pcm[19][0], pcm[19][479])
	}
	// The subscriber should have received at least some frames with increasing
	// sequence numbers before the LEFT event.
	if len(frames) < 1 {
		t.Log("subscriber received no frames before LEFT (subscribe raced the 200 ms source)")
	}
	var prev uint32
	for i, mf := range frames {
		hdr, err := wire.ParseV2Header(mf.Header[:])
		if err != nil {
			t.Fatalf("frame %d header: %v", i, err)
		}
		if i > 0 && hdr.Seq <= prev {
			t.Fatalf("seq not increasing: %d after %d", hdr.Seq, prev)
		}
		prev = hdr.Seq
		if hdr.Timestamp != hdr.Seq*480 {
			t.Fatalf("frame seq %d timestamp %d", hdr.Seq, hdr.Timestamp)
		}
	}
	// The room no longer has the stream, but the agent stays connected.
	waitFor(t, 3*time.Second, "stream removed", func() bool {
		_, streams, _, ok := e.srv.RoomCounts("pipe")
		return ok && streams == 0
	})
	if spy.conn.Err() != nil {
		t.Fatalf("listener connection died: %v", spy.conn.Err())
	}
}

// TestAgentHelperProcess is the child PCM generator for the exec test.
func TestAgentHelperProcess(t *testing.T) {
	if os.Getenv("AD_AGENT_HELPER") != "1" {
		return
	}
	n, _ := strconv.Atoi(os.Getenv("AD_AGENT_HELPER_SAMPLES"))
	buf := make([]byte, n*2)
	for i := 0; i < n; i++ {
		binary.LittleEndian.PutUint16(buf[2*i:], uint16(int16(i-4800)))
	}
	// Write in chunks to resemble a pipe.
	for off := 0; off < len(buf); off += 640 {
		end := off + 640
		if end > len(buf) {
			end = len(buf)
		}
		if _, err := os.Stdout.Write(buf[off:end]); err != nil {
			os.Exit(1)
		}
	}
	os.Exit(0)
}

// dialSpyWithOpts dials with handlers attached before the handshake so no
// event or media frame can be missed.
func dialSpyWithOpts(t *testing.T, opts client.DialOptions) (*spyClient, error) {
	t.Helper()
	spy := &spyClient{
		events: make(chan *pb.StreamEvent, 64),
		media:  make(chan client.MediaFrame, 512),
		pongs:  make(chan uint64, 16),
	}
	opts.Handlers = client.Handlers{
		OnEvent: func(ev *pb.StreamEvent) { spy.events <- ev },
		OnMedia: func(mf client.MediaFrame) { spy.media <- mf },
		OnPong:  func(n uint64) { spy.pongs <- n },
	}
	c, err := client.Dial(context.Background(), opts)
	if err != nil {
		return nil, err
	}
	spy.conn = c
	return spy, nil
}

func TestAgentReconnectsAndRepublishes(t *testing.T) {
	ca, err := certgen.GenerateCA(time.Now())
	if err != nil {
		t.Fatal(err)
	}
	key := newTestKey()
	srv1, addr := startRelay(t, ca, key, "127.0.0.1:0")
	host, portStr, _ := net.SplitHostPort(addr)
	port, _ := strconv.Atoi(portStr)
	mkInv := func(id string, pub, sub bool) string {
		tok, err := token.Issue(key, token.Claims{Room: "recon", ID: id, Pub: pub, Sub: sub, Iat: time.Now().Unix(), Exp: time.Now().Add(time.Hour).Unix()})
		if err != nil {
			t.Fatal(err)
		}
		code, err := token.EncodeInvite(host, port, ca.Cert.Raw, tok)
		if err != nil {
			t.Fatal(err)
		}
		return code
	}
	agentInv := mkInv("agent", true, false)
	listenerInv := mkInv("listener", false, true)
	listenerOpts := func() client.DialOptions {
		parsed, caCert, err := token.ParseInvite(listenerInv)
		if err != nil {
			t.Fatal(err)
		}
		return client.DialOptions{Host: parsed.Host, Port: parsed.Port, CA: caCert, Token: parsed.Token, Device: "listener", Timeout: 3 * time.Second}
	}

	cfg := &Config{Invite: agentInv, Publish: []PublishConfig{{Label: "tone", Source: "tone", Channels: 1}}}
	encs := &fakeEncState{}
	ag, err := New(cfg, Options{Logger: discardLogger(), NewEncoder: encs.factory(), MinBackoff: 30 * time.Millisecond, MaxBackoff: 80 * time.Millisecond})
	if err != nil {
		t.Fatal(err)
	}
	stop := startAgent(t, ag)
	defer stop()

	// First server: the agent publishes its tone stream.
	spy1, err := dialSpyWithOpts(t, listenerOpts())
	if err != nil {
		t.Fatalf("first listener dial: %v", err)
	}
	t.Cleanup(func() { _ = spy1.conn.Close() })
	// The agent may publish before or after the listener joins: accept either
	// the WELCOME snapshot or a JOINED event.
	joined1 := false
	for _, si := range spy1.conn.Welcome().GetStreams() {
		if si.GetIdentity() == "agent" && si.GetLabel() == "tone" {
			joined1 = true
		}
	}
	if !joined1 {
		select {
		case ev := <-spy1.events:
			if ev.GetKind() != pb.StreamEvent_JOINED || ev.GetIdentity() != "agent" {
				t.Fatalf("first JOINED = %+v", ev)
			}
		case <-time.After(4 * time.Second):
			t.Fatal("first server: agent stream never appeared")
		}
	}

	// Kill the server and restart a fresh one on the same address with the
	// same CA/key: the agent reconnects and republishes with the same invite.
	stopRelay(srv1)
	startRelay(t, ca, key, addr)

	deadline := time.Now().Add(10 * time.Second)
	var spy2 *spyClient
	var sid2 uint32
	for spy2 == nil {
		if time.Now().After(deadline) {
			t.Fatal("agent did not reconnect and republish in time")
		}
		spy, err := dialSpyWithOpts(t, listenerOpts())
		if err != nil {
			time.Sleep(100 * time.Millisecond)
			continue
		}
		found := false
		var sid uint32
		for _, si := range spy.conn.Welcome().GetStreams() {
			if si.GetIdentity() == "agent" && si.GetLabel() == "tone" {
				found = true
				sid = si.GetStreamId()
			}
		}
		if !found {
			select {
			case ev := <-spy.events:
				if ev.GetKind() == pb.StreamEvent_JOINED && ev.GetIdentity() == "agent" && ev.GetStream().GetLabel() == "tone" {
					found = true
					sid = ev.GetStreamId()
				}
			case <-time.After(700 * time.Millisecond):
			}
		}
		if found {
			spy2, sid2 = spy, sid
			break
		}
		_ = spy.conn.Close()
	}
	t.Cleanup(func() { _ = spy2.conn.Close() })
	if err := spy2.conn.Subscribe([]uint32{sid2}, nil); err != nil {
		t.Fatal(err)
	}
	spy2.barrier(t, 7)
	select {
	case mf := <-spy2.media:
		if mf.StreamID != uint16(sid2) {
			t.Fatalf("media stream id = %d, want %d", mf.StreamID, sid2)
		}
		if _, err := wire.ParseV2Header(mf.Header[:]); err != nil {
			t.Fatalf("media header after reconnect: %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("no media received after reconnect")
	}
}

func waitFor(t *testing.T, timeout time.Duration, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", what)
}
