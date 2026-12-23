package server

import (
	"bytes"
	"io"
	"log/slog"
	"testing"
	"time"

	"google.golang.org/protobuf/proto"

	"github.com/sheenling/AudioDrop/relay/internal/pb"
	"github.com/sheenling/AudioDrop/relay/internal/wire"
)

func newQueueTestConn(qsize int) *conn {
	opts := Options{
		MediaQueueSize: qsize,
		Logger:         slog.New(slog.NewTextHandler(io.Discard, nil)),
	}.normalized()
	s := &Server{opts: opts, log: opts.Logger}
	return newConn(s, nil)
}

func TestDefaultMediaQueueSizeIs40(t *testing.T) {
	c := newQueueTestConn(0) // zero means default
	if c.mediaCap != 40 || DefaultMediaQueueSize != 40 {
		t.Fatalf("default media queue size = %d (const %d), want 40", c.mediaCap, DefaultMediaQueueSize)
	}
}

func TestQueueDropsOldestAndCounts(t *testing.T) {
	c := newQueueTestConn(4)
	mk := func(i int) []byte { return []byte{byte(i)} }
	for i := 0; i < 4; i++ {
		c.enqueueMedia(mk(i))
	}
	if c.mediaCount != 4 || c.dropped.Load() != 0 {
		t.Fatalf("after 4 enqueues: count=%d dropped=%d", c.mediaCount, c.dropped.Load())
	}
	// The 5th frame drops the oldest (frame 0) and appends itself.
	c.enqueueMedia(mk(4))
	if c.dropped.Load() != 1 || c.mediaCount != 4 {
		t.Fatalf("after 5th enqueue: count=%d dropped=%d", c.mediaCount, c.dropped.Load())
	}
	// Push 6..9: drops 1,2,3,4 leaving 5,6,7,8,9? capacity 4 → keeps 6,7,8,9.
	for i := 5; i <= 9; i++ {
		c.enqueueMedia(mk(i))
	}
	if got := c.dropped.Load(); got != 6 {
		t.Fatalf("dropped = %d, want 6", got)
	}
	var got [][]byte
	for c.mediaCount > 0 {
		got = append(got, c.mediaRing[c.mediaHead])
		c.mediaRing[c.mediaHead] = nil
		c.mediaHead = (c.mediaHead + 1) % c.mediaCap
		c.mediaCount--
	}
	want := [][]byte{mk(6), mk(7), mk(8), mk(9)}
	if len(got) != len(want) {
		t.Fatalf("remaining %d frames, want %d", len(got), len(want))
	}
	for i := range want {
		if !bytes.Equal(got[i], want[i]) {
			t.Fatalf("frame %d = %v, want %v (oldest must be dropped)", i, got[i], want[i])
		}
	}
}

func TestFailPrependsErrorAndBlocksFurtherQueues(t *testing.T) {
	c := newQueueTestConn(4)
	c.enqueueMedia([]byte("m1"))
	c.sendControl([]byte("c1"))
	c.sendControl([]byte("c2"))
	if len(c.ctrl) != 2 || c.mediaCount != 1 {
		t.Fatalf("setup: ctrl=%d media=%d", len(c.ctrl), c.mediaCount)
	}
	c.fail(pb.Error_TIMEOUT, "heartbeat timeout")
	if !c.closing || !c.isClosing() {
		t.Fatal("closing flag not set by fail")
	}
	// ERROR is placed at the front of the control queue, before queued ctrl frames.
	if len(c.ctrl) != 3 {
		t.Fatalf("ctrl queue length = %d, want 3", len(c.ctrl))
	}
	if string(c.ctrl[1]) != "c1" || string(c.ctrl[2]) != "c2" {
		t.Fatalf("existing control frames reordered: %q %q", c.ctrl[1], c.ctrl[2])
	}
	fr, err := wire.ReadFrame(bytes.NewReader(c.ctrl[0]), wire.MaxFrameBytes)
	if err != nil || fr.Type != wire.TypeError {
		t.Fatalf("first control frame is not ERROR: %v %v", fr.Type, err)
	}
	var pe pb.Error
	if err := proto.Unmarshal(fr.Body, &pe); err != nil {
		t.Fatal(err)
	}
	if pe.GetCode() != pb.Error_TIMEOUT || pe.GetMessage() == "" {
		t.Fatalf("ERROR payload = %+v", &pe)
	}

	// After fail: control sends and media enqueues are ignored, and a second
	// fail does not queue another ERROR.
	c.sendControl([]byte("late-ctrl"))
	c.enqueueMedia([]byte("late-media"))
	c.fail(pb.Error_INTERNAL, "second")
	if len(c.ctrl) != 3 || c.mediaCount != 1 {
		t.Fatalf("queues changed after closing: ctrl=%d media=%d", len(c.ctrl), c.mediaCount)
	}
	// One media drop recorded only via enqueue while open.
	if c.dropped.Load() != 0 {
		t.Fatalf("dropped = %d, want 0", c.dropped.Load())
	}
}

func TestSendControlIgnoredAfterHardClose(t *testing.T) {
	c := newQueueTestConn(2)
	c.qmu.Lock()
	c.qclosed = true
	c.qmu.Unlock()
	c.sendControl([]byte("x"))
	c.enqueueMedia([]byte("y"))
	if len(c.ctrl) != 0 || c.mediaCount != 0 {
		t.Fatalf("queues accepted frames after qclosed: ctrl=%d media=%d", len(c.ctrl), c.mediaCount)
	}
	c.fail(pb.Error_INTERNAL, "ignored")
	if len(c.ctrl) != 0 || !c.isClosing() {
		t.Fatalf("fail after qclosed: ctrl=%d closing=%v", len(c.ctrl), c.isClosing())
	}
}

func TestOptionsNormalization(t *testing.T) {
	o := Options{}.normalized()
	if o.Heartbeat != DefaultHeartbeat || o.IdleTimeout != DefaultIdleTimeout || o.AuthTimeout != DefaultAuthTimeout ||
		o.HandshakeTimeout != DefaultHandshakeTimeout || o.WriteTimeout != DefaultWriteTimeout ||
		o.MediaQueueSize != DefaultMediaQueueSize || o.Logger == nil {
		t.Fatalf("unexpected defaults: %+v", o)
	}
	if o.Heartbeat != 5*time.Second || o.IdleTimeout != 20*time.Second || o.AuthTimeout != 10*time.Second ||
		o.HandshakeTimeout != 10*time.Second || o.WriteTimeout != 10*time.Second {
		t.Fatalf("default durations wrong: %+v", o)
	}
	if o.Limits != DefaultLimits() {
		t.Fatalf("limits = %+v, want defaults", o.Limits)
	}
	l := Limits{MaxClients: -1, MaxRooms: 3}.WithDefaults()
	if l.MaxClients != 64 || l.MaxRooms != 3 || l.MaxSubsPerClient != 16 {
		t.Fatalf("WithDefaults partial: %+v", l)
	}
}

func TestMaskIdentity(t *testing.T) {
	cases := map[string]string{
		"":         "***",
		"a":        "a***",
		"phone-1":  "ph***",
		"ab":       "a***",
		"éclair-1": "éc***", // multi-byte runes are masked by rune count
	}
	for in, want := range cases {
		if got := MaskIdentity(in); got != want {
			t.Errorf("MaskIdentity(%q) = %q, want %q", in, got, want)
		}
	}
}
