package server_test

import (
	"bytes"
	"context"
	"net"
	"testing"
	"time"

	"github.com/sheenling/AudioDrop/relay/internal/client"
	"github.com/sheenling/AudioDrop/relay/internal/pb"
	"github.com/sheenling/AudioDrop/relay/internal/server"
	"github.com/sheenling/AudioDrop/relay/internal/wire"
)

func TestPublishSubscribeForwarding(t *testing.T) {
	e := newEnv(t, server.Limits{}, server.Options{})
	colA := newCollector()
	a := e.dial(t, e.invite("home", "alice", true, true), colA, func(o *client.DialOptions) { o.Device = "Alice desktop" })

	w := a.Welcome()
	if w.GetSessionId() == 0 {
		t.Fatal("Welcome.session_id must be non-zero")
	}
	if w.GetHeartbeatMs() != 5000 || w.GetMaxFrameBytes() != 16384 {
		t.Fatalf("Welcome defaults: heartbeat=%d max_frame=%d", w.GetHeartbeatMs(), w.GetMaxFrameBytes())
	}
	if w.GetGrants() == nil || !w.GetGrants().GetPub() || !w.GetGrants().GetSub() {
		t.Fatalf("Welcome grants = %v", w.GetGrants())
	}
	if len(w.GetStreams()) != 0 || len(w.GetPeers()) != 0 {
		t.Fatalf("fresh room should be empty: streams=%v peers=%v", w.GetStreams(), w.GetPeers())
	}

	colB := newCollector()
	b := e.dial(t, e.invite("home", "bob", false, true), colB, func(o *client.DialOptions) { o.Device = "Bob phone" })
	wb := b.Welcome()
	if wb.GetSessionId() == w.GetSessionId() {
		t.Fatal("session ids must be unique")
	}
	if len(wb.GetStreams()) != 0 || len(wb.GetPeers()) != 1 {
		t.Fatalf("Bob Welcome: streams=%d peers=%d", len(wb.GetStreams()), len(wb.GetPeers()))
	}
	peer := wb.GetPeers()[0]
	if peer.GetIdentity() != "alice" || peer.GetDevice() != "Alice desktop" || !peer.GetGrants().GetPub() || !peer.GetGrants().GetSub() {
		t.Fatalf("Bob sees peer %+v", peer)
	}

	// Alice publishes → PUBLISH_OK{stream_id=1} and Bob receives JOINED.
	req := validPublish(func(r *pb.PublishRequest) {
		r.Label = "main"
		r.SourceKind = "mic"
		r.BitrateBps = 64000
		r.FrameMs = 20
		r.Channels = 1
	})
	res, err := a.Publish(context.Background(), req)
	if err != nil {
		t.Fatalf("Publish: %v", err)
	}
	if !res.GetOk() || res.GetStreamId() != 1 || res.GetReason() != "" {
		t.Fatalf("PUBLISH_OK = %+v", res)
	}
	ev := colB.nextEvent(t)
	if ev.GetKind() != pb.StreamEvent_JOINED || ev.GetStreamId() != 1 || ev.GetIdentity() != "alice" {
		t.Fatalf("JOINED event = %+v", ev)
	}
	si := ev.GetStream()
	if si == nil || si.GetStreamId() != 1 || si.GetIdentity() != "alice" || si.GetLabel() != "main" ||
		si.GetSourceKind() != "mic" || si.GetBitrateBps() != 64000 || si.GetFrameMs() != 20 || si.GetChannels() != 1 {
		t.Fatalf("JOINED stream info = %+v", si)
	}
	// Alice does not receive her own JOINED.
	colA.expectNoEvent(t, 100*time.Millisecond)

	// Bob subscribes; no reply frame, so use a PING/PONG barrier.
	if err := b.Subscribe([]uint32{1}, nil); err != nil {
		t.Fatalf("Subscribe: %v", err)
	}
	barrier(t, b, colB, 1001)

	// Alice sends three MEDIA frames with different payload sizes and flags;
	// Bob must receive the exact wire bytes unchanged.
	payloads := [][]byte{
		{0x01},
		bytes.Repeat([]byte{0x11}, 100),
		bytes.Repeat([]byte{0x22}, 1440),
	}
	var sent [][]byte
	for i, pl := range payloads {
		flags := uint8(0)
		if i == 1 {
			flags = 0x09 // reset + Opus is allowed
		}
		if i == 2 {
			flags = 0x0F // all bits incl. Opus allowed
		}
		hdr := makeHeader(uint32(i+1), uint32(i*480), len(pl), flags)
		payload := append([]byte(nil), pl...)
		if err := a.SendMedia(1, hdr, payload); err != nil {
			t.Fatalf("SendMedia %d: %v", i, err)
		}
		sent = append(sent, wire.BuildFrame(wire.TypeMedia, wire.BuildMediaBody(1, hdr, payload)))
	}
	for i := range sent {
		mf := waitCh(t, colB.media, "forwarded media frame")
		if !bytes.Equal(mf.Raw, sent[i]) {
			t.Fatalf("frame %d not forwarded byte-identical: got %d bytes want %d bytes", i, len(mf.Raw), len(sent[i]))
		}
		if mf.StreamID != 1 || len(mf.Payload) != len(payloads[i]) || !bytes.Equal(mf.Payload, payloads[i]) {
			t.Fatalf("frame %d decoded fields mismatch: %+v", i, mf.StreamID)
		}
	}
	// Alice must not get her own media back (she is not subscribed).
	expectNoCh(t, colA.media, 100*time.Millisecond, "media echo to publisher")

	// A late joiner sees the current stream and peers in WELCOME.
	colC := newCollector()
	c := e.dial(t, e.invite("home", "carol", false, true), colC)
	wc := c.Welcome()
	if len(wc.GetStreams()) != 1 {
		t.Fatalf("Carol Welcome streams = %v", wc.GetStreams())
	}
	sc := wc.GetStreams()[0]
	if sc.GetStreamId() != 1 || sc.GetIdentity() != "alice" || sc.GetLabel() != "main" || sc.GetSourceKind() != "mic" ||
		sc.GetChannels() != 1 || sc.GetFrameMs() != 20 || sc.GetBitrateBps() != 64000 {
		t.Fatalf("Carol Welcome stream = %+v", sc)
	}
	if len(wc.GetPeers()) != 2 {
		t.Fatalf("Carol Welcome peers = %d, want 2", len(wc.GetPeers()))
	}
	if wc.GetPeers()[0].GetIdentity() != "alice" || wc.GetPeers()[1].GetIdentity() != "bob" {
		t.Fatalf("Carol Welcome peers not sorted by identity: %v", wc.GetPeers())
	}
	if err := c.Subscribe([]uint32{1}, nil); err != nil {
		t.Fatal(err)
	}
	barrier(t, c, colC, 2002)
	pl := []byte{0x33, 0x34, 0x35}
	hdr := makeHeader(99, 47520, len(pl), 0)
	if err := a.SendMedia(1, hdr, pl); err != nil {
		t.Fatal(err)
	}
	want := makeMediaRaw(1, 99, pl, 0)
	for name, col := range map[string]*collector{"bob": colB, "carol": colC} {
		mf := waitCh(t, col.media, "media for "+name)
		if !bytes.Equal(mf.Raw, want) {
			t.Fatalf("%s frame mismatch", name)
		}
	}
	// Sanity: the forwarded frame equals an independently built wire frame.
	if !bytes.Equal(want, wireBuildMedia(1, hdr, pl)) {
		t.Fatal("helper mismatch")
	}
}

func TestUnpublishLeftGoneAndSubscriptionPurge(t *testing.T) {
	e := newEnv(t, server.Limits{}, server.Options{})
	colA := newCollector()
	colB := newCollector()
	colC := newCollector()
	a := e.dial(t, e.invite("home", "alice", true, true), colA)
	b := e.dial(t, e.invite("home", "bob", false, true), colB)
	c := e.dial(t, e.invite("home", "carol", true, false), colC)

	res, err := a.Publish(context.Background(), validPublish())
	if err != nil || !res.GetOk() || res.GetStreamId() != 1 {
		t.Fatalf("Alice publish: %+v, %v", res, err)
	}
	for _, col := range []*collector{colB, colC} {
		ev := col.nextEvent(t)
		if ev.GetKind() != pb.StreamEvent_JOINED || ev.GetStreamId() != 1 || ev.GetIdentity() != "alice" {
			t.Fatalf("JOINED = %+v", ev)
		}
	}
	if err := b.Subscribe([]uint32{1}, nil); err != nil {
		t.Fatal(err)
	}
	barrier(t, b, colB, 1)

	// Unknown UNPUBLISH ids are ignored (no event, no close).
	if err := a.Unpublish(4242); err != nil {
		t.Fatal(err)
	}
	barrier(t, a, colA, 2)
	colB.expectNoEvent(t, 80*time.Millisecond)

	// UNPUBLISH 1 → LEFT to other peers (not to Alice).
	if err := a.Unpublish(1); err != nil {
		t.Fatal(err)
	}
	for name, col := range map[string]*collector{"bob": colB, "carol": colC} {
		ev := col.nextEvent(t)
		if ev.GetKind() != pb.StreamEvent_LEFT || ev.GetStreamId() != 1 || ev.GetIdentity() != "alice" || ev.GetStream() != nil {
			t.Fatalf("%s LEFT = %+v", name, ev)
		}
	}
	colA.expectNoEvent(t, 80*time.Millisecond)

	// Alice republishes and gets the lowest free id (1) again; Bob's old
	// subscription to stream 1 was purged on LEFT, so he gets nothing until he
	// subscribes again.
	res, err = a.Publish(context.Background(), validPublish())
	if err != nil || !res.GetOk() || res.GetStreamId() != 1 {
		t.Fatalf("Alice republish: %+v, %v", res, err)
	}
	if ev := colB.nextEvent(t); ev.GetKind() != pb.StreamEvent_JOINED || ev.GetStreamId() != 1 {
		t.Fatalf("JOINED after republish = %+v", ev)
	}
	colC.nextEvent(t)
	barrier(t, a, colA, 3)
	if err := a.SendMedia(1, makeHeader(1, 480, 2, 0), []byte{9, 9}); err != nil {
		t.Fatal(err)
	}
	expectNoCh(t, colB.media, 150*time.Millisecond, "media after subscription purge")

	// Re-subscribing works.
	if err := b.Subscribe([]uint32{1}, nil); err != nil {
		t.Fatal(err)
	}
	barrier(t, b, colB, 4)
	if err := a.SendMedia(1, makeHeader(2, 960, 2, 0), []byte{7, 7}); err != nil {
		t.Fatal(err)
	}
	mf := waitCh(t, colB.media, "media after resubscribe")
	if mf.StreamID != 1 || !bytes.Equal(mf.Payload, []byte{7, 7}) {
		t.Fatalf("media = %+v", mf)
	}

	// Alice disconnects: Bob/Carol receive GONE for her stream; room counts drop.
	if err := a.Close(); err != nil {
		t.Fatal(err)
	}
	for name, col := range map[string]*collector{"bob": colB, "carol": colC} {
		ev := col.nextEvent(t)
		if ev.GetKind() != pb.StreamEvent_GONE || ev.GetStreamId() != 1 || ev.GetIdentity() != "alice" {
			t.Fatalf("%s GONE = %+v", name, ev)
		}
	}
	waitUntil(t, 2*time.Second, "room counts after Alice left", func() bool {
		clients, streams, pubs, ok := e.srv.RoomCounts("home")
		return ok && clients == 2 && streams == 0 && pubs == 0
	})

	// Carol publishes → also id 1. Bob was purged on GONE and must not receive
	// Carol's media without subscribing.
	res, err = c.Publish(context.Background(), validPublish())
	if err != nil || !res.GetOk() || res.GetStreamId() != 1 {
		t.Fatalf("Carol publish: %+v, %v", res, err)
	}
	if ev := colB.nextEvent(t); ev.GetKind() != pb.StreamEvent_JOINED || ev.GetIdentity() != "carol" {
		t.Fatalf("Bob JOINED for carol = %+v", ev)
	}
	barrier(t, c, colC, 5)
	if err := c.SendMedia(1, makeHeader(1, 480, 2, 0), []byte{5, 5}); err != nil {
		t.Fatal(err)
	}
	expectNoCh(t, colB.media, 150*time.Millisecond, "unsubscribed publisher media")

	// Carol unsubscribes unknown id → ignored.
	if err := c.Unpublish(77); err != nil {
		t.Fatal(err)
	}
	barrier(t, c, colC, 6)

	// Closing everyone empties the room.
	_ = b.Close()
	_ = c.Close()
	waitUntil(t, 2*time.Second, "room removed", func() bool {
		_, _, _, ok := e.srv.RoomCounts("home")
		return !ok
	})
	if st := e.srv.Stats(); st.Rooms != 0 || st.Connections != 0 {
		t.Fatalf("stats after all closed: %+v", st)
	}
}

func TestReplaceSemantics(t *testing.T) {
	e := newEnv(t, server.Limits{}, server.Options{})
	invA := e.invite("home", "a", true, true)

	colA1 := newCollector()
	a1 := e.dial(t, invA, colA1, func(o *client.DialOptions) { o.Device = "first" })
	s1 := a1.Welcome().GetSessionId()
	res, err := a1.Publish(context.Background(), validPublish())
	if err != nil || !res.GetOk() || res.GetStreamId() != 1 {
		t.Fatalf("A1 publish: %+v, %v", res, err)
	}

	colB := newCollector()
	b := e.dial(t, e.invite("home", "b", false, true), colB)
	// B joins after A1 published, so the stream is in B's WELCOME snapshot
	// rather than delivered as a JOINED event.
	if st := b.Welcome().GetStreams(); len(st) != 1 || st[0].GetStreamId() != 1 || st[0].GetIdentity() != "a" {
		t.Fatalf("B Welcome streams = %v", st)
	}
	colB.expectNoEvent(t, 60*time.Millisecond)
	if err := b.Subscribe([]uint32{1}, nil); err != nil {
		t.Fatal(err)
	}
	barrier(t, b, colB, 1)

	// Second connection with the same (room, identity) takes over.
	colA2 := newCollector()
	a2 := e.dial(t, invA, colA2, func(o *client.DialOptions) { o.Device = "second" })
	w2 := a2.Welcome()
	if w2.GetSessionId() == s1 || w2.GetSessionId() == 0 {
		t.Fatalf("replacement session id = %d, old = %d", w2.GetSessionId(), s1)
	}
	if len(w2.GetStreams()) != 0 {
		t.Fatalf("replacement Welcome should not list the old connection's streams: %v", w2.GetStreams())
	}
	if len(w2.GetPeers()) != 1 || w2.GetPeers()[0].GetIdentity() != "b" {
		t.Fatalf("replacement Welcome peers = %v", w2.GetPeers())
	}

	// Old connection got ERROR{REPLACED} and was closed.
	oldErr := expectServerError(t, a1, pb.Error_REPLACED)
	if oldErr.Message == "" {
		t.Log("REPLACED error carries no message")
	}
	// The replaced connection must not receive GONE/other events for its own streams.
	select {
	case ev := <-colA1.events:
		t.Fatalf("old connection unexpectedly received event %+v", ev)
	default:
	}

	// Bob sees GONE for the old stream and nothing else.
	if ev := colB.nextEvent(t); ev.GetKind() != pb.StreamEvent_GONE || ev.GetStreamId() != 1 || ev.GetIdentity() != "a" {
		t.Fatalf("B GONE = %+v", ev)
	}
	colB.expectNoEvent(t, 80*time.Millisecond)

	// A2 publishes: gets id 1 again (lowest free) and Bob sees JOINED.
	res, err = a2.Publish(context.Background(), validPublish(func(r *pb.PublishRequest) { r.Label = "second" }))
	if err != nil || !res.GetOk() || res.GetStreamId() != 1 {
		t.Fatalf("A2 publish: %+v, %v", res, err)
	}
	ev := colB.nextEvent(t)
	if ev.GetKind() != pb.StreamEvent_JOINED || ev.GetStreamId() != 1 || ev.GetIdentity() != "a" || ev.GetStream().GetLabel() != "second" {
		t.Fatalf("B JOINED after replace = %+v", ev)
	}
	// Bob was purged on GONE; resubscribe and verify media flows from A2.
	if err := b.Subscribe([]uint32{1}, nil); err != nil {
		t.Fatal(err)
	}
	barrier(t, b, colB, 2)
	if err := a2.SendMedia(1, makeHeader(1, 480, 3, 0), []byte{1, 2, 3}); err != nil {
		t.Fatal(err)
	}
	mf := waitCh(t, colB.media, "media from replacement")
	if mf.StreamID != 1 || !bytes.Equal(mf.Payload, []byte{1, 2, 3}) {
		t.Fatalf("media = %+v", mf)
	}
	if clients, streams, pubs, ok := e.srv.RoomCounts("home"); !ok || clients != 2 || streams != 1 || pubs != 1 {
		t.Fatalf("room counts after replace: ok=%v clients=%d streams=%d pubs=%d", ok, clients, streams, pubs)
	}
}

func TestLimits(t *testing.T) {
	t.Run("max_clients_including_preauth", func(t *testing.T) {
		e := newEnv(t, server.Limits{MaxClients: 2}, server.Options{})
		c1 := e.dial(t, e.invite("home", "c1", false, true), nil)

		// A raw TCP connection that has not even started TLS occupies a slot.
		raw, err := net.DialTimeout("tcp", e.addr(), 2*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		defer raw.Close()
		waitUntil(t, 2*time.Second, "pre-auth connection counted", func() bool {
			return e.srv.Stats().Connections == 2
		})
		_, err = e.tryDial(t, e.invite("home", "c2", false, true), nil)
		expectDialServerError(t, err, pb.Error_LIMIT_EXCEEDED)

		// Freeing the pre-auth slot lets the next client in.
		_ = raw.Close()
		waitUntil(t, 2*time.Second, "pre-auth connection released", func() bool {
			return e.srv.Stats().Connections == 1
		})
		c2 := e.dial(t, e.invite("home", "c2", false, true), nil)
		// Now at the limit again.
		_, err = e.tryDial(t, e.invite("home", "c3", false, true), nil)
		expectDialServerError(t, err, pb.Error_LIMIT_EXCEEDED)
		_ = c1.Close()
		_ = c2.Close()
	})

	t.Run("max_rooms", func(t *testing.T) {
		e := newEnv(t, server.Limits{MaxRooms: 1}, server.Options{})
		a := e.dial(t, e.invite("room1", "a", false, true), nil)
		// Same room still accepts clients...
		b := e.dial(t, e.invite("room1", "b", false, true), nil)
		// ...a second room is rejected.
		_, err := e.tryDial(t, e.invite("room2", "x", false, true), nil)
		expectDialServerError(t, err, pb.Error_LIMIT_EXCEEDED)
		if _, _, _, ok := e.srv.RoomCounts("room2"); ok {
			t.Fatal("rejected room must not exist")
		}
		_ = a.Close()
		_ = b.Close()
		// Once room1 becomes empty the slot is free again.
		waitUntil(t, 2*time.Second, "room1 empty", func() bool {
			_, _, _, ok := e.srv.RoomCounts("room1")
			return !ok
		})
		_ = e.dial(t, e.invite("room2", "x", false, true), nil)
	})

	t.Run("max_clients_per_room", func(t *testing.T) {
		e := newEnv(t, server.Limits{MaxClientsPerRoom: 2}, server.Options{})
		_ = e.dial(t, e.invite("home", "a", false, true), nil)
		_ = e.dial(t, e.invite("home", "b", false, true), nil)
		_, err := e.tryDial(t, e.invite("home", "c", false, true), nil)
		expectDialServerError(t, err, pb.Error_LIMIT_EXCEEDED)
		// Another room is independent.
		_ = e.dial(t, e.invite("other", "c", false, true), nil)
		// Replacing an existing identity still works when the room is full.
		_ = e.dial(t, e.invite("home", "a", false, true), nil)
		if clients, _, _, _ := e.srv.RoomCounts("home"); clients != 2 {
			t.Fatalf("room clients after replace = %d, want 2", clients)
		}
	})

	t.Run("max_streams_per_client", func(t *testing.T) {
		e := newEnv(t, server.Limits{MaxStreamsPerClient: 2, MaxStreamsPerRoom: 8, MaxPublishersPerRoom: 4, MaxClientsPerRoom: 4}, server.Options{})
		col := newCollector()
		a := e.dial(t, e.invite("home", "a", true, false), col)
		for i := 0; i < 2; i++ {
			res, err := a.Publish(context.Background(), validPublish())
			if err != nil || !res.GetOk() {
				t.Fatalf("publish %d: %+v, %v", i, res, err)
			}
		}
		_, err := a.Publish(context.Background(), validPublish())
		se, ok := client.AsServerError(err)
		if !ok || se.Code != pb.Error_LIMIT_EXCEEDED {
			t.Fatalf("3rd publish err = %v, want LIMIT_EXCEEDED", err)
		}
		expectServerError(t, a, pb.Error_LIMIT_EXCEEDED)
		waitUntil(t, 2*time.Second, "streams cleaned after limit close", func() bool {
			_, streams, _, _ := e.srv.RoomCounts("home")
			return streams == 0
		})
	})

	t.Run("max_publishers_per_room", func(t *testing.T) {
		e := newEnv(t, server.Limits{MaxPublishersPerRoom: 1, MaxStreamsPerClient: 3, MaxStreamsPerRoom: 8, MaxClientsPerRoom: 4}, server.Options{})
		a := e.dial(t, e.invite("home", "a", true, false), nil)
		// One connection may publish several streams; it counts as one publisher.
		for i := uint32(1); i <= 3; i++ {
			res, err := a.Publish(context.Background(), validPublish())
			if err != nil || !res.GetOk() || res.GetStreamId() != i {
				t.Fatalf("A publish %d: %+v, %v", i, res, err)
			}
		}
		// A second publisher connection is rejected.
		colB := newCollector()
		b := e.dial(t, e.invite("home", "b", true, true), colB)
		_, err := b.Publish(context.Background(), validPublish())
		se, ok := client.AsServerError(err)
		if !ok || se.Code != pb.Error_LIMIT_EXCEEDED {
			t.Fatalf("B publish err = %v, want LIMIT_EXCEEDED", err)
		}
		expectServerError(t, b, pb.Error_LIMIT_EXCEEDED)
		// A subscriber-only connection is not a publisher and still fits.
		_ = e.dial(t, e.invite("home", "s", false, true), nil)
		waitUntil(t, 2*time.Second, "rejected publisher cleaned up", func() bool {
			clients, streams, pubs, _ := e.srv.RoomCounts("home")
			return clients == 2 && streams == 3 && pubs == 1
		})
	})

	t.Run("max_streams_per_room", func(t *testing.T) {
		e := newEnv(t, server.Limits{MaxStreamsPerRoom: 2, MaxStreamsPerClient: 2, MaxPublishersPerRoom: 4, MaxClientsPerRoom: 4}, server.Options{})
		a := e.dial(t, e.invite("home", "a", true, false), nil)
		for i := 0; i < 2; i++ {
			if res, err := a.Publish(context.Background(), validPublish()); err != nil || !res.GetOk() {
				t.Fatalf("A publish %d: %+v, %v", i, res, err)
			}
		}
		b := e.dial(t, e.invite("home", "b", true, true), nil)
		_, err := b.Publish(context.Background(), validPublish())
		se, ok := client.AsServerError(err)
		if !ok || se.Code != pb.Error_LIMIT_EXCEEDED {
			t.Fatalf("B publish err = %v, want LIMIT_EXCEEDED", err)
		}
		expectServerError(t, b, pb.Error_LIMIT_EXCEEDED)
		// Subscribing to existing streams still works for a fresh client.
		s := e.dial(t, e.invite("home", "s", false, true), nil)
		if err := s.Subscribe([]uint32{1, 2}, nil); err != nil {
			t.Fatal(err)
		}
	})

	t.Run("max_subs_per_client", func(t *testing.T) {
		e := newEnv(t, server.Limits{MaxSubsPerClient: 2, MaxStreamsPerRoom: 8, MaxStreamsPerClient: 4, MaxPublishersPerRoom: 4, MaxClientsPerRoom: 4}, server.Options{})
		a := e.dial(t, e.invite("home", "a", true, false), nil)
		for i := 0; i < 3; i++ {
			if res, err := a.Publish(context.Background(), validPublish()); err != nil || !res.GetOk() {
				t.Fatalf("A publish %d: %+v, %v", i, res, err)
			}
		}

		colB := newCollector()
		b := e.dial(t, e.invite("home", "b", false, true), colB)
		// Unknown ids are ignored and do not count; duplicates count once.
		if err := b.Subscribe([]uint32{1, 999, 2, 2}, nil); err != nil {
			t.Fatal(err)
		}
		barrier(t, b, colB, 1) // still alive at exactly 2 subscriptions
		// remove 1 + add 3 in one message: removals apply first, so this stays
		// within the limit.
		if err := b.Subscribe([]uint32{3}, []uint32{1}); err != nil {
			t.Fatal(err)
		}
		barrier(t, b, colB, 2)
		// Adding a third (id 1 again) exceeds the limit: ERROR + close.
		if err := b.Subscribe([]uint32{1}, nil); err != nil {
			t.Fatal(err)
		}
		expectServerError(t, b, pb.Error_LIMIT_EXCEEDED)
		waitUntil(t, 2*time.Second, "room clients back to 1", func() bool {
			clients, _, _, _ := e.srv.RoomCounts("home")
			return clients == 1
		})
	})
}

func wireBuildMedia(streamID uint16, hdr [14]byte, payload []byte) []byte {
	body := make([]byte, 2+14+len(payload))
	body[0] = byte(streamID)
	body[1] = byte(streamID >> 8)
	copy(body[2:16], hdr[:])
	copy(body[16:], payload)
	frame := make([]byte, 4+1+len(body))
	n := uint32(1 + len(body))
	frame[0], frame[1], frame[2], frame[3] = byte(n), byte(n>>8), byte(n>>16), byte(n>>24)
	frame[4] = 0x10
	copy(frame[5:], body)
	return frame
}
