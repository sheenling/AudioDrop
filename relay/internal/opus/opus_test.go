package opus

import (
	"errors"
	"runtime"
	"testing"
)

func TestEncoderAvailability(t *testing.T) {
	if Available() {
		// Real libopus build (Linux + cgo): exercise validation and encoding.
		if _, err := NewEncoder(44100, 1); err == nil {
			t.Fatal("44100 Hz must be rejected")
		}
		if _, err := NewEncoder(48000, 3); err == nil {
			t.Fatal("3 channels must be rejected")
		}
		enc, err := NewEncoder(48000, 2)
		if err != nil {
			t.Fatalf("NewEncoder: %v", err)
		}
		defer enc.Close()
		if err := enc.SetBitrate(96000); err != nil {
			t.Fatalf("SetBitrate: %v", err)
		}
		if err := enc.SetBitrate(100); err == nil {
			t.Fatal("bitrate out of range must fail")
		}
		pcm := make([]int16, 480*2)
		for i := range pcm {
			pcm[i] = int16((i * 37) % 3000)
		}
		if _, err := enc.Encode(pcm[:10], 480); err == nil {
			t.Fatal("wrong sample count must fail")
		}
		pkt, err := enc.Encode(pcm, 480)
		if err != nil {
			t.Fatalf("Encode: %v", err)
		}
		if len(pkt) == 0 || len(pkt) > MaxPacketBytes {
			t.Fatalf("packet length %d", len(pkt))
		}
		return
	}
	// Stub build: everything must fail cleanly with ErrUnavailable.
	if runtime.GOOS != "windows" && runtime.GOOS != "linux" {
		t.Logf("stub build on %s", runtime.GOOS)
	}
	if _, err := NewEncoder(48000, 1); !errors.Is(err, ErrUnavailable) {
		t.Fatalf("NewEncoder stub err = %v, want ErrUnavailable", err)
	}
	var e Encoder
	if err := e.SetBitrate(96000); !errors.Is(err, ErrUnavailable) {
		t.Fatalf("SetBitrate stub err = %v", err)
	}
	if _, err := e.Encode(nil, 480); !errors.Is(err, ErrUnavailable) {
		t.Fatalf("Encode stub err = %v", err)
	}
	if err := e.Close(); err != nil {
		t.Fatalf("Close stub err = %v", err)
	}
}
