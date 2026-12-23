//go:build !cgo || !linux

// Package opus stub for builds without cgo or outside Linux. It exposes the
// same API as the libopus wrapper but every encoder call returns
// ErrUnavailable so the module builds and tests run on Windows.
package opus

import "errors"

// Constants mirror the cgo implementation.
const (
	SampleRate      = 48000
	MaxFrameSamples = 960 // 20 ms at 48 kHz (per channel)
	MaxPacketBytes  = 4000
)

// ErrUnavailable is returned by every encoder call in the stub build.
var ErrUnavailable = errors.New("opus: built without libopus (requires cgo and linux with libopus)")

// Encoder is an unavailable encoder stub.
type Encoder struct{}

// NewEncoder always fails with ErrUnavailable.
func NewEncoder(sampleRate, channels int) (*Encoder, error) { return nil, ErrUnavailable }

// SetBitrate always fails with ErrUnavailable.
func (e *Encoder) SetBitrate(bps int) error { return ErrUnavailable }

// Encode always fails with ErrUnavailable.
func (e *Encoder) Encode(pcm []int16, frameSamplesPerChannel int) ([]byte, error) {
	return nil, ErrUnavailable
}

// Close is a no-op.
func (e *Encoder) Close() error { return nil }

// Available reports whether a real libopus encoder is linked in.
func Available() bool { return false }
