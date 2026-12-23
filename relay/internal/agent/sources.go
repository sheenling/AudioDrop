package agent

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"math"
	"os"
	"os/exec"
	"sync"
	"time"
)

// Source produces consecutive PCM frames as interleaved signed 16-bit samples
// at 48 kHz. Every call to ReadFrame returns exactly frameSamples*channels
// samples, or an error; io.EOF marks a clean end of the source.
type Source interface {
	ReadFrame() ([]int16, error)
	Close() error
}

// ---------------------------------------------------------------------------
// tone source

// ToneSource generates a continuous sine wave (amplitude 0.25, about -12
// dBFS; the same sample on every channel).
type ToneSource struct {
	freq         float64
	channels     int
	frameSamples int
	phase        float64
	amp          float64
}

// NewToneSource creates a sine generator. channels must be 1 or 2 and frameMs
// 10 or 20.
func NewToneSource(freqHz float64, channels, frameMs int) *ToneSource {
	return &ToneSource{
		freq:         freqHz,
		channels:     channels,
		frameSamples: 480 * frameMs / 10,
		amp:          0.25,
	}
}

// ReadFrame synthesizes the next frame.
func (t *ToneSource) ReadFrame() ([]int16, error) {
	out := make([]int16, t.frameSamples*t.channels)
	const twoPi = 2 * math.Pi
	step := twoPi * t.freq / 48000.0
	for i := 0; i < t.frameSamples; i++ {
		s := int16(math.Round(math.Sin(t.phase) * t.amp * 32767.0))
		for c := 0; c < t.channels; c++ {
			out[i*t.channels+c] = s
		}
		t.phase += step
		if t.phase >= twoPi {
			t.phase -= twoPi * math.Floor(t.phase/twoPi)
		}
	}
	return out, nil
}

// Close implements Source.
func (t *ToneSource) Close() error { return nil }

// ---------------------------------------------------------------------------
// wav48 source

// WavInfo describes the audio data of a 48 kHz / 16-bit PCM WAV file.
type WavInfo struct {
	Channels   int
	SampleRate int
	Bits       int
	DataOffset int64
	DataSize   int64
}

// ParseWav parses a RIFF/WAVE header from r (whose total size is size) and
// locates the "data" chunk. Only PCM (format 1 or WAVE_FORMAT_EXTENSIBLE with
// PCM subformat), 48000 Hz, 16-bit, mono or stereo files are accepted.
func ParseWav(r io.ReaderAt, size int64) (*WavInfo, error) {
	if size < 12 {
		return nil, errors.New("wav: file too small")
	}
	sr := io.NewSectionReader(r, 0, size)
	var hdr [12]byte
	if _, err := sr.ReadAt(hdr[:], 0); err != nil {
		return nil, fmt.Errorf("wav: read RIFF header: %w", err)
	}
	if string(hdr[0:4]) != "RIFF" || string(hdr[8:12]) != "WAVE" {
		return nil, errors.New("wav: not a RIFF/WAVE file")
	}
	info := &WavInfo{}
	haveFmt, haveData := false, false
	pos := int64(12)
	for pos+8 <= size && !(haveFmt && haveData) {
		var ch [8]byte
		if _, err := sr.ReadAt(ch[:], pos); err != nil {
			return nil, fmt.Errorf("wav: read chunk header at %d: %w", pos, err)
		}
		id := string(ch[0:4])
		sz := int64(binary.LittleEndian.Uint32(ch[4:8]))
		payload := pos + 8
		switch id {
		case "fmt ":
			if sz < 16 || payload+16 > size {
				return nil, errors.New("wav: fmt chunk too small")
			}
			buf := make([]byte, 16)
			if _, err := sr.ReadAt(buf, payload); err != nil {
				return nil, fmt.Errorf("wav: read fmt chunk: %w", err)
			}
			format := binary.LittleEndian.Uint16(buf[0:2])
			channels := int(binary.LittleEndian.Uint16(buf[2:4]))
			rate := int(binary.LittleEndian.Uint32(buf[4:8]))
			blockAlign := int(binary.LittleEndian.Uint16(buf[12:14]))
			bits := int(binary.LittleEndian.Uint16(buf[14:16]))
			if format == 0xFFFE && sz >= 40 && payload+40 <= size {
				// WAVE_FORMAT_EXTENSIBLE: the first two bytes of the SubFormat
				// GUID hold the actual format tag.
				ext := make([]byte, 24)
				if _, err := sr.ReadAt(ext, payload+16); err != nil {
					return nil, fmt.Errorf("wav: read extensible fmt: %w", err)
				}
				format = binary.LittleEndian.Uint16(ext[8:10])
			}
			if format != 1 {
				return nil, fmt.Errorf("wav: unsupported format tag %d (only PCM is supported)", format)
			}
			if channels != 1 && channels != 2 {
				return nil, fmt.Errorf("wav: channels=%d (only mono or stereo)", channels)
			}
			if rate != 48000 {
				return nil, fmt.Errorf("wav: sample rate %d Hz (only 48000 Hz is supported)", rate)
			}
			if bits != 16 {
				return nil, fmt.Errorf("wav: %d bits per sample (only 16-bit is supported)", bits)
			}
			if blockAlign != channels*2 {
				return nil, fmt.Errorf("wav: block align %d does not match %d channels at 16-bit", blockAlign, channels)
			}
			info.Channels, info.SampleRate, info.Bits = channels, rate, bits
			haveFmt = true
		case "data":
			info.DataOffset = payload
			info.DataSize = sz
			if info.DataOffset+info.DataSize > size {
				info.DataSize = size - info.DataOffset
			}
			if info.DataSize < 0 {
				info.DataSize = 0
			}
			haveData = true
		}
		next := payload + sz + (sz & 1)
		if next <= pos {
			return nil, errors.New("wav: corrupt chunk size")
		}
		pos = next
	}
	if !haveFmt {
		return nil, errors.New("wav: missing fmt chunk")
	}
	if !haveData {
		return nil, errors.New("wav: missing data chunk")
	}
	if info.DataSize == 0 {
		return nil, errors.New("wav: data chunk is empty")
	}
	return info, nil
}

// WavSource streams 48 kHz / 16-bit PCM from a WAV file, optionally looping.
type WavSource struct {
	f            *os.File
	info         *WavInfo
	pos          int64
	loop         bool
	frameSamples int
	frameBytes   int
	eof          bool
}

// NewWavSource opens path and validates it as 48 kHz / 16-bit mono/stereo PCM.
func NewWavSource(path string, loop bool, frameMs int) (*WavSource, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, fmt.Errorf("wav: %w", err)
	}
	st, err := f.Stat()
	if err != nil {
		_ = f.Close()
		return nil, fmt.Errorf("wav: %w", err)
	}
	info, err := ParseWav(f, st.Size())
	if err != nil {
		_ = f.Close()
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	frameSamples := 480 * frameMs / 10
	frameBytes := frameSamples * info.Channels * 2
	if loop && info.DataSize < int64(frameBytes) {
		_ = f.Close()
		return nil, fmt.Errorf("%s: loop requires at least one frame (%d bytes) of audio data, have %d", path, frameBytes, info.DataSize)
	}
	return &WavSource{f: f, info: info, loop: loop, frameSamples: frameSamples, frameBytes: frameBytes}, nil
}

// Channels returns the WAV channel count (1 or 2).
func (w *WavSource) Channels() int { return w.info.Channels }

// Info returns the parsed WAV header information.
func (w *WavSource) Info() WavInfo { return *w.info }

// ReadFrame reads the next frame, wrapping at the end of the data chunk when
// looping. At a non-looping end a final partial frame is zero padded; the
// following call returns io.EOF.
func (w *WavSource) ReadFrame() ([]int16, error) {
	if w.eof {
		return nil, io.EOF
	}
	buf := make([]byte, w.frameBytes)
	filled := 0
	for filled < w.frameBytes {
		remaining := w.info.DataSize - w.pos
		if remaining <= 0 {
			if w.loop {
				w.pos = 0
				continue
			}
			if filled == 0 {
				return nil, io.EOF
			}
			w.eof = true
			break
		}
		want := w.frameBytes - filled
		if int64(want) > remaining {
			want = int(remaining)
		}
		n, err := w.f.ReadAt(buf[filled:filled+want], w.info.DataOffset+w.pos)
		if n > 0 {
			filled += n
			w.pos += int64(n)
		}
		if err != nil && !errors.Is(err, io.EOF) {
			return nil, err
		}
		if n < want {
			// The file is shorter than the declared data chunk: treat what we
			// have as the end of the data.
			w.info.DataSize = w.pos
			if !w.loop {
				w.eof = true
				break
			}
		}
	}
	return bytesToPCM(buf), nil
}

// Close closes the underlying file.
func (w *WavSource) Close() error {
	if w.f == nil {
		return nil
	}
	err := w.f.Close()
	w.f = nil
	return err
}

// ---------------------------------------------------------------------------
// exec source

// ExecSource runs a command and reads raw s16le / 48 kHz / 1-or-2-channel PCM
// from its stdout.
type ExecSource struct {
	cmd          *exec.Cmd
	stdout       io.ReadCloser
	frameSamples int
	frameBytes   int
	eof          bool
	closed       bool
	closeMu      sync.Mutex
	waitOnce     sync.Once
	waitErr      error
}

// NewExecSource starts argv. stderr receives the child's standard error (may
// be nil). ctx cancellation kills the process.
func NewExecSource(ctx context.Context, argv []string, channels, frameMs int, stderr io.Writer) (*ExecSource, error) {
	if len(argv) == 0 || argv[0] == "" {
		return nil, errors.New("exec: empty command")
	}
	cmd := exec.CommandContext(ctx, argv[0], argv[1:]...)
	cmd.Stderr = stderr
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return nil, fmt.Errorf("exec: stdout pipe: %w", err)
	}
	if err := cmd.Start(); err != nil {
		return nil, fmt.Errorf("exec %q: %w", argv[0], err)
	}
	frameSamples := 480 * frameMs / 10
	return &ExecSource{
		cmd:          cmd,
		stdout:       stdout,
		frameSamples: frameSamples,
		frameBytes:   frameSamples * channels * 2,
	}, nil
}

func (e *ExecSource) wait() {
	e.waitOnce.Do(func() { e.waitErr = e.cmd.Wait() })
}

// ReadFrame reads one frame of raw PCM. A short final frame is zero padded
// and followed by io.EOF.
func (e *ExecSource) ReadFrame() ([]int16, error) {
	if e.eof {
		return nil, io.EOF
	}
	buf := make([]byte, e.frameBytes)
	n, err := io.ReadFull(e.stdout, buf)
	if err != nil {
		e.eof = true
		if errors.Is(err, io.EOF) {
			e.wait()
			return nil, io.EOF
		}
		if errors.Is(err, io.ErrUnexpectedEOF) {
			// Partial tail: return it zero padded, then EOF.
			for i := n; i < len(buf); i++ {
				buf[i] = 0
			}
			e.wait()
			return bytesToPCM(buf), nil
		}
		e.wait()
		return nil, err
	}
	return bytesToPCM(buf), nil
}

// Close kills the child process (if still running) and closes the pipe. It is
// idempotent.
func (e *ExecSource) Close() error {
	e.closeMu.Lock()
	defer e.closeMu.Unlock()
	if e.closed {
		return nil
	}
	e.closed = true
	if e.cmd.Process != nil {
		_ = e.cmd.Process.Kill()
	}
	_ = e.stdout.Close()
	e.wait()
	return nil
}

// ---------------------------------------------------------------------------
// helpers

func bytesToPCM(buf []byte) []int16 {
	out := make([]int16, len(buf)/2)
	for i := range out {
		out[i] = int16(binary.LittleEndian.Uint16(buf[2*i : 2*i+2]))
	}
	return out
}

// applyGain multiplies every sample by gain (0..2) and clamps to int16.
func applyGain(pcm []int16, gain float64) {
	if gain == 1.0 {
		return
	}
	for i, s := range pcm {
		v := math.Round(float64(s) * gain)
		if v > 32767 {
			v = 32767
		} else if v < -32768 {
			v = -32768
		}
		pcm[i] = int16(v)
	}
}

// sleepCtx waits for d or until ctx is done. It reports false when ctx ended.
func sleepCtx(ctx context.Context, d time.Duration) bool {
	if d <= 0 {
		return ctx.Err() == nil
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-t.C:
		return true
	}
}
