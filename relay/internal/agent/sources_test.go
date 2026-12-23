package agent

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"math"
	"os"
	"path/filepath"
	"strconv"
	"testing"
	"time"
)

func TestToneSource(t *testing.T) {
	const freq = 1000.0
	src := NewToneSource(freq, 2, 10)
	f1, err := src.ReadFrame()
	if err != nil {
		t.Fatal(err)
	}
	if len(f1) != 480*2 {
		t.Fatalf("frame samples = %d, want 960", len(f1))
	}
	// Verify against the sine formula and check both channels are identical.
	step := 2 * math.Pi * freq / 48000
	for i := 0; i < 480; i++ {
		want := int16(math.Round(math.Sin(float64(i)*step) * 0.25 * 32767))
		if f1[2*i] != want || f1[2*i+1] != want {
			t.Fatalf("sample %d = (%d,%d), want %d", i, f1[2*i], f1[2*i+1], want)
		}
	}
	// Phase is continuous across frames.
	f2, err := src.ReadFrame()
	if err != nil {
		t.Fatal(err)
	}
	want := int16(math.Round(math.Sin(480*step) * 0.25 * 32767))
	if f2[0] != want {
		t.Fatalf("first sample of frame 2 = %d, want %d (phase continuity)", f2[0], want)
	}
	// 20 ms mono frames are 960 samples and bounded by the amplitude.
	src20 := NewToneSource(440, 1, 20)
	f, err := src20.ReadFrame()
	if err != nil {
		t.Fatal(err)
	}
	if len(f) != 960 {
		t.Fatalf("20ms mono frame samples = %d, want 960", len(f))
	}
	for i, s := range f {
		if s > 8192 || s < -8192 {
			t.Fatalf("sample %d = %d exceeds 0.25 amplitude", i, s)
		}
	}
	// 1 second worth of frames at 440 Hz keeps the phase bounded.
	for i := 0; i < 100; i++ {
		if _, err := src20.ReadFrame(); err != nil {
			t.Fatal(err)
		}
	}
}
func TestApplyGain(t *testing.T) {
	pcm := []int16{100, -100, 32767, -32768, 0, 1}
	orig := append([]int16(nil), pcm...)
	applyGain(pcm, 1.0)
	if !equalPCM(pcm, orig) {
		t.Fatal("gain 1.0 must not modify samples")
	}
	applyGain(pcm, 2.0)
	want := []int16{200, -200, 32767, -32768, 0, 2}
	if !equalPCM(pcm, want) {
		t.Fatalf("gain 2.0 = %v, want %v", pcm, want)
	}
	pcm = append([]int16(nil), orig...)
	applyGain(pcm, 0.5)
	want = []int16{50, -50, 16384, -16384, 0, 1} // Round(16383.5)=16384, Round(-16384)= -16384, Round(0.5)=1
	if !equalPCM(pcm, want) {
		t.Fatalf("gain 0.5 = %v, want %v", pcm, want)
	}
	pcm = append([]int16(nil), orig...)
	applyGain(pcm, 0)
	for _, s := range pcm {
		if s != 0 {
			t.Fatalf("gain 0 produced %d", s)
		}
	}
}

func equalPCM(a, b []int16) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}

// wavOpts controls the synthetic WAV built by buildWAV.
type wavOpts struct {
	channels    int
	rate        int
	bits        int
	formatTag   int
	extensible  bool
	extraChunk  bool // insert a LIST chunk with odd size before data
	declaredLen int  // if >0, override data chunk declared size
	rawData     []byte
}

func buildWAV(o wavOpts) []byte {
	if o.formatTag == 0 {
		o.formatTag = 1
	}
	if o.bits == 0 {
		o.bits = 16
	}
	blockAlign := o.channels * o.bits / 8
	var fmtChunk []byte
	if o.extensible {
		fmtChunk = make([]byte, 40)
		binary.LittleEndian.PutUint16(fmtChunk[0:2], 0xFFFE)
		binary.LittleEndian.PutUint16(fmtChunk[2:4], uint16(o.channels))
		binary.LittleEndian.PutUint32(fmtChunk[4:8], uint32(o.rate))
		binary.LittleEndian.PutUint32(fmtChunk[8:12], uint32(o.rate*blockAlign))
		binary.LittleEndian.PutUint16(fmtChunk[12:14], uint16(blockAlign))
		binary.LittleEndian.PutUint16(fmtChunk[14:16], uint16(o.bits))
		binary.LittleEndian.PutUint16(fmtChunk[16:18], 22) // cbSize
		binary.LittleEndian.PutUint16(fmtChunk[18:20], uint16(o.bits))
		binary.LittleEndian.PutUint16(fmtChunk[24:26], uint16(o.formatTag))
	} else {
		fmtChunk = make([]byte, 16)
		binary.LittleEndian.PutUint16(fmtChunk[0:2], uint16(o.formatTag))
		binary.LittleEndian.PutUint16(fmtChunk[2:4], uint16(o.channels))
		binary.LittleEndian.PutUint32(fmtChunk[4:8], uint32(o.rate))
		binary.LittleEndian.PutUint32(fmtChunk[8:12], uint32(o.rate*blockAlign))
		binary.LittleEndian.PutUint16(fmtChunk[12:14], uint16(blockAlign))
		binary.LittleEndian.PutUint16(fmtChunk[14:16], uint16(o.bits))
	}
	var body []byte
	body = append(body, "WAVE"...)
	appendChunk := func(id string, payload []byte) {
		body = append(body, id...)
		body = binary.LittleEndian.AppendUint32(body, uint32(len(payload)))
		body = append(body, payload...)
		if len(payload)%2 == 1 {
			body = append(body, 0) // RIFF padding
		}
	}
	appendChunk("fmt ", fmtChunk)
	if o.extraChunk {
		appendChunk("LIST", []byte("INFOodd")) // odd length (8? make 7)
	}
	dataLen := len(o.rawData)
	if o.declaredLen > 0 {
		dataLen = o.declaredLen
	}
	body = append(body, "data"...)
	body = binary.LittleEndian.AppendUint32(body, uint32(dataLen))
	body = append(body, o.rawData...)
	out := make([]byte, 0, 12+len(body))
	out = append(out, "RIFF"...)
	out = binary.LittleEndian.AppendUint32(out, uint32(4+len(body)))
	out = append(out, body...)
	return out
}

func pcmBytes(samples []int16) []byte {
	b := make([]byte, len(samples)*2)
	for i, s := range samples {
		binary.LittleEndian.PutUint16(b[2*i:], uint16(s))
	}
	return b
}

func TestParseWavAndWavSource(t *testing.T) {
	// 1000 mono samples with value == index.
	data := make([]int16, 1000)
	for i := range data {
		data[i] = int16(i)
	}
	dir := t.TempDir()
	write := func(name string, content []byte) string {
		p := filepath.Join(dir, name)
		if err := os.WriteFile(p, content, 0o600); err != nil {
			t.Fatal(err)
		}
		return p
	}

	// Non-looping: 480 + 480 + 40 samples zero padded, then EOF.
	path := write("mono.wav", buildWAV(wavOpts{channels: 1, rate: 48000, rawData: pcmBytes(data), extraChunk: true}))
	ws, err := NewWavSource(path, false, 10)
	if err != nil {
		t.Fatalf("NewWavSource: %v", err)
	}
	if ws.Channels() != 1 {
		t.Fatalf("channels = %d", ws.Channels())
	}
	info := ws.Info()
	if info.SampleRate != 48000 || info.Bits != 16 || info.DataSize != 2000 {
		t.Fatalf("info = %+v", info)
	}
	var got []int16
	for {
		f, err := ws.ReadFrame()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			t.Fatalf("ReadFrame: %v", err)
		}
		if len(f) != 480 {
			t.Fatalf("frame len = %d", len(f))
		}
		got = append(got, f...)
	}
	if len(got) != 3*480 {
		t.Fatalf("total samples = %d, want %d", len(got), 3*480)
	}
	for i := 0; i < 1000; i++ {
		if got[i] != int16(i) {
			t.Fatalf("sample %d = %d, want %d", i, got[i], int16(i))
		}
	}
	for i := 1000; i < 1440; i++ {
		if got[i] != 0 {
			t.Fatalf("padding sample %d = %d, want 0", i, got[i])
		}
	}
	if _, err := ws.ReadFrame(); !errors.Is(err, io.EOF) {
		t.Fatalf("after EOF: %v", err)
	}
	_ = ws.Close()

	// Looping: continuous wrap-around over 5 frames (2400 samples).
	ws, err = NewWavSource(path, true, 10)
	if err != nil {
		t.Fatal(err)
	}
	for fidx := 0; fidx < 5; fidx++ {
		f, err := ws.ReadFrame()
		if err != nil {
			t.Fatalf("loop frame %d: %v", fidx, err)
		}
		for i := 0; i < 480; i++ {
			want := int16((fidx*480 + i) % 1000)
			if f[i] != want {
				t.Fatalf("loop sample %d = %d, want %d", fidx*480+i, f[i], want)
			}
		}
	}
	_ = ws.Close()

	// Stereo 20 ms frames: 2 channels, 960 samples per channel per frame.
	stereo := make([]int16, 2000*2)
	for i := range stereo {
		stereo[i] = int16(i % 30000)
	}
	spath := write("stereo.wav", buildWAV(wavOpts{channels: 2, rate: 48000, rawData: pcmBytes(stereo)}))
	ws, err = NewWavSource(spath, false, 20)
	if err != nil {
		t.Fatalf("stereo: %v", err)
	}
	if ws.Channels() != 2 {
		t.Fatalf("stereo channels = %d", ws.Channels())
	}
	f1, err := ws.ReadFrame()
	if err != nil {
		t.Fatal(err)
	}
	if len(f1) != 960*2 {
		t.Fatalf("stereo 20ms frame len = %d, want 1920", len(f1))
	}
	for i := 0; i < 100; i++ {
		if f1[i] != int16(i) {
			t.Fatalf("stereo sample %d = %d", i, f1[i])
		}
	}
	_ = ws.Close()

	// WAVE_FORMAT_EXTENSIBLE with PCM subformat is accepted.
	epath := write("ext.wav", buildWAV(wavOpts{channels: 1, rate: 48000, rawData: pcmBytes(data[:480]), extensible: true, formatTag: 1}))
	ews, err := NewWavSource(epath, false, 10)
	if err != nil {
		t.Errorf("extensible PCM WAV rejected: %v", err)
	} else {
		_ = ews.Close()
	}

	// Rejections.
	bad := map[string][]byte{
		"rate44100":  buildWAV(wavOpts{channels: 1, rate: 44100, rawData: pcmBytes(data[:480])}),
		"bits8":      buildWAV(wavOpts{channels: 1, rate: 48000, bits: 8, rawData: make([]byte, 480)}),
		"channels3":  buildWAV(wavOpts{channels: 3, rate: 48000, rawData: pcmBytes(data[:480])}),
		"float":      buildWAV(wavOpts{channels: 1, rate: 48000, formatTag: 3, rawData: pcmBytes(data[:480])}),
		"empty data": buildWAV(wavOpts{channels: 1, rate: 48000, rawData: nil}),
		"not riff":   []byte("RIFFxxxxAVI "),
	}
	for name, content := range bad {
		p := write("bad-"+name+".wav", content)
		if _, err := NewWavSource(p, false, 10); err == nil {
			t.Errorf("%s: NewWavSource unexpectedly succeeded", name)
		}
	}
	// Loop with less than one frame of data is rejected.
	short := write("short.wav", buildWAV(wavOpts{channels: 1, rate: 48000, rawData: pcmBytes(data[:100])}))
	if _, err := NewWavSource(short, true, 10); err == nil {
		t.Error("loop with less than one frame must fail")
	}
	// Missing file.
	if _, err := NewWavSource(filepath.Join(dir, "missing.wav"), false, 10); err == nil {
		t.Error("missing file must fail")
	}
	// Declared data length larger than the file is clamped.
	trunc := write("trunc.wav", buildWAV(wavOpts{channels: 1, rate: 48000, rawData: pcmBytes(data[:500]), declaredLen: 5000}))
	ws, err = NewWavSource(trunc, false, 10)
	if err != nil {
		t.Fatal(err)
	}
	if ws.Info().DataSize != 1000 {
		t.Fatalf("clamped data size = %d, want 1000", ws.Info().DataSize)
	}
	_ = ws.Close()
}

// TestHelperProcessEcho is not a real test: it is the child process used by
// TestExecSource to emit deterministic raw PCM.
func TestHelperProcessEcho(t *testing.T) {
	if os.Getenv("AD_HELPER_WRITER") != "1" {
		return
	}
	if os.Getenv("AD_HELPER_SLEEP") == "1" {
		time.Sleep(30 * time.Second)
		os.Exit(0)
	}
	n, _ := strconv.Atoi(os.Getenv("AD_HELPER_N"))
	buf := make([]byte, n*2)
	for i := 0; i < n; i++ {
		binary.LittleEndian.PutUint16(buf[2*i:], uint16(int16(i)))
	}
	_, _ = os.Stdout.Write(buf)
	os.Exit(0)
}

func helperCmd() []string {
	return []string{os.Args[0], "-test.run=^TestHelperProcessEcho$"}
}

func TestExecSource(t *testing.T) {
	t.Setenv("AD_HELPER_WRITER", "1")
	t.Setenv("AD_HELPER_N", "1000")
	// Environment is inherited by the child. Note: t.Setenv affects this
	// process; the child helper reads the same variables.
	src, err := NewExecSource(context.Background(), helperCmd(), 1, 10, nil)
	if err != nil {
		t.Fatalf("NewExecSource: %v", err)
	}
	defer src.Close()
	var got []int16
	for {
		f, err := src.ReadFrame()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			t.Fatalf("ReadFrame: %v", err)
		}
		got = append(got, f...)
	}
	if len(got) != 3*480 {
		t.Fatalf("samples = %d, want 1440", len(got))
	}
	for i := 0; i < 1000; i++ {
		if got[i] != int16(i) {
			t.Fatalf("sample %d = %d, want %d", i, got[i], int16(i))
		}
	}
	for i := 1000; i < 1440; i++ {
		if got[i] != 0 {
			t.Fatalf("tail padding sample %d = %d", i, got[i])
		}
	}

	// Stereo + 20 ms: 2 channels interleaved, 1920 samples per frame.
	t.Setenv("AD_HELPER_N", "2000") // 4000 bytes = 1000 stereo samples? 1000 samples/channel → 1 frame (960) + 40 tail
	src2, err := NewExecSource(context.Background(), helperCmd(), 2, 20, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer src2.Close()
	f, err := src2.ReadFrame()
	if err != nil || len(f) != 1920 {
		t.Fatalf("stereo frame: len=%d err=%v", len(f), err)
	}
	for i := 0; i < 1920; i++ {
		if f[i] != int16(i) {
			t.Fatalf("stereo sample %d = %d", i, f[i])
		}
	}
	f2, err := src2.ReadFrame()
	if err != nil {
		t.Fatalf("tail frame: %v", err)
	}
	if len(f2) != 1920 || f2[0] != 1920 || f2[79] != 1999 || f2[80] != 0 {
		t.Fatalf("tail frame content wrong: f2[0]=%d f2[79]=%d f2[80]=%d", f2[0], f2[79], f2[80])
	}
	if _, err := src2.ReadFrame(); !errors.Is(err, io.EOF) {
		t.Fatalf("expected EOF after tail, got %v", err)
	}

	// A blocked child (sleeping without output) is killed by Close.
	t.Setenv("AD_HELPER_SLEEP", "1")
	src3, err := NewExecSource(context.Background(), helperCmd(), 1, 10, nil)
	if err != nil {
		t.Fatalf("sleep helper: %v", err)
	}
	done := make(chan struct{})
	go func() {
		_, _ = src3.ReadFrame()
		close(done)
	}()
	time.Sleep(50 * time.Millisecond)
	closeStart := time.Now()
	if err := src3.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("ReadFrame did not return after Close")
	}
	if time.Since(closeStart) > 4*time.Second {
		t.Fatalf("Close took %v", time.Since(closeStart))
	}

	// Empty command is rejected.
	if _, err := NewExecSource(context.Background(), nil, 1, 10, nil); err == nil {
		t.Error("empty argv must fail")
	}
	// Non-existent program fails to start.
	if _, err := NewExecSource(context.Background(), []string{filepath.Join(t.TempDir(), "no-such-program")}, 1, 10, nil); err == nil {
		t.Error("missing program must fail")
	}
}
