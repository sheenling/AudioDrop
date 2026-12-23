package server

import (
	"io"
	"log/slog"
	"testing"

	"github.com/sheenling/AudioDrop/relay/internal/pb"
)

func newConnUnitServer() *Server {
	opts := Options{Logger: slog.New(slog.NewTextHandler(io.Discard, nil))}.normalized()
	return &Server{
		opts:           opts,
		log:            opts.Logger,
		conns:          make(map[*conn]struct{}),
		rooms:          make(map[string]*room),
		peers:          make(map[peerKey]*conn),
		closedDropped:  make(map[uint64]uint64),
		rejectSem:      make(chan struct{}, maxConcurrentRejects),
	}
}

// A connection detached by register() (same identity replaced) may still be inside handleFrame:
// its readLoop passed the isClosing() check just before register() ran. Such a connection must
// not be able to create streams or subscriptions in the room any more (cleanup skips
// detachLocked for detached conns, so the state would leak permanently).
func TestDetachedConnCannotPublishOrSubscribe(t *testing.T) {
	s := newConnUnitServer()
	r := &room{name: "home", conns: map[*conn]struct{}{}, streams: map[uint32]*stream{}}

	newAuthed := func(identity string) *conn {
		c := newConn(s, nil)
		c.authed = true
		c.identity = identity
		c.room = r
		c.grants = &pb.Grants{Pub: true, Sub: true}
		c.streams = make(map[uint32]*stream)
		c.subs = make(map[uint32]struct{})
		r.conns[c] = struct{}{}
		s.conns[c] = struct{}{}
		return c
	}
	owner := newAuthed("alice")
	s.peers[peerKey{room: "home", identity: "alice"}] = owner
	other := newAuthed("bob")
	st := &stream{id: 1, info: &pb.StreamInfo{StreamId: 1, Identity: "bob"}, owner: other, subs: map[*conn]struct{}{}}
	other.streams[1] = st
	r.streams[1] = st
	owner.subs[1] = struct{}{} // subscription held before the replacement
	st.subs[owner] = struct{}{}

	// What Server.register does to the old connection of the same (room, identity).
	s.mu.Lock()
	s.detachLocked(owner, pb.StreamEvent_GONE)
	owner.fail(pb.Error_REPLACED, "replaced by a newer connection")
	s.mu.Unlock()
	if _, ok := st.subs[owner]; ok {
		t.Fatal("detachLocked did not drop the old connection's subscriptions")
	}

	// In-flight PUBLISH_REQ that acquires s.mu after the detach.
	owner.handlePublish(&pb.PublishRequest{
		Codec: pb.Codec_CODEC_OPUS, SampleRate: 48000, Channels: 2, FrameMs: 10,
		BitrateBps: 96000, Label: "late", SourceKind: "mic",
	})
	if len(r.streams) != 1 || r.streams[1] != st {
		t.Fatalf("detached connection created a stream: %v", r.streams)
	}
	if len(owner.streams) != 0 {
		t.Fatalf("detached connection owns streams: %v", owner.streams)
	}
	if r.publishers != 0 {
		t.Fatalf("room publishers = %d, want 0", r.publishers)
	}

	// In-flight SUBSCRIBE that acquires s.mu after the detach.
	owner.handleSubscribe(&pb.Subscribe{Add: []uint32{1}})
	if _, ok := st.subs[owner]; ok {
		t.Fatal("detached connection subscribed to a stream")
	}
	if len(owner.subs) != 0 {
		t.Fatalf("detached connection has subscriptions: %v", owner.subs)
	}
}

// A client that floods control frames without reading the replies must not grow the server's
// control queue without bound: the queue is capped and the connection is closed instead.
func TestControlQueueOverflowClosesConnection(t *testing.T) {
	c := newQueueTestConn(4)
	frame := []byte{0, 0, 0, 1, 0}
	for i := 0; i < maxControlQueueFrames; i++ {
		c.sendControl(frame)
	}
	if c.isClosing() {
		t.Fatalf("connection closing after %d queued control frames", maxControlQueueFrames)
	}
	c.qmu.Lock()
	queued := len(c.ctrl)
	c.qmu.Unlock()
	if queued != maxControlQueueFrames {
		t.Fatalf("queued control frames = %d, want %d", queued, maxControlQueueFrames)
	}
	c.sendControl(frame)
	if !c.isClosing() {
		t.Fatal("control queue overflow did not mark the connection closing")
	}
	c.qmu.Lock()
	queued = len(c.ctrl)
	c.qmu.Unlock()
	if queued != 1 {
		t.Fatalf("control queue after overflow = %d frames, want 1 (the ERROR)", queued)
	}
}
