// Package oggopus writes Ogg Opus (.opus) files containing already encoded
// Opus packets (RFC 3533 Ogg container + RFC 7845 Opus encapsulation). Packets
// are never re-encoded: the relay agent simply stores the raw Opus payloads
// it receives from the AudioDrop Relay.
package oggopus

import (
	"encoding/binary"
	"errors"
	"fmt"
	"io"
)

const (
	// DefaultVendor is written into the OpusTags comment header.
	DefaultVendor = "AudioDrop Relay agent"

	// maxPageSegments is the maximum number of lacing values in one Ogg page.
	maxPageSegments = 255
	// maxPageDataBytes flushes a page once it carries roughly this much data.
	maxPageDataBytes = 4096
	// maxPageDuration flushes a page once it covers this many samples (1 s).
	maxPageDuration = 48000

	pageHeaderSize = 27
)

// Ogg page header types.
const (
	flagContinued = 0x01
	flagBOS       = 0x02
	flagEOS       = 0x04
)

// Options configures a Writer.
type Options struct {
	// Channels is 1 or 2.
	Channels int
	// Serial is the Ogg bitstream serial number (pick a random one per file).
	Serial uint32
	// FrameSamples is the number of 48 kHz samples per channel in every audio
	// packet: 480 for 10 ms frames, 960 for 20 ms frames. Default 480.
	FrameSamples int
	// PreSkip is written into OpusHead (default 0).
	PreSkip uint16
	// Vendor is written into OpusTags (default DefaultVendor).
	Vendor string
}

// Writer emits Ogg Opus pages to an io.Writer. It is not safe for concurrent
// use; the first error is sticky and returned by later calls.
type Writer struct {
	w            io.Writer
	serial       uint32
	channels     int
	frameSamples int
	seq          uint32
	granule      uint64 // total 48 kHz samples of all packets written so far

	// pending audio page
	segs   []byte
	data   []byte
	pageNS int // samples covered by packets currently buffered on the page
	err    error
	closed bool
}

// NewWriter writes the OpusHead (BOS) and OpusTags pages and returns a Writer
// ready for WritePacket.
func NewWriter(w io.Writer, opts Options) (*Writer, error) {
	if w == nil {
		return nil, errors.New("oggopus: nil writer")
	}
	if opts.Channels != 1 && opts.Channels != 2 {
		return nil, fmt.Errorf("oggopus: channels must be 1 or 2, got %d", opts.Channels)
	}
	if opts.FrameSamples == 0 {
		opts.FrameSamples = 480
	}
	if opts.FrameSamples != 480 && opts.FrameSamples != 960 {
		return nil, fmt.Errorf("oggopus: FrameSamples must be 480 or 960, got %d", opts.FrameSamples)
	}
	if opts.Vendor == "" {
		opts.Vendor = DefaultVendor
	}
	if len(opts.Vendor) > 0xFFFF {
		return nil, errors.New("oggopus: vendor string too long")
	}
	ow := &Writer{
		w:            w,
		serial:       opts.Serial,
		channels:     opts.Channels,
		frameSamples: opts.FrameSamples,
	}

	head := make([]byte, 19)
	copy(head[0:8], "OpusHead")
	head[8] = 1 // version
	head[9] = byte(opts.Channels)
	binary.LittleEndian.PutUint16(head[10:12], opts.PreSkip)
	binary.LittleEndian.PutUint32(head[12:16], 48000) // original input sample rate
	binary.LittleEndian.PutUint16(head[16:18], 0)     // output gain
	head[18] = 0                                      // channel mapping family 0 (mono/stereo)
	if err := ow.writePage(flagBOS, 0, lacingForPacket(int64(len(head))), head); err != nil {
		return nil, err
	}

	tags := make([]byte, 0, 8+4+len(opts.Vendor)+4)
	tags = append(tags, "OpusTags"...)
	tags = binary.LittleEndian.AppendUint32(tags, uint32(len(opts.Vendor)))
	tags = append(tags, opts.Vendor...)
	tags = binary.LittleEndian.AppendUint32(tags, 0) // no user comments
	if err := ow.writePage(0, 0, lacingForPacket(int64(len(tags))), tags); err != nil {
		return nil, err
	}
	return ow, nil
}

// Serial returns the Ogg bitstream serial number of this writer.
func (w *Writer) Serial() uint32 { return w.serial }

// lacing returns the Ogg lacing values for a single packet of length n.
// Values < 255 terminate a packet; a packet whose length is a multiple of 255
// ends with a 0 lacing value.
func lacingForPacket(n int64) []byte {
	if n < 0 {
		return nil
	}
	var out []byte
	for n >= 255 {
		out = append(out, 255)
		n -= 255
	}
	out = append(out, byte(n))
	return out
}

// WritePacket appends one raw Opus packet. frameSamples are added to the
// granule position. Pages are flushed automatically at packet boundaries when
// they reach the Ogg segment, size or duration limits.
func (w *Writer) WritePacket(packet []byte) error {
	if w.err != nil {
		return w.err
	}
	if w.closed {
		return errors.New("oggopus: write after close")
	}
	if len(packet) == 0 {
		return errors.New("oggopus: empty Opus packet")
	}
	if len(packet) > 65025 {
		return fmt.Errorf("oggopus: Opus packet too large (%d bytes)", len(packet))
	}
	pseg := lacingForPacket(int64(len(packet)))
	needFlush := false
	if w.pageNS > 0 {
		if len(w.segs)+len(pseg) > maxPageSegments ||
			len(w.data)+len(packet) > maxPageDataBytes ||
			w.pageNS+w.frameSamples > maxPageDuration {
			needFlush = true
		}
	}
	if needFlush {
		if err := w.flushAudioPage(0); err != nil {
			return err
		}
	}
	w.segs = append(w.segs, pseg...)
	w.data = append(w.data, packet...)
	w.pageNS += w.frameSamples
	w.granule += uint64(w.frameSamples)
	// Flush eagerly when the page is full so the next packet starts fresh.
	if len(w.segs) >= maxPageSegments {
		if err := w.flushAudioPage(0); err != nil {
			return err
		}
	}
	return nil
}

// Close flushes pending audio packets with the EOS flag. If no audio packets
// are pending an empty EOS page carrying the final granule position is
// written. Close is idempotent.
func (w *Writer) Close() error {
	if w.err != nil {
		return w.err
	}
	if w.closed {
		return nil
	}
	w.closed = true
	if len(w.segs) > 0 {
		return w.flushAudioPage(flagEOS)
	}
	// Empty EOS page marks the end of the logical stream.
	return w.writePage(flagEOS, int64(w.granule), nil, nil)
}

func (w *Writer) flushAudioPage(headerType byte) error {
	if len(w.segs) == 0 && headerType == 0 {
		return nil
	}
	segs := w.segs
	data := w.data
	w.segs = nil
	w.data = nil
	w.pageNS = 0
	return w.writePage(headerType, int64(w.granule), segs, data)
}

func (w *Writer) writePage(headerType byte, granule int64, segs, data []byte) error {
	if w.err != nil {
		return w.err
	}
	if len(segs) > maxPageSegments {
		w.err = errors.New("oggopus: too many segments for one page")
		return w.err
	}
	page := make([]byte, pageHeaderSize+len(segs)+len(data))
	copy(page[0:4], "OggS")
	page[4] = 0 // stream structure version
	page[5] = headerType
	binary.LittleEndian.PutUint64(page[6:14], uint64(granule))
	binary.LittleEndian.PutUint32(page[14:18], w.serial)
	binary.LittleEndian.PutUint32(page[18:22], w.seq)
	// CRC field (22:26) stays zero while computing the checksum.
	page[26] = byte(len(segs))
	copy(page[pageHeaderSize:], segs)
	copy(page[pageHeaderSize+len(segs):], data)
	crc := Checksum(page)
	binary.LittleEndian.PutUint32(page[22:26], crc)
	if _, err := w.w.Write(page); err != nil {
		w.err = err
		return err
	}
	w.seq++
	return nil
}

// crcTable is the Ogg CRC-32 table: polynomial 0x04C11DB7, MSB-first, no
// reflection, initial value 0, no final XOR.
var crcTable [256]uint32

func init() {
	for i := 0; i < 256; i++ {
		r := uint32(i) << 24
		for j := 0; j < 8; j++ {
			if r&0x80000000 != 0 {
				r = (r << 1) ^ 0x04C11DB7
			} else {
				r <<= 1
			}
		}
		crcTable[i] = r
	}
}

// Checksum computes the Ogg page CRC-32 over data. When verifying a page the
// four CRC bytes must be zeroed by the caller (or the page may be passed with
// its checksum field zeroed).
func Checksum(data []byte) uint32 {
	var crc uint32
	for _, b := range data {
		crc = (crc << 8) ^ crcTable[byte(crc>>24)^b]
	}
	return crc
}

// crc32Bitwise is an independent reference implementation used by tests.
func crc32Bitwise(data []byte) uint32 {
	var crc uint32
	for _, b := range data {
		crc ^= uint32(b) << 24
		for i := 0; i < 8; i++ {
			if crc&0x80000000 != 0 {
				crc = (crc << 1) ^ 0x04C11DB7
			} else {
				crc <<= 1
			}
		}
	}
	return crc
}
