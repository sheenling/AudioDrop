package agent

import (
	"crypto/rand"
	"encoding/binary"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	oggopus "github.com/sheenling/AudioDrop/relay/internal/ogg"
	"github.com/sheenling/AudioDrop/relay/internal/pb"
)

const (
	recordQueueSize = 2000
	recordChanCap   = 32
)

// Recorder writes one Ogg Opus (.opus) file per recorded stream under a
// directory (created with mode 0700 on first use; files are created 0600).
type Recorder struct {
	dir    string
	log    *slog.Logger
	mu     sync.Mutex
	active map[uint32]*recording
	serial atomic.Uint64
}

type recording struct {
	streamID uint32
	path     string
	file     *os.File
	w        *oggopus.Writer
	log      *slog.Logger

	mu      sync.Mutex
	closed  bool
	ch      chan []byte
	done    chan struct{}
	dropped atomic.Uint64
	packets uint64 // owned by the loop goroutine
}

// NewRecorder creates dir (0700) if needed.
func NewRecorder(dir string, log *slog.Logger) (*Recorder, error) {
	if dir == "" {
		return nil, fmt.Errorf("recorder: empty directory")
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, fmt.Errorf("recorder: create %s: %w", dir, err)
	}
	// Best-effort tighten in case the umask made it more permissive.
	_ = os.Chmod(dir, 0o700)
	return &Recorder{
		dir:    dir,
		log:    log,
		active: make(map[uint32]*recording),
		serial: atomic.Uint64{},
	}, nil
}

// Dir returns the recordings directory.
func (r *Recorder) Dir() string { return r.dir }

// Active returns the number of streams currently being recorded.
func (r *Recorder) Active() int {
	r.mu.Lock()
	defer r.mu.Unlock()
	return len(r.active)
}

// Start begins recording stream info.StreamId and returns the created file
// path. Starting an already active stream id is a no-op that returns its path.
func (r *Recorder) Start(info *pb.StreamInfo) (string, error) {
	if info == nil {
		return "", fmt.Errorf("recorder: nil stream info")
	}
	sid := info.GetStreamId()
	r.mu.Lock()
	defer r.mu.Unlock()
	if rec, ok := r.active[sid]; ok {
		return rec.path, nil
	}
	channels := int(info.GetChannels())
	if channels != 1 && channels != 2 {
		channels = 1
	}
	frameSamples := 480
	if info.GetFrameMs() == 20 {
		frameSamples = 960
	}
	serial := uint32(r.serial.Add(0x9E3779B9))
	var rnd [4]byte
	if _, err := rand.Read(rnd[:]); err == nil {
		serial ^= binary.LittleEndian.Uint32(rnd[:])
	}

	stamp := time.Now().UTC().Format("20060102-150405")
	base := fmt.Sprintf("%s-%s-%s-s%d", stamp, sanitizeName(info.GetIdentity(), "publisher"), sanitizeName(info.GetLabel(), "stream"), sid)
	file, path, err := createUnique(r.dir, base, ".opus")
	if err != nil {
		return "", fmt.Errorf("recorder: create file: %w", err)
	}
	w, err := oggopus.NewWriter(file, oggopus.Options{
		Channels:     channels,
		Serial:       serial,
		FrameSamples: frameSamples,
	})
	if err != nil {
		_ = file.Close()
		_ = os.Remove(path)
		return "", fmt.Errorf("recorder: init ogg writer: %w", err)
	}
	rec := &recording{
		streamID: sid,
		path:     path,
		file:     file,
		w:        w,
		log:      r.log,
		ch:       make(chan []byte, recordQueueSize),
		done:     make(chan struct{}),
	}
	r.active[sid] = rec
	go rec.loop()
	if r.log != nil {
		r.log.Info("recording started", "stream_id", sid, "identity", info.GetIdentity(), "label", info.GetLabel(), "channels", channels, "frame_ms", info.GetFrameMs(), "path", path)
	}
	return path, nil
}

// Write queues one raw Opus packet for streamID. It never blocks: if the
// recording queue is full (very slow disk) the packet is dropped and counted.
func (r *Recorder) Write(streamID uint32, packet []byte) {
	r.mu.Lock()
	rec := r.active[streamID]
	r.mu.Unlock()
	if rec == nil {
		return
	}
	rec.mu.Lock()
	if rec.closed {
		rec.mu.Unlock()
		return
	}
	select {
	case rec.ch <- packet:
	default:
		if n := rec.dropped.Add(1); n == 1 || n%100 == 0 {
			if r.log != nil {
				r.log.Warn("recording queue full; dropping packets", "stream_id", streamID, "path", rec.path, "dropped", n)
			}
		}
	}
	rec.mu.Unlock()
}

// Stop finalizes the recording for streamID (writes the EOS page and closes
// the file). Unknown ids are ignored.
func (r *Recorder) Stop(streamID uint32) {
	r.mu.Lock()
	rec := r.active[streamID]
	delete(r.active, streamID)
	r.mu.Unlock()
	if rec != nil {
		rec.stop()
	}
}

// StopAll finalizes every active recording.
func (r *Recorder) StopAll() {
	r.mu.Lock()
	recs := make([]*recording, 0, len(r.active))
	for sid, rec := range r.active {
		recs = append(recs, rec)
		delete(r.active, sid)
	}
	r.mu.Unlock()
	for _, rec := range recs {
		rec.stop()
	}
}

func (rec *recording) stop() {
	rec.mu.Lock()
	if !rec.closed {
		rec.closed = true
		close(rec.ch)
	}
	rec.mu.Unlock()
	<-rec.done
}

func (rec *recording) loop() {
	defer close(rec.done)
	for pkt := range rec.ch {
		if rec.w == nil {
			continue
		}
		if err := rec.w.WritePacket(pkt); err != nil {
			if rec.log != nil {
				rec.log.Warn("recording write failed; stopping this file", "stream_id", rec.streamID, "path", rec.path, "err", err)
			}
			rec.w = nil
			continue
		}
		rec.packets++
	}
	if rec.w != nil {
		if err := rec.w.Close(); err != nil && rec.log != nil {
			rec.log.Warn("recording finalize failed", "stream_id", rec.streamID, "path", rec.path, "err", err)
		}
	}
	if err := rec.file.Close(); err != nil && rec.log != nil {
		rec.log.Warn("recording close failed", "stream_id", rec.streamID, "path", rec.path, "err", err)
	}
	if rec.log != nil {
		rec.log.Info("recording finished", "stream_id", rec.streamID, "path", rec.path, "packets", rec.packets, "dropped", rec.dropped.Load())
	}
}

// sanitizeName keeps ASCII letters, digits, '-', '_' and '.' and replaces
// everything else with '_', bounding the result to 32 characters.
func sanitizeName(s, fallback string) string {
	var b strings.Builder
	for _, r := range s {
		switch {
		case r >= 'a' && r <= 'z', r >= 'A' && r <= 'Z', r >= '0' && r <= '9', r == '-', r == '_', r == '.':
			b.WriteRune(r)
		default:
			b.WriteByte('_')
		}
		if b.Len() >= 32 {
			break
		}
	}
	out := strings.Trim(b.String(), "_")
	if out == "" {
		return fallback
	}
	return out
}

// createUnique opens dir/base+ext exclusively, appending -1, -2, ... when the
// name already exists.
func createUnique(dir, base, ext string) (*os.File, string, error) {
	for i := 0; i < 1000; i++ {
		name := base + ext
		if i > 0 {
			name = fmt.Sprintf("%s-%d%s", base, i, ext)
		}
		path := filepath.Join(dir, name)
		f, err := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o600)
		if err == nil {
			return f, path, nil
		}
		if !os.IsExist(err) {
			return nil, "", err
		}
	}
	return nil, "", fmt.Errorf("no free file name for %s in %s", base, dir)
}
