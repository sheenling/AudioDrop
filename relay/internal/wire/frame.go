// Package wire implements the AudioDrop Relay v1 (ARP/1) framing layer: the
// length-prefixed outer frame and the 14-byte AudioDrop v2 media header
// carried inside MEDIA frames.
package wire

import (
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"strings"
)

// Framing limits. A frame is u32le len | u8 type | body[len-1]; len counts the
// type byte plus the body and must be in [1, MaxFrameBytes]. MEDIA frames are
// further limited to MaxMediaFrameBytes.
const (
	MaxFrameBytes      = 16384
	MaxMediaFrameBytes = 1500
	MaxOpusPayload     = 1440

	headerLen = 4
)

// Frame type bytes (see protos/relay.proto).
const (
	TypeAuth          byte = 0x01
	TypeWelcome       byte = 0x02
	TypePublishReq    byte = 0x03
	TypePublishResult byte = 0x04 // PUBLISH_OK / PUBLISH_ERR
	TypeSubscribe     byte = 0x05
	TypeStreamEvent   byte = 0x06
	TypePing          byte = 0x07
	TypePong          byte = 0x08
	TypeError         byte = 0x09
	TypeUnpublish     byte = 0x0A
	TypeMedia         byte = 0x10
)

// Framing errors returned by ReadFrame. Network errors (including timeouts)
// are returned unwrapped.
var (
	ErrLengthZero    = errors.New("wire: frame length is zero")
	ErrFrameTooLarge = errors.New("wire: frame length exceeds limit")
)

// Frame is a complete decoded wire frame. Raw holds the exact bytes on the
// wire (length prefix included), so it can be forwarded without re-encoding.
type Frame struct {
	Type byte
	Body []byte
	Raw  []byte
}

// TypeName returns a short human readable name for a frame type byte.
func TypeName(t byte) string {
	switch t {
	case TypeAuth:
		return "AUTH"
	case TypeWelcome:
		return "WELCOME"
	case TypePublishReq:
		return "PUBLISH_REQ"
	case TypePublishResult:
		return "PUBLISH_RESULT"
	case TypeSubscribe:
		return "SUBSCRIBE"
	case TypeStreamEvent:
		return "STREAM_EVENT"
	case TypePing:
		return "PING"
	case TypePong:
		return "PONG"
	case TypeError:
		return "ERROR"
	case TypeUnpublish:
		return "UNPUBLISH"
	case TypeMedia:
		return "MEDIA"
	default:
		return fmt.Sprintf("UNKNOWN(0x%02X)", t)
	}
}

// BuildFrame encodes one frame: u32le len | type | body where len = 1+len(body).
func BuildFrame(typ byte, body []byte) []byte {
	buf := make([]byte, headerLen+1+len(body))
	binary.LittleEndian.PutUint32(buf[0:4], uint32(1+len(body)))
	buf[4] = typ
	copy(buf[5:], body)
	return buf
}

// ReadFrame reads one frame from r. maxLen is the maximum accepted value of
// the u32le length field (normally MaxFrameBytes; the auth phase uses the
// same limit).
//
// If the length field is zero ErrLengthZero is returned; if it exceeds maxLen
// ErrFrameTooLarge is returned. In both cases no body bytes are consumed and
// the connection should be closed. Other errors come from the underlying
// reader (EOF, timeouts, ...).
func ReadFrame(r io.Reader, maxLen uint32) (Frame, error) {
	var hdr [headerLen]byte
	if _, err := io.ReadFull(r, hdr[:]); err != nil {
		return Frame{}, err
	}
	length := binary.LittleEndian.Uint32(hdr[:])
	if length == 0 {
		return Frame{}, ErrLengthZero
	}
	if length > maxLen {
		return Frame{}, ErrFrameTooLarge
	}
	raw := make([]byte, headerLen+int(length))
	copy(raw[:headerLen], hdr[:])
	if _, err := io.ReadFull(r, raw[headerLen:]); err != nil {
		if errors.Is(err, io.EOF) {
			err = io.ErrUnexpectedEOF
		}
		return Frame{}, err
	}
	return Frame{
		Type: raw[headerLen],
		Body: raw[headerLen+1:],
		Raw:  raw,
	}, nil
}

// IsTimeout reports whether err looks like a network timeout / deadline
// exceeded error.
func IsTimeout(err error) bool {
	if err == nil {
		return false
	}
	if errors.Is(err, io.ErrNoProgress) {
		return false
	}
	type timeout interface{ Timeout() bool }
	var te timeout
	if errors.As(err, &te) {
		return te.Timeout()
	}
	// Some wrappers expose the text only.
	return strings.Contains(err.Error(), "i/o timeout")
}
