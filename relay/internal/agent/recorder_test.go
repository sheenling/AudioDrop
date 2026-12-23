package agent

import (
	"bytes"
	"encoding/binary"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"

	"github.com/sheenling/AudioDrop/relay/internal/pb"
)

type testOggPage struct {
	headerType byte
	granule    int64
	serial     uint32
	seq        uint32
	segs       []byte
	data       []byte
}

// parseOggFile parses every page of an Ogg file and verifies page CRCs using
// an independent bitwise CRC implementation.
func parseOggFile(t *testing.T, path string) []testOggPage {
	t.Helper()
	b, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read ogg file: %v", err)
	}
	if len(b) == 0 {
		t.Fatalf("%s is empty", path)
	}
	var pages []testOggPage
	for len(b) > 0 {
		if len(b) < 27 || string(b[0:4]) != "OggS" {
			t.Fatalf("bad ogg page header at offset in %s", path)
		}
		if b[4] != 0 {
			t.Fatalf("ogg version = %d", b[4])
		}
		nseg := int(b[26])
		if len(b) < 27+nseg {
			t.Fatal("truncated ogg segment table")
		}
		segs := append([]byte(nil), b[27:27+nseg]...)
		dataLen := 0
		for _, s := range segs {
			dataLen += int(s)
		}
		total := 27 + nseg + dataLen
		if len(b) < total {
			t.Fatal("truncated ogg page")
		}
		raw := append([]byte(nil), b[:total]...)
		stored := binary.LittleEndian.Uint32(raw[22:26])
		raw[22], raw[23], raw[24], raw[25] = 0, 0, 0, 0
		// Independent bitwise Ogg CRC.
		var crc uint32
		for _, by := range raw {
			crc ^= uint32(by) << 24
			for i := 0; i < 8; i++ {
				if crc&0x80000000 != 0 {
					crc = (crc << 1) ^ 0x04C11DB7
				} else {
					crc <<= 1
				}
			}
		}
		if crc != stored {
			t.Fatalf("ogg CRC mismatch: stored %08X computed %08X", stored, crc)
		}
		pages = append(pages, testOggPage{
			headerType: raw[5],
			granule:    int64(binary.LittleEndian.Uint64(raw[6:14])),
			serial:     binary.LittleEndian.Uint32(raw[14:18]),
			seq:        binary.LittleEndian.Uint32(raw[18:22]),
			segs:       segs,
			data:       append([]byte(nil), raw[27+nseg:total]...),
		})
		b = b[total:]
	}
	return pages
}

// oggPackets reassembles all packets (headers and audio) from pages.
func oggPackets(t *testing.T, pages []testOggPage) [][]byte {
	t.Helper()
	var out [][]byte
	for _, p := range pages {
		if p.headerType&0x01 != 0 {
			t.Fatal("unexpected continued page from recorder writer")
		}
		var cur []byte
		off := 0
		for _, s := range p.segs {
			cur = append(cur, p.data[off:off+int(s)]...)
			off += int(s)
			if s < 255 {
				out = append(out, cur)
				cur = nil
			}
		}
		if len(cur) != 0 {
			t.Fatal("page ends with unterminated packet")
		}
	}
	return out
}

func discardLogger() *slog.Logger {
	return slog.New(slog.NewTextHandler(io.Discard, nil))
}

func TestRecorderWritesOggOpusFile(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "recordings", "nested")
	rec, err := NewRecorder(dir, discardLogger())
	if err != nil {
		t.Fatalf("NewRecorder: %v", err)
	}
	if runtime.GOOS == "linux" {
		st, err := os.Stat(dir)
		if err != nil {
			t.Fatal(err)
		}
		if st.Mode().Perm() != 0o700 {
			t.Fatalf("recordings dir perm = %o, want 0700", st.Mode().Perm())
		}
	}
	info := &pb.StreamInfo{StreamId: 5, Identity: "speaker", Label: "mic", Channels: 2, FrameMs: 10}
	path, err := rec.Start(info)
	if err != nil {
		t.Fatalf("Start: %v", err)
	}
	if filepath.Dir(path) != dir || !strings.HasSuffix(path, ".opus") {
		t.Fatalf("unexpected path %q", path)
	}
	if !strings.Contains(filepath.Base(path), "speaker") || !strings.Contains(filepath.Base(path), "mic") || !strings.Contains(filepath.Base(path), "s5") {
		t.Fatalf("file name lacks identity/label/stream: %q", filepath.Base(path))
	}
	// Starting the same stream id again returns the same path.
	if p2, err := rec.Start(info); err != nil || p2 != path {
		t.Fatalf("duplicate Start = %q, %v; want %q", p2, err, path)
	}
	if rec.Active() != 1 {
		t.Fatalf("Active = %d, want 1", rec.Active())
	}

	const n = 50
	var sent [][]byte
	for i := 0; i < n; i++ {
		pkt := make([]byte, 25+i%10)
		pkt[0] = 0xF8
		pkt[1] = byte(i)
		pkt[2] = byte(i >> 8)
		for j := 3; j < len(pkt); j++ {
			pkt[j] = byte(i*7 + j)
		}
		sent = append(sent, pkt)
		rec.Write(5, pkt)
	}
	rec.Stop(5)
	if rec.Active() != 0 {
		t.Fatalf("Active after Stop = %d", rec.Active())
	}
	rec.Stop(5)  // idempotent
	rec.Stop(99) // unknown id ignored

	pages := parseOggFile(t, path)
	if len(pages) < 3 {
		t.Fatalf("pages = %d, want >= 3", len(pages))
	}
	if pages[0].headerType != 0x02 || pages[0].granule != 0 || pages[0].seq != 0 {
		t.Fatalf("OpusHead page header = %+v", pages[0])
	}
	head := pages[0].data
	if len(head) != 19 || string(head[0:8]) != "OpusHead" || head[8] != 1 || head[9] != 2 || binary.LittleEndian.Uint32(head[12:16]) != 48000 {
		t.Fatalf("OpusHead = % x", head)
	}
	if pages[1].seq != 1 || len(pages[1].data) < 16 || string(pages[1].data[0:8]) != "OpusTags" {
		t.Fatalf("OpusTags page invalid: %+v", pages[1])
	}
	last := pages[len(pages)-1]
	if last.headerType&0x04 == 0 {
		t.Fatalf("last page headerType=%02X lacks EOS", last.headerType)
	}
	all := oggPackets(t, pages)
	if len(all) != 2+n {
		t.Fatalf("total packets = %d, want %d", len(all), 2+n)
	}
	for i := 0; i < n; i++ {
		if !bytes.Equal(all[2+i], sent[i]) {
			t.Fatalf("audio packet %d mismatch", i)
		}
	}
	// Granule of the last page = 50 packets * 480 samples = 24000.
	if last.granule != n*480 {
		t.Fatalf("final granule = %d, want %d", last.granule, n*480)
	}
	for i, p := range pages {
		if p.seq != uint32(i) {
			t.Fatalf("page %d seq = %d", i, p.seq)
		}
		if p.serial != pages[0].serial {
			t.Fatalf("page %d serial differs", i)
		}
	}
	if runtime.GOOS == "linux" {
		if st, err := os.Stat(path); err != nil || st.Mode().Perm() != 0o600 {
			t.Fatalf("recording file perm = %v (err %v), want 0600", st.Mode().Perm(), err)
		}
	}
}

func TestRecorderUniqueNamesSanitizeAndStopAll(t *testing.T) {
	dir := t.TempDir()
	rec, err := NewRecorder(dir, discardLogger())
	if err != nil {
		t.Fatal(err)
	}
	// Path traversal attempts and odd characters are neutralized.
	evil := &pb.StreamInfo{StreamId: 1, Identity: "../../etc/passwd", Label: "a/b\\c:*?", Channels: 1, FrameMs: 20}
	p1, err := rec.Start(evil)
	if err != nil {
		t.Fatalf("Start evil: %v", err)
	}
	if filepath.Dir(p1) != dir {
		t.Fatalf("path escaped recordings dir: %q", p1)
	}
	if strings.ContainsAny(filepath.Base(p1), `/\`) {
		t.Fatalf("separator in file name: %q", filepath.Base(p1))
	}
	rec.Write(1, []byte{0xF8, 1, 2, 3})
	rec.Stop(1)

	// Same metadata again (same second, same stream id) gets a unique name.
	evil2 := &pb.StreamInfo{StreamId: 1, Identity: "simple", Label: "label", Channels: 1, FrameMs: 20}
	pa, err := rec.Start(evil2)
	if err != nil {
		t.Fatal(err)
	}
	rec.Stop(1)
	pb2, err := rec.Start(evil2)
	if err != nil {
		t.Fatal(err)
	}
	if pa == pb2 {
		t.Fatalf("second recording reused path %q", pa)
	}
	if _, err := os.Stat(pa); err != nil {
		t.Fatalf("first file disappeared: %v", err)
	}
	// StopAll finalizes active recordings (stream 1 here).
	rec.Write(1, []byte{0xF8, 9, 9})
	rec.StopAll()
	if rec.Active() != 0 {
		t.Fatalf("Active after StopAll = %d", rec.Active())
	}

	// FrameMs=20 granule check on a fresh stream id.
	info20 := &pb.StreamInfo{StreamId: 2, Identity: "id", Label: "l", Channels: 1, FrameMs: 20}
	p20, err := rec.Start(info20)
	if err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 7; i++ {
		rec.Write(2, []byte{0xF8, byte(i)})
	}
	rec.Stop(2)
	pages := parseOggFile(t, p20)
	if last := pages[len(pages)-1]; last.granule != 7*960 || last.headerType&0x04 == 0 {
		t.Fatalf("frame_ms=20 final page granule=%d type=%02X, want %d/EOS", last.granule, last.headerType, 7*960)
	}
	// Both files parse and end with EOS.
	for _, p := range []string{pa, pb2} {
		pages := parseOggFile(t, p)
		if pages[len(pages)-1].headerType&0x04 == 0 {
			t.Fatalf("%s missing EOS", p)
		}
	}
	// Empty recording (no packets) still produces a valid EOS file.
	emptyInfo := &pb.StreamInfo{StreamId: 9, Identity: "id", Label: "empty", Channels: 2, FrameMs: 10}
	pe, err := rec.Start(emptyInfo)
	if err != nil {
		t.Fatal(err)
	}
	rec.Stop(9)
	epages := parseOggFile(t, pe)
	if len(epages) != 3 || epages[2].headerType != 0x04 || epages[2].granule != 0 {
		t.Fatalf("empty recording pages = %d, last = %+v", len(epages), epages[len(epages)-1])
	}
	// Writing to an unknown stream is a no-op.
	rec.Write(12345, []byte{1, 2, 3})
}

func TestSanitizeName(t *testing.T) {
	cases := map[string]string{
		"simple":                "simple",
		"a b/c":                 "a_b_c",
		"../../etc/passwd":      ".._.._etc_passwd",
		"":                      "fallback",
		"***":                   "fallback",
		"éàü":                   "fallback", // non-ASCII becomes '_' and is stripped
		strings.Repeat("x", 50): strings.Repeat("x", 32),
	}
	for in, want := range cases {
		if got := sanitizeName(in, "fallback"); got != want {
			t.Errorf("sanitizeName(%q) = %q, want %q", in, got, want)
		}
	}
}
