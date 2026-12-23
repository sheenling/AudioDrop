package wire_test

import (
	"bytes"
	"encoding/binary"
	"errors"
	"io"
	"testing"

	"github.com/sheenling/AudioDrop/relay/internal/wire"
)

func TestBuildAndReadFrame(t *testing.T) {
	frame := wire.BuildFrame(wire.TypePing, []byte{1, 2, 3, 4})
	if len(frame) != 4+1+4 {
		t.Fatalf("frame len = %d", len(frame))
	}
	if got := binary.LittleEndian.Uint32(frame[:4]); got != 5 {
		t.Fatalf("len field = %d, want 5 (type + body)", got)
	}
	fr, err := wire.ReadFrame(bytes.NewReader(frame), wire.MaxFrameBytes)
	if err != nil {
		t.Fatalf("ReadFrame: %v", err)
	}
	if fr.Type != wire.TypePing || !bytes.Equal(fr.Body, []byte{1, 2, 3, 4}) || !bytes.Equal(fr.Raw, frame) {
		t.Fatalf("decoded frame mismatch: %+v", fr)
	}

	// Empty body is valid: len = 1.
	empty := wire.BuildFrame(0x7E, nil)
	fr, err = wire.ReadFrame(bytes.NewReader(empty), wire.MaxFrameBytes)
	if err != nil || fr.Type != 0x7E || len(fr.Body) != 0 {
		t.Fatalf("empty body frame: %+v, %v", fr, err)
	}

	// Two frames back to back.
	stream := append(append([]byte{}, frame...), empty...)
	r := bytes.NewReader(stream)
	f1, err := wire.ReadFrame(r, wire.MaxFrameBytes)
	if err != nil {
		t.Fatal(err)
	}
	f2, err := wire.ReadFrame(r, wire.MaxFrameBytes)
	if err != nil {
		t.Fatal(err)
	}
	if f1.Type != wire.TypePing || f2.Type != 0x7E {
		t.Fatalf("stream decode: %v %v", f1.Type, f2.Type)
	}
}

func TestReadFrameLimits(t *testing.T) {
	// Length zero.
	zero := make([]byte, 8)
	_, err := wire.ReadFrame(bytes.NewReader(zero), wire.MaxFrameBytes)
	if !errors.Is(err, wire.ErrLengthZero) {
		t.Fatalf("zero length: got %v, want ErrLengthZero", err)
	}

	// Length > max: rejected from the 4-byte header alone (body not needed).
	hdr := make([]byte, 4)
	binary.LittleEndian.PutUint32(hdr, wire.MaxFrameBytes+1)
	_, err = wire.ReadFrame(bytes.NewReader(hdr), wire.MaxFrameBytes)
	if !errors.Is(err, wire.ErrFrameTooLarge) {
		t.Fatalf("too large: got %v, want ErrFrameTooLarge", err)
	}

	// Exactly max is accepted.
	body := make([]byte, wire.MaxFrameBytes-1)
	frame := wire.BuildFrame(0x55, body)
	if len(frame) != 4+wire.MaxFrameBytes {
		t.Fatalf("max frame size %d", len(frame))
	}
	if fr, err := wire.ReadFrame(bytes.NewReader(frame), wire.MaxFrameBytes); err != nil || len(fr.Body) != len(body) {
		t.Fatalf("max frame rejected: %v", err)
	}

	// Truncated body -> io.ErrUnexpectedEOF.
	binary.LittleEndian.PutUint32(hdr, 10)
	_, err = wire.ReadFrame(bytes.NewReader(append(hdr, 0x01, 0x02)), wire.MaxFrameBytes)
	if !errors.Is(err, io.ErrUnexpectedEOF) {
		t.Fatalf("truncated: got %v, want io.ErrUnexpectedEOF", err)
	}
	// Clean EOF on the 4-byte header returns io.EOF.
	if _, err := wire.ReadFrame(bytes.NewReader(nil), wire.MaxFrameBytes); !errors.Is(err, io.EOF) {
		t.Fatalf("empty reader: got %v, want io.EOF", err)
	}
}

func validHeader() wire.V2Header {
	return wire.V2Header{
		Magic:      wire.V2Magic,
		Version:    wire.V2Version,
		Flags:      wire.V2FlagOpus,
		Seq:        1234,
		Timestamp:  96000,
		PayloadLen: 4,
	}
}

func TestV2HeaderMarshalParse(t *testing.T) {
	h := wire.V2Header{Magic: 0x4441, Version: 2, Flags: 0x09, Seq: 0x01020304, Timestamp: 0x11223344, PayloadLen: 0x5566}
	b := h.Marshal()
	// Little-endian layout check.
	want := []byte{0x41, 0x44, 2, 0x09, 0x04, 0x03, 0x02, 0x01, 0x44, 0x33, 0x22, 0x11, 0x66, 0x55}
	if !bytes.Equal(b[:], want) {
		t.Fatalf("marshal = % x, want % x", b, want)
	}
	got, err := wire.ParseV2Header(b[:])
	if err != nil || got != h {
		t.Fatalf("parse = %+v, %v", got, err)
	}
	if !got.Opus() {
		t.Fatal("Opus() should be true with bit3 set")
	}
}

func TestValidateRelayMediaBody(t *testing.T) {
	mk := func(sid uint16, h wire.V2Header, payload []byte) []byte {
		return wire.BuildMediaBody(sid, h.Marshal(), payload)
	}

	// Valid: 1-byte payload, 1440-byte payload, extra non-Opus flag bits.
	for _, payloadLen := range []int{1, 100, wire.MaxOpusPayload} {
		payload := bytes.Repeat([]byte{0xAB}, payloadLen)
		h := validHeader()
		h.PayloadLen = uint16(payloadLen)
		h.Flags = wire.V2FlagOpus | wire.V2FlagReset | wire.V2FlagSilence | wire.V2FlagFEC
		body := mk(7, h, payload)
		info, err := wire.ValidateRelayMediaBody(body)
		if err != nil {
			t.Fatalf("payload %d: %v", payloadLen, err)
		}
		if info.StreamID != 7 || info.Header != h || !bytes.Equal(info.Payload, payload) {
			t.Fatalf("payload %d: info mismatch %+v", payloadLen, info)
		}
		if len(body)+1 > wire.MaxMediaFrameBytes {
			t.Fatalf("frame exceeds media limit: %d", len(body)+1)
		}
	}

	cases := []struct {
		name string
		body []byte
		want error
	}{
		{"too short empty", nil, wire.ErrMediaTooShort},
		{"too short header only", make([]byte, wire.MediaHeaderLen), wire.ErrMediaTooShort},
		{"bad magic", mk(1, func() wire.V2Header { h := validHeader(); h.Magic = 0x1234; return h }(), []byte{1, 2, 3, 4}), wire.ErrBadMagic},
		{"bad version", mk(1, func() wire.V2Header { h := validHeader(); h.Version = 1; return h }(), []byte{1, 2, 3, 4}), wire.ErrBadVersion},
		{"pcm only (no opus bit)", mk(1, func() wire.V2Header { h := validHeader(); h.Flags = wire.V2FlagReset; return h }(), []byte{1, 2, 3, 4}), wire.ErrNotOpus},
		{"flags zero", mk(1, func() wire.V2Header { h := validHeader(); h.Flags = 0; return h }(), []byte{1, 2, 3, 4}), wire.ErrNotOpus},
		{"payload_len mismatch", mk(1, func() wire.V2Header { h := validHeader(); h.PayloadLen = 5; return h }(), []byte{1, 2, 3, 4}), wire.ErrBadPayloadLength},
		{"payload_len zero", mk(1, func() wire.V2Header { h := validHeader(); h.PayloadLen = 0; return h }(), []byte{1, 2, 3, 4}), wire.ErrBadPayloadLength},
	}
	for _, c := range cases {
		_, err := wire.ValidateRelayMediaBody(c.body)
		if !errors.Is(err, c.want) {
			t.Errorf("%s: got %v, want %v", c.name, err, c.want)
		}
	}

	// Payload of 1441 bytes: frame len = 1 + 2 + 14 + 1441 = 1458 <= 1500, so
	// the header payload_len limit (1440) rejects it.
	h := validHeader()
	h.PayloadLen = 1441
	if _, err := wire.ValidateRelayMediaBody(mk(1, h, make([]byte, 1441))); !errors.Is(err, wire.ErrPayloadSize) {
		t.Errorf("payload 1441: got %v, want ErrPayloadSize", err)
	}
	// Body that pushes the frame over 1500 bytes: 2+14+1440 = 1456 is the max
	// valid body; append junk to exceed 1499.
	big := append(mk(1, validHeader(), make([]byte, 1440)), make([]byte, 50)...)
	if len(big)+1 <= wire.MaxMediaFrameBytes {
		t.Fatalf("test body too small: %d", len(big))
	}
	if _, err := wire.ValidateRelayMediaBody(big); !errors.Is(err, wire.ErrMediaTooLong) {
		t.Errorf("oversized body: got %v, want ErrMediaTooLong", err)
	}
	// 1441-byte payload with declared 1440 -> mismatch.
	h = validHeader()
	h.PayloadLen = 1440
	if _, err := wire.ValidateRelayMediaBody(mk(1, h, make([]byte, 1441))); !errors.Is(err, wire.ErrPayloadSize) && !errors.Is(err, wire.ErrBadPayloadLength) {
		t.Errorf("payload 1441 declared 1440: got %v", err)
	}

	// Frame length exactly 1500 is accepted at the wire layer (body 1499)
	// though payload_len validation rejects the junk; just check the limit
	// boundary does not report ErrMediaTooLong.
	edge := append(mk(1, validHeader(), make([]byte, 1440)), make([]byte, 43)...) // body = 1456+43 = 1499 -> frame 1500
	if len(edge) != 1499 {
		t.Fatalf("edge body len = %d", len(edge))
	}
	if _, err := wire.ValidateRelayMediaBody(edge); errors.Is(err, wire.ErrMediaTooLong) {
		t.Errorf("frame len 1500 must not trip ErrMediaTooLong: %v", err)
	}
	if _, err := wire.ValidateRelayMediaBody(append(edge, 0)); !errors.Is(err, wire.ErrMediaTooLong) {
		t.Errorf("frame len 1501 should trip ErrMediaTooLong: %v", err)
	}
}

func TestTypeName(t *testing.T) {
	if wire.TypeName(wire.TypeMedia) != "MEDIA" || wire.TypeName(wire.TypeAuth) != "AUTH" {
		t.Fatal("TypeName mismatch")
	}
	if wire.TypeName(0xEE) != "UNKNOWN(0xEE)" {
		t.Fatalf("unknown type name: %q", wire.TypeName(0xEE))
	}
}
