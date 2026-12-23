package wire

import (
	"encoding/binary"
	"errors"
	"fmt"
)

// AudioDrop v2 media header constants (shared with the LAN protocol, see
// docs/03-protocol.md §7). On the relay the Opus flag bit MUST be set.
const (
	V2HeaderLen = 14
	V2Magic     = 0x4441 // 'A','D' little-endian
	V2Version   = 2

	V2FlagReset   = 1 << 0
	V2FlagSilence = 1 << 1
	V2FlagFEC     = 1 << 2
	V2FlagOpus    = 1 << 3
)

// Errors returned when validating a MEDIA body. Every one of them maps to
// ERROR{PROTOCOL_ERROR} on the server.
var (
	ErrMediaTooShort    = errors.New("media body too short")
	ErrMediaTooLong     = errors.New("media frame exceeds 1500 bytes")
	ErrBadMagic         = errors.New("bad v2 header magic")
	ErrBadVersion       = errors.New("unsupported v2 header version")
	ErrNotOpus          = errors.New("v2 header Opus flag not set")
	ErrBadPayloadLength = errors.New("v2 header payload_len does not match body")
	ErrPayloadSize      = errors.New("opus payload length out of range")
)

// V2Header is the 14-byte AudioDrop v2 media header.
type V2Header struct {
	Magic      uint16
	Version    uint8
	Flags      uint8
	Seq        uint32
	Timestamp  uint32
	PayloadLen uint16
}

// Marshal encodes h as 14 little-endian bytes.
func (h V2Header) Marshal() [V2HeaderLen]byte {
	var b [V2HeaderLen]byte
	binary.LittleEndian.PutUint16(b[0:2], h.Magic)
	b[2] = h.Version
	b[3] = h.Flags
	binary.LittleEndian.PutUint32(b[4:8], h.Seq)
	binary.LittleEndian.PutUint32(b[8:12], h.Timestamp)
	binary.LittleEndian.PutUint16(b[12:14], h.PayloadLen)
	return b
}

// ParseV2Header decodes the 14-byte AudioDrop v2 media header. It checks
// structural validity (magic, version, Opus flag) but not the payload length
// against the actual payload; use ValidateRelayMediaBody for that.
func ParseV2Header(b []byte) (V2Header, error) {
	if len(b) < V2HeaderLen {
		return V2Header{}, ErrMediaTooShort
	}
	h := V2Header{
		Magic:      binary.LittleEndian.Uint16(b[0:2]),
		Version:    b[2],
		Flags:      b[3],
		Seq:        binary.LittleEndian.Uint32(b[4:8]),
		Timestamp:  binary.LittleEndian.Uint32(b[8:12]),
		PayloadLen: binary.LittleEndian.Uint16(b[12:14]),
	}
	if h.Magic != V2Magic {
		return h, fmt.Errorf("%w: 0x%04X", ErrBadMagic, h.Magic)
	}
	if h.Version != V2Version {
		return h, fmt.Errorf("%w: %d", ErrBadVersion, h.Version)
	}
	if h.Flags&V2FlagOpus == 0 {
		return h, ErrNotOpus
	}
	return h, nil
}

// Opus reports whether the Opus flag bit is set.
func (h V2Header) Opus() bool { return h.Flags&V2FlagOpus != 0 }

// MediaInfo is a validated MEDIA frame body: u16le stream_id | 14-byte v2
// header | Opus payload.
type MediaInfo struct {
	StreamID uint16
	Header   V2Header
	Payload  []byte
}

// MediaHeaderLen is the fixed prefix before the Opus payload:
// 2-byte stream id + 14-byte v2 header.
const MediaHeaderLen = 2 + V2HeaderLen

// ValidateRelayMediaBody validates a MEDIA frame body according to the relay
// contract. body must already exclude the frame type byte and must be at most
// 1499 bytes (so the complete frame is at most 1500 bytes).
func ValidateRelayMediaBody(body []byte) (MediaInfo, error) {
	if len(body)+1 > MaxMediaFrameBytes {
		return MediaInfo{}, ErrMediaTooLong
	}
	if len(body) < MediaHeaderLen+1 {
		return MediaInfo{}, ErrMediaTooShort
	}
	hdr, err := ParseV2Header(body[2:MediaHeaderLen])
	if err != nil {
		return MediaInfo{}, err
	}
	payload := body[MediaHeaderLen:]
	if len(payload) > MaxOpusPayload {
		return MediaInfo{}, fmt.Errorf("%w: %d > %d", ErrPayloadSize, len(payload), MaxOpusPayload)
	}
	if int(hdr.PayloadLen) != len(payload) {
		return MediaInfo{}, fmt.Errorf("%w: header %d, actual %d", ErrBadPayloadLength, hdr.PayloadLen, len(payload))
	}
	if hdr.PayloadLen == 0 {
		return MediaInfo{}, fmt.Errorf("%w: empty payload", ErrPayloadSize)
	}
	return MediaInfo{
		StreamID: binary.LittleEndian.Uint16(body[0:2]),
		Header:   hdr,
		Payload:  payload,
	}, nil
}

// BuildMediaBody assembles a MEDIA body from its parts.
func BuildMediaBody(streamID uint16, header [V2HeaderLen]byte, payload []byte) []byte {
	body := make([]byte, MediaHeaderLen+len(payload))
	binary.LittleEndian.PutUint16(body[0:2], streamID)
	copy(body[2:MediaHeaderLen], header[:])
	copy(body[MediaHeaderLen:], payload)
	return body
}
