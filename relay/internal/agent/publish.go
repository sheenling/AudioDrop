package agent

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/sheenling/AudioDrop/relay/internal/client"
	"github.com/sheenling/AudioDrop/relay/internal/pb"
	"github.com/sheenling/AudioDrop/relay/internal/wire"
)

const (
	publishTimeout = 10 * time.Second
	dialTimeout    = 10 * time.Second
)

// session is the state of one authenticated relay connection.
type session struct {
	agent  *Agent
	ctx    context.Context
	cancel context.CancelFunc
	conn   *client.Conn
	wg     sync.WaitGroup

	mu        sync.Mutex
	streams   map[uint32]*pb.StreamInfo // streams known in the room (from Welcome/JOINED)
	own       map[uint32]bool           // streams published by this session
	recActive map[uint32]bool           // streams currently being recorded/subscribed
}

// runOnce dials, authenticates, starts sources and serves until the connection
// ends or ctx is canceled. It returns how long the session was connected after a
// successful Dial (0 when the dial/authenticate step failed), so Run can reset
// the reconnect backoff only for sessions that actually stayed up.
func (a *Agent) runOnce(ctx context.Context) (time.Duration, error) {
	sessCtx, cancel := context.WithCancel(ctx)
	s := &session{
		agent:     a,
		ctx:       sessCtx,
		cancel:    cancel,
		streams:   make(map[uint32]*pb.StreamInfo),
		own:       make(map[uint32]bool),
		recActive: make(map[uint32]bool),
	}
	opts := client.DialOptions{
		Host:        a.dialHost,
		Port:        a.dialPort,
		CA:          a.ca,
		Token:       a.invite.Token,
		Device:      "audiodrop-agent",
		Timeout:     dialTimeout,
		ReadBuffer:  16384,
		WriteBuffer: 16384,
		Handlers: client.Handlers{
			OnEvent: s.onEvent,
			OnMedia: s.onMedia,
		},
	}
	conn, err := client.Dial(ctx, opts)
	if err != nil {
		return 0, err
	}
	connectedAt := time.Now()
	s.conn = conn
	defer func() {
		cancel()
		if a.recorder != nil {
			a.recorder.StopAll()
		}
		_ = conn.Close()
		s.wg.Wait()
	}()

	w := conn.Welcome()
	a.log.Info("connected to relay",
		"server", net.JoinHostPort(a.dialHost, strconv.Itoa(a.dialPort)),
		"room", a.room, "identity", a.identity, "session_id", w.GetSessionId(),
		"grants", grantsText(w.GetGrants()), "room_streams", len(w.GetStreams()),
		"publish_sources", len(a.cfg.Publish), "recording", a.cfg.Record.Enabled)

	// Streams already published when we joined.
	for _, info := range w.GetStreams() {
		s.considerStream(info, false)
	}

	// Start configured publish sources.
	for i := range a.cfg.Publish {
		pc := &a.cfg.Publish[i]
		if err := s.startPublisher(pc); err != nil {
			return time.Since(connectedAt), err
		}
	}

	select {
	case <-ctx.Done():
		a.log.Info("shutting down agent session")
		return time.Since(connectedAt), nil
	case <-conn.Done():
		err := conn.Err()
		if se, ok := client.AsServerError(err); ok {
			a.log.Warn("relay closed the connection", "code", se.Code.String(), "message", se.Message)
		}
		return time.Since(connectedAt), err
	}
}

func grantsText(g *pb.Grants) string {
	if g == nil {
		return "none"
	}
	switch {
	case g.GetPub() && g.GetSub():
		return "pub,sub"
	case g.GetPub():
		return "pub"
	case g.GetSub():
		return "sub"
	default:
		return "none"
	}
}

// onEvent handles STREAM_EVENT frames on the client reader goroutine.
func (s *session) onEvent(ev *pb.StreamEvent) {
	sid := ev.GetStreamId()
	switch ev.GetKind() {
	case pb.StreamEvent_JOINED:
		info := ev.GetStream()
		if info == nil {
			// Older or minimal peers: synthesize what we know from the event.
			info = &pb.StreamInfo{StreamId: sid, Identity: ev.GetIdentity()}
		}
		s.agent.log.Info("stream joined", "stream_id", sid, "identity", ev.GetIdentity(),
			"label", info.GetLabel(), "source_kind", info.GetSourceKind(),
			"channels", info.GetChannels(), "frame_ms", info.GetFrameMs())
		s.considerStream(info, false)
	case pb.StreamEvent_LEFT, pb.StreamEvent_GONE:
		s.agent.log.Info("stream left", "stream_id", sid, "identity", ev.GetIdentity(), "reason", ev.GetKind().String())
		s.stopRecording(sid)
		s.mu.Lock()
		delete(s.streams, sid)
		s.mu.Unlock()
	}
}

// considerStream decides whether to record/subscribe to info.
func (s *session) considerStream(info *pb.StreamInfo, own bool) {
	if info == nil {
		return
	}
	sid := info.GetStreamId()
	s.mu.Lock()
	s.streams[sid] = info
	s.mu.Unlock()
	if s.agent.recorder == nil {
		return
	}
	if !matchRecordSelection(s.agent.cfg.Record.Streams, info, own) {
		return
	}
	s.mu.Lock()
	if s.recActive[sid] {
		s.mu.Unlock()
		return
	}
	s.recActive[sid] = true
	s.mu.Unlock()
	path, err := s.agent.recorder.Start(info)
	if err != nil {
		s.agent.log.Error("cannot start recording", "stream_id", sid, "err", err)
		s.mu.Lock()
		delete(s.recActive, sid)
		s.mu.Unlock()
		return
	}
	s.agent.log.Info("subscribing for recording", "stream_id", sid, "path", path)
	if err := s.conn.Subscribe([]uint32{sid}, nil); err != nil {
		s.agent.log.Warn("subscribe failed", "stream_id", sid, "err", err)
	}
}

// stopRecording finalizes the recording for sid, if any.
func (s *session) stopRecording(sid uint32) {
	s.mu.Lock()
	active := s.recActive[sid]
	delete(s.recActive, sid)
	s.mu.Unlock()
	if active && s.agent.recorder != nil {
		s.agent.recorder.Stop(sid)
	}
}

// onMedia forwards received Opus packets to the matching recording.
func (s *session) onMedia(mf client.MediaFrame) {
	if s.agent.recorder == nil {
		return
	}
	sid := uint32(mf.StreamID)
	s.mu.Lock()
	active := s.recActive[sid]
	s.mu.Unlock()
	if active {
		s.agent.recorder.Write(sid, mf.Payload)
	}
}

// startPublisher opens the configured source, publishes it and starts the
// frame loop. Source errors are logged and skipped; only a broken connection
// (or encoder creation failure) is returned as fatal.
func (s *session) startPublisher(pc *PublishConfig) error {
	frameMs := pc.FrameMs
	bitrate := pc.BitrateBps
	gain := pc.EffectiveGain()

	src, channels, err := buildSource(s.ctx, pc, s.agent.log)
	if err != nil {
		s.agent.log.Error("cannot start publish source; skipping", "label", pc.Label, "source", pc.Source, "err", err)
		return nil
	}
	req := &pb.PublishRequest{
		Codec:      pb.Codec_CODEC_OPUS,
		SampleRate: 48000,
		Channels:   uint32(channels),
		FrameMs:    uint32(frameMs),
		BitrateBps: uint32(bitrate),
		Label:      pc.Label,
		SourceKind: pc.Source,
	}
	pctx, cancel := context.WithTimeout(s.ctx, publishTimeout)
	res, err := s.conn.Publish(pctx, req)
	cancel()
	if err != nil {
		_ = src.Close()
		return fmt.Errorf("publish %q: %w", pc.Label, err)
	}
	if !res.GetOk() {
		_ = src.Close()
		s.agent.log.Error("publish rejected by server", "label", pc.Label, "reason", res.GetReason())
		return nil
	}
	sid := res.GetStreamId()
	enc, err := s.agent.newEncoder(48000, channels)
	if err != nil {
		_ = src.Close()
		_ = s.conn.Unpublish(sid)
		return fmt.Errorf("create Opus encoder for %q: %w", pc.Label, err)
	}
	if err := enc.SetBitrate(bitrate); err != nil {
		_ = enc.Close()
		_ = src.Close()
		_ = s.conn.Unpublish(sid)
		return fmt.Errorf("set Opus bitrate for %q: %w", pc.Label, err)
	}
	info := &pb.StreamInfo{
		StreamId:   sid,
		Identity:   s.agent.identity,
		Label:      pc.Label,
		SourceKind: pc.Source,
		Channels:   uint32(channels),
		FrameMs:    uint32(frameMs),
		BitrateBps: uint32(bitrate),
	}
	s.mu.Lock()
	s.own[sid] = true
	s.mu.Unlock()
	s.agent.log.Info("publishing stream", "label", pc.Label, "stream_id", sid, "source", pc.Source,
		"channels", channels, "frame_ms", frameMs, "bitrate_bps", bitrate, "gain", gain)
	// Explicitly selected own streams (by label/identity/source_kind) may be
	// recorded too; "*" never records our own streams.
	s.considerStream(info, true)
	s.wg.Add(1)
	go s.publishLoop(sid, pc.Label, src, enc, frameMs, gain)
	return nil
}

// publishLoop encodes and sends one Opus packet per frame interval until the
// source ends, the connection dies or the session is canceled. On a normal or
// failed source end it sends UNPUBLISH.
func (s *session) publishLoop(sid uint32, label string, src Source, enc Encoder, frameMs int, gain float64) {
	defer s.wg.Done()
	defer enc.Close()
	defer src.Close()
	defer func() {
		s.mu.Lock()
		delete(s.own, sid)
		delete(s.streams, sid)
		s.mu.Unlock()
		s.stopRecording(sid)
	}()

	log := s.agent.log
	frameSamples := 480 * frameMs / 10
	interval := time.Duration(frameMs) * time.Millisecond
	timer := time.NewTimer(time.Hour)
	timer.Stop()
	defer timer.Stop()

	var seq, ts uint32
	next := time.Now()
	for {
		if d := time.Until(next); d > 0 {
			timer.Reset(d)
			select {
			case <-s.ctx.Done():
				return
			case <-s.conn.Done():
				return
			case <-timer.C:
			}
		} else {
			select {
			case <-s.ctx.Done():
				return
			case <-s.conn.Done():
				return
			default:
			}
		}

		pcm, err := src.ReadFrame()
		if err != nil {
			if errors.Is(err, io.EOF) {
				log.Info("publish source finished; unpublishing", "label", label, "stream_id", sid)
			} else {
				log.Warn("publish source failed; unpublishing", "label", label, "stream_id", sid, "err", err)
			}
			// Drop our local owner/recording state before UNPUBLISH: the server frees the id on
			// UNPUBLISH and hands out the lowest free id again, so a JOINED for a new stream
			// reusing this id could otherwise be stopped/deleted by the deferred cleanup below
			// (which runs after the UNPUBLISH write).
			s.mu.Lock()
			delete(s.own, sid)
			delete(s.streams, sid)
			s.mu.Unlock()
			s.stopRecording(sid)
			if uerr := s.conn.Unpublish(sid); uerr != nil {
				log.Debug("unpublish failed", "label", label, "stream_id", sid, "err", uerr)
			}
			return
		}
		applyGain(pcm, gain)
		pkt, err := enc.Encode(pcm, frameSamples)
		if err != nil {
			log.Warn("opus encode failed", "label", label, "err", err)
			next = time.Now().Add(interval)
			continue
		}
		if len(pkt) == 0 || len(pkt) > wire.MaxOpusPayload {
			log.Warn("opus encoder returned an unusable packet size", "label", label, "size", len(pkt))
			next = next.Add(interval)
			continue
		}
		flags := uint8(wire.V2FlagOpus)
		if seq == 0 {
			flags |= wire.V2FlagReset
		}
		hdr := wire.V2Header{
			Magic:      wire.V2Magic,
			Version:    wire.V2Version,
			Flags:      flags,
			Seq:        seq,
			Timestamp:  ts,
			PayloadLen: uint16(len(pkt)),
		}
		if err := s.conn.SendMedia(uint16(sid), hdr.Marshal(), pkt); err != nil {
			// The connection is gone; runOnce will observe conn.Done().
			return
		}
		seq++
		ts += uint32(frameSamples)
		next = next.Add(interval)
		if lag := time.Since(next); lag > 4*interval {
			// Fell behind (scheduling stall or slow source): resynchronize
			// instead of bursting catch-up frames.
			next = time.Now().Add(interval)
		}
	}
}

// buildSource creates the PCM source for pc and resolves its channel count.
func buildSource(ctx context.Context, pc *PublishConfig, log interface {
	Info(string, ...any)
}) (Source, int, error) {
	switch pc.Source {
	case "tone":
		freq := pc.FreqHz
		if freq == 0 {
			freq = DefaultToneFreqHz
		}
		ch := pc.Channels
		if ch == 0 {
			ch = 1
		}
		return NewToneSource(freq, ch, pc.FrameMs), ch, nil
	case "wav48":
		src, err := NewWavSource(pc.Path, pc.Loop, pc.FrameMs)
		if err != nil {
			return nil, 0, err
		}
		if pc.Channels != 0 && pc.Channels != src.Channels() {
			_ = src.Close()
			return nil, 0, fmt.Errorf("channels=%d does not match WAV file (%d channels)", pc.Channels, src.Channels())
		}
		return src, src.Channels(), nil
	case "exec":
		ch := pc.Channels
		if ch == 0 {
			ch = 1
		}
		var stderr io.Writer
		if log != nil {
			stderr = &logLineWriter{log: log, label: pc.Label}
		}
		src, err := NewExecSource(ctx, pc.Cmd, ch, pc.FrameMs, stderr)
		if err != nil {
			return nil, 0, err
		}
		return src, ch, nil
	default:
		return nil, 0, fmt.Errorf("unknown source %q", pc.Source)
	}
}

// logLineWriter forwards child process stderr chunks to the agent logger as
// trimmed single lines so log output cannot be flooded with raw control bytes.
type logLineWriter struct {
	log interface {
		Info(string, ...any)
	}
	label string
}

func (w *logLineWriter) Write(p []byte) (int, error) {
	msg := strings.TrimSpace(strings.ToValidUTF8(string(p), "?"))
	if msg != "" {
		if len(msg) > 512 {
			msg = msg[:512]
		}
		w.log.Info("exec stderr", "label", w.label, "text", msg)
	}
	return len(p), nil
}
