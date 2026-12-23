//go:build cgo && linux

// Package opus is a thin cgo wrapper around libopus used by audiodrop-agent
// for encoding PCM to Opus. On builds without cgo or on non-Linux platforms a
// stub implementation is compiled instead (see opus_stub.go), so the rest of
// the module builds and tests everywhere.
package opus

/*
#cgo pkg-config: opus
#include <opus.h>

static int ad_encoder_set_bitrate(OpusEncoder *enc, opus_int32 bps) {
    return opus_encoder_ctl(enc, OPUS_SET_BITRATE(bps));
}

static int ad_encoder_set_complexity(OpusEncoder *enc, opus_int32 complexity) {
    return opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(complexity));
}
*/
import "C"

import (
	"errors"
	"fmt"
	"unsafe"
)

// Constants mirror the libopus limits used by the relay protocol.
const (
	SampleRate      = 48000
	MaxFrameSamples = 960 // 20 ms at 48 kHz (per channel)
	MaxPacketBytes  = 4000
)

// ErrUnavailable is returned by the stub implementation.
var ErrUnavailable = errors.New("opus: encoder is not available in this build")

// Encoder wraps an OpusEncoder configured for OPUS_APPLICATION_AUDIO.
type Encoder struct {
	enc      *C.OpusEncoder
	channels int
}

// NewEncoder creates an Opus encoder for 48 kHz mono or stereo audio using
// OPUS_APPLICATION_AUDIO and complexity 10.
func NewEncoder(sampleRate, channels int) (*Encoder, error) {
	if sampleRate != SampleRate {
		return nil, fmt.Errorf("opus: sample rate must be %d", SampleRate)
	}
	if channels != 1 && channels != 2 {
		return nil, fmt.Errorf("opus: channels must be 1 or 2")
	}
	var cerr C.int
	enc := C.opus_encoder_create(C.opus_int32(sampleRate), C.int(channels), C.OPUS_APPLICATION_AUDIO, &cerr)
	if enc == nil || cerr != C.OPUS_OK {
		return nil, fmt.Errorf("opus: opus_encoder_create failed (%d)", int(cerr))
	}
	if rc := C.ad_encoder_set_complexity(enc, 10); rc != C.OPUS_OK {
		C.opus_encoder_destroy(enc)
		return nil, fmt.Errorf("opus: set complexity failed (%d)", int(rc))
	}
	return &Encoder{enc: enc, channels: channels}, nil
}

// SetBitrate sets the target bitrate in bits per second (6000..256000).
func (e *Encoder) SetBitrate(bps int) error {
	if e.enc == nil {
		return ErrUnavailable
	}
	if bps < 6000 || bps > 256000 {
		return fmt.Errorf("opus: bitrate %d out of range", bps)
	}
	if rc := C.ad_encoder_set_bitrate(e.enc, C.opus_int32(bps)); rc != C.OPUS_OK {
		return fmt.Errorf("opus: set bitrate failed (%d)", int(rc))
	}
	return nil
}

// Encode encodes exactly frameSamplesPerChannel interleaved int16 samples per
// channel (480 for 10 ms or 960 for 20 ms at 48 kHz) and returns one Opus
// packet.
func (e *Encoder) Encode(pcm []int16, frameSamplesPerChannel int) ([]byte, error) {
	if e.enc == nil {
		return nil, ErrUnavailable
	}
	if frameSamplesPerChannel != 480 && frameSamplesPerChannel != 960 {
		return nil, fmt.Errorf("opus: frame must be 480 or 960 samples per channel")
	}
	want := frameSamplesPerChannel * e.channels
	if len(pcm) != want {
		return nil, fmt.Errorf("opus: got %d samples, want %d", len(pcm), want)
	}
	out := make([]byte, MaxPacketBytes)
	n := C.opus_encode(e.enc,
		(*C.opus_int16)(unsafe.Pointer(&pcm[0])),
		C.opus_int32(frameSamplesPerChannel),
		(*C.uchar)(unsafe.Pointer(&out[0])),
		C.opus_int32(len(out)))
	if n < 0 {
		return nil, fmt.Errorf("opus: opus_encode failed (%d)", int(n))
	}
	return out[:int(n)], nil
}

// Close destroys the underlying encoder.
func (e *Encoder) Close() error {
	if e.enc != nil {
		C.opus_encoder_destroy(e.enc)
		e.enc = nil
	}
	return nil
}

// Available reports whether a real libopus encoder is linked in.
func Available() bool { return true }
