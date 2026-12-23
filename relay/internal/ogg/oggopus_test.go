package oggopus

import (
	"bytes"
	"encoding/binary"
	"errors"
	"testing"
)

type page struct {
	headerType byte
	granule    int64
	serial     uint32
	seq        uint32
	segs       []byte
	data       []byte
	raw        []byte
}

// parsePages is a minimal independent Ogg page parser used by tests. It
// verifies the CRC of every page.
func parsePages(t *testing.T, b []byte) []page {
	t.Helper()
	var pages []page
	for len(b) > 0 {
		if len(b) < pageHeaderSize {
			t.Fatalf("truncated page header: %d bytes left", len(b))
		}
		if string(b[0:4]) != "OggS" {
			t.Fatalf("bad capture pattern %q", b[0:4])
		}
		if b[4] != 0 {
			t.Fatalf("version = %d, want 0", b[4])
		}
		nseg := int(b[26])
		hdr := pageHeaderSize + nseg
		if len(b) < hdr {
			t.Fatalf("truncated segment table")
		}
		segs := append([]byte(nil), b[27:hdr]...)
		dataLen := 0
		for _, s := range segs {
			dataLen += int(s)
		}
		total := hdr + dataLen
		if len(b) < total {
			t.Fatalf("truncated page body: need %d, have %d", total, len(b))
		}
		raw := append([]byte(nil), b[:total]...)
		// Verify CRC: zero the checksum field, recompute.
		wantCRC := binary.LittleEndian.Uint32(raw[22:26])
		for i := 22; i < 26; i++ {
			raw[i] = 0
		}
		if got := Checksum(raw); got != wantCRC {
			t.Fatalf("page %d CRC mismatch: stored %08X, computed %08X", binary.LittleEndian.Uint32(raw[18:22]), wantCRC, got)
		}
		pages = append(pages, page{
			headerType: raw[5],
			granule:    int64(binary.LittleEndian.Uint64(raw[6:14])),
			serial:     binary.LittleEndian.Uint32(raw[14:18]),
			seq:        binary.LittleEndian.Uint32(raw[18:22]),
			segs:       segs,
			data:       append([]byte(nil), raw[hdr:total]...),
			raw:        append([]byte(nil), raw[:total]...),
		})
		b = b[total:]
	}
	return pages
}

// packetsFromPages reassembles packets from lacing values. It returns the
// packets and, per page, the number of completed packets (to verify granule).
func packetsFromPages(t *testing.T, pages []page) ([][]byte, []int) {
	t.Helper()
	var packets [][]byte
	var completed []int
	for _, p := range pages {
		if p.headerType&flagContinued != 0 {
			t.Fatal("writer must never emit continued pages")
		}
		var cur []byte
		n := 0
		off := 0
		for _, s := range p.segs {
			cur = append(cur, p.data[off:off+int(s)]...)
			off += int(s)
			if s < 255 {
				packets = append(packets, cur)
				cur = nil
				n++
			}
		}
		if len(cur) != 0 {
			t.Fatalf("page %d ends with an unterminated packet", p.seq)
		}
		completed = append(completed, n)
	}
	return packets, completed
}

func TestChecksumMatchesBitwiseReference(t *testing.T) {
	if got, want := Checksum([]byte("123456789")), crc32Bitwise([]byte("123456789")); got != want {
		t.Fatalf("table CRC %08X != bitwise %08X", got, want)
	}
	data := make([]byte, 1000)
	for i := range data {
		data[i] = byte(i*31 + 7)
	}
	if got, want := Checksum(data), crc32Bitwise(data); got != want {
		t.Fatalf("table CRC %08X != bitwise %08X", got, want)
	}
	if Checksum(nil) != 0 {
		t.Fatal("CRC of empty input must be 0")
	}
}

func TestLacingValues(t *testing.T) {
	cases := []struct {
		n    int64
		want []byte
	}{
		{0, []byte{0}},
		{1, []byte{1}},
		{254, []byte{254}},
		{255, []byte{255, 0}},
		{256, []byte{255, 1}},
		{510, []byte{255, 255, 0}},
		{1440, []byte{255, 255, 255, 255, 255, 165}},
	}
	for _, c := range cases {
		got := lacingForPacket(c.n)
		if !bytes.Equal(got, c.want) {
			t.Errorf("lacing(%d) = %v, want %v", c.n, got, c.want)
		}
	}
}

func TestWriterHeadersAndPackets(t *testing.T) {
	var buf bytes.Buffer
	w, err := NewWriter(&buf, Options{Channels: 2, Serial: 0x1234ABCD, FrameSamples: 480})
	if err != nil {
		t.Fatalf("NewWriter: %v", err)
	}
	// Nothing written yet except the two header pages.
	pre := parsePages(t, buf.Bytes())
	if len(pre) != 2 {
		t.Fatalf("expected 2 header pages, got %d", len(pre))
	}
	head := pre[0]
	if head.headerType != flagBOS || head.granule != 0 || head.seq != 0 || head.serial != 0x1234ABCD {
		t.Fatalf("OpusHead page header = %+v", head)
	}
	if len(head.segs) != 1 || head.segs[0] != 19 || len(head.data) != 19 {
		t.Fatalf("OpusHead page layout: segs=%v len(data)=%d", head.segs, len(head.data))
	}
	if string(head.data[0:8]) != "OpusHead" || head.data[8] != 1 || head.data[9] != 2 {
		t.Fatalf("OpusHead = % x", head.data)
	}
	if binary.LittleEndian.Uint16(head.data[10:12]) != 0 || binary.LittleEndian.Uint32(head.data[12:16]) != 48000 ||
		binary.LittleEndian.Uint16(head.data[16:18]) != 0 || head.data[18] != 0 {
		t.Fatalf("OpusHead fields = % x", head.data)
	}
	tags := pre[1]
	if tags.headerType != 0 || tags.granule != 0 || tags.seq != 1 {
		t.Fatalf("OpusTags page header = %+v", tags)
	}
	if string(tags.data[0:8]) != "OpusTags" {
		t.Fatalf("OpusTags magic = %q", tags.data[0:8])
	}
	vlen := binary.LittleEndian.Uint32(tags.data[8:12])
	if string(tags.data[12:12+vlen]) != DefaultVendor {
		t.Fatalf("vendor = %q", tags.data[12:12+vlen])
	}
	if binary.LittleEndian.Uint32(tags.data[12+vlen:16+vlen]) != 0 {
		t.Fatal("user comment count must be 0")
	}

	// Write a mix of packet sizes including 255/510/1440 bytes.
	packets := [][]byte{
		bytes.Repeat([]byte{0x01}, 10),
		bytes.Repeat([]byte{0x02}, 255),
		bytes.Repeat([]byte{0x03}, 510),
		bytes.Repeat([]byte{0x04}, 1440),
		{0x05},
	}
	for i, p := range packets {
		// Mutate the source slice afterwards: the writer must have copied it.
		cp := append([]byte(nil), p...)
		if err := w.WritePacket(cp); err != nil {
			t.Fatalf("WritePacket %d: %v", i, err)
		}
		for j := range cp {
			cp[j] = 0xFF
		}
	}
	if err := w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	if err := w.Close(); err != nil {
		t.Fatalf("second Close: %v", err)
	}
	if err := w.WritePacket([]byte{1}); err == nil {
		t.Fatal("WritePacket after Close must fail")
	}

	pages := parsePages(t, buf.Bytes())
	if len(pages) < 3 { // 2 header pages + audio page(s) with EOS
		t.Fatalf("expected >= 3 pages, got %d", len(pages))
	}
	for i, p := range pages {
		if p.seq != uint32(i) {
			t.Fatalf("page %d has sequence %d", i, p.seq)
		}
		if p.serial != 0x1234ABCD {
			t.Fatalf("page %d serial = %08X", i, p.serial)
		}
	}
	// Last page must carry EOS.
	if last := pages[len(pages)-1]; last.headerType&flagEOS == 0 {
		t.Fatalf("last page headerType=%02X, missing EOS", last.headerType)
	}
	// Reassemble audio packets (skip the two header pages).
	got, completed := packetsFromPages(t, pages[2:])
	if len(got) != len(packets) {
		t.Fatalf("reassembled %d packets, want %d", len(got), len(packets))
	}
	for i := range packets {
		if !bytes.Equal(got[i], packets[i]) {
			t.Fatalf("packet %d mismatch: got %d bytes want %d", i, len(got[i]), len(packets[i]))
		}
	}
	// Granule positions grow by 480 per completed packet; the final page's
	// granule equals total samples.
	total := int64(0)
	for i, p := range pages[2:] {
		total += int64(completed[i]) * 480
		if p.granule != total {
			t.Fatalf("audio page %d granule = %d, want %d", i, p.granule, total)
		}
		if i > 0 && pages[2+i-1].granule > p.granule {
			t.Fatalf("granule decreased at page %d", i)
		}
	}
	if total != int64(len(packets))*480 || pages[len(pages)-1].granule != total {
		t.Fatalf("final granule = %d, want %d", pages[len(pages)-1].granule, total)
	}
}

func TestWriterLargeStreamPaging(t *testing.T) {
	var buf bytes.Buffer
	const n = 1300                                                                // 13 s of 10 ms frames → spans multiple pages
	w, err := NewWriter(&buf, Options{Channels: 1, Serial: 7, FrameSamples: 960}) // 20 ms
	if err != nil {
		t.Fatal(err)
	}
	orig := make([][]byte, n)
	for i := 0; i < n; i++ {
		p := make([]byte, 100+i%50)
		p[0] = byte(i)
		p[len(p)-1] = byte(i >> 8)
		orig[i] = p
		if err := w.WritePacket(p); err != nil {
			t.Fatalf("packet %d: %v", i, err)
		}
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	pages := parsePages(t, buf.Bytes())
	audio := pages[2:]
	if len(audio) < 10 {
		t.Fatalf("expected many audio pages for %d packets, got %d", n, len(audio))
	}
	got, completed := packetsFromPages(t, audio)
	if len(got) != n {
		t.Fatalf("got %d packets, want %d", len(got), n)
	}
	for i := range orig {
		if !bytes.Equal(got[i], orig[i]) {
			t.Fatalf("packet %d corrupted", i)
		}
	}
	var total int64
	for i, p := range audio {
		if len(p.segs) > maxPageSegments {
			t.Fatalf("page %d has %d segments", i, len(p.segs))
		}
		// The writer flushes a page once it covers about one second of audio.
		if d := int64(completed[i]) * 960; d > maxPageDuration+960 {
			t.Fatalf("page %d covers too much audio: %d samples", i, d)
		}
		total += int64(completed[i]) * 960
		if p.granule != total {
			t.Fatalf("page %d granule %d != %d", i, p.granule, total)
		}
	}
	if audio[len(audio)-1].granule != int64(n)*960 {
		t.Fatalf("final granule = %d, want %d", audio[len(audio)-1].granule, n*960)
	}
	if audio[len(audio)-1].headerType&flagEOS == 0 {
		t.Fatal("final audio page missing EOS")
	}
}

func TestWriterCloseWithoutPackets(t *testing.T) {
	var buf bytes.Buffer
	w, err := NewWriter(&buf, Options{Channels: 1, Serial: 99})
	if err != nil {
		t.Fatal(err)
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	pages := parsePages(t, buf.Bytes())
	if len(pages) != 3 {
		t.Fatalf("pages = %d, want 3 (head, tags, empty EOS)", len(pages))
	}
	eos := pages[2]
	if eos.headerType != flagEOS || eos.granule != 0 || len(eos.segs) != 0 || len(eos.data) != 0 || eos.seq != 2 {
		t.Fatalf("empty EOS page = %+v", eos)
	}
}

func TestWriterPacketExactlyFillingSegments(t *testing.T) {
	// A page holds at most 255 lacing values. A 1440-byte packet needs 6
	// (255*5+165); 42 such packets = 252 lacing values, the 43rd would need
	// 258 so it must start a new page.
	var buf bytes.Buffer
	w, err := NewWriter(&buf, Options{Channels: 2, Serial: 5, FrameSamples: 480})
	if err != nil {
		t.Fatal(err)
	}
	pkt := bytes.Repeat([]byte{0xAA}, 1440)
	for i := 0; i < 50; i++ {
		if err := w.WritePacket(pkt); err != nil {
			t.Fatal(err)
		}
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	pages := parsePages(t, buf.Bytes())
	audio := pages[2:]
	if len(audio) < 2 {
		t.Fatalf("expected at least 2 audio pages, got %d", len(audio))
	}
	for i, p := range audio {
		if len(p.segs) > maxPageSegments {
			t.Fatalf("page %d has %d segments (>255)", i, len(p.segs))
		}
	}
	got, _ := packetsFromPages(t, audio)
	if len(got) != 50 {
		t.Fatalf("got %d packets, want 50", len(got))
	}
	for i, p := range got {
		if len(p) != 1440 {
			t.Fatalf("packet %d len = %d", i, len(p))
		}
	}
}

type failWriter struct{ after int }

func (f *failWriter) Write(p []byte) (int, error) {
	if f.after <= 0 {
		return 0, errors.New("boom")
	}
	f.after--
	return len(p), nil
}

func TestWriterStickyError(t *testing.T) {
	// OpusHead page succeeds, OpusTags write fails inside NewWriter.
	if _, err := NewWriter(&failWriter{after: 1}, Options{Channels: 1}); err == nil {
		t.Fatal("expected error when the OpusTags page cannot be written")
	}
	// Both header pages succeed, the audio EOS page fails at Close.
	fw := &failWriter{after: 2}
	w, err := NewWriter(fw, Options{Channels: 1})
	if err != nil {
		t.Fatal(err)
	}
	if err := w.WritePacket([]byte{1, 2, 3}); err != nil {
		t.Fatalf("buffering a packet must not write yet: %v", err)
	}
	if err := w.Close(); err == nil {
		t.Fatal("expected EOS flush error")
	}
	if err := w.Close(); err == nil {
		t.Fatal("sticky error must persist across Close")
	}
	if err := w.WritePacket([]byte{4}); err == nil {
		t.Fatal("sticky error must persist across WritePacket")
	}
}

func TestNewWriterValidation(t *testing.T) {
	var buf bytes.Buffer
	if _, err := NewWriter(nil, Options{Channels: 1}); err == nil {
		t.Error("nil writer must fail")
	}
	if _, err := NewWriter(&buf, Options{Channels: 3}); err == nil {
		t.Error("channels=3 must fail")
	}
	if _, err := NewWriter(&buf, Options{Channels: 1, FrameSamples: 123}); err == nil {
		t.Error("bad FrameSamples must fail")
	}
}
