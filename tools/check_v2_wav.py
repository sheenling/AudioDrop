"""Optional v2 capture checker: reads a raw capture of UDP payloads (length-prefixed records)
and verifies that every record is a valid 14-byte-header PCM v2 frame with continuous seq/ts.
Usage: python tools/check_v2_wav.py capture.bin
"""

import struct
import sys


def main():
    path = sys.argv[1]
    data = open(path, "rb").read()
    pos = 0
    frames = 0
    last_seq = None
    last_ts = None
    frame_frames = None
    errors = []
    while pos + 2 <= len(data):
        ln = struct.unpack_from("<H", data, pos)[0]
        pos += 2
        rec = data[pos:pos + ln]
        pos += ln
        if len(rec) < 14:
            errors.append("short record")
            continue
        magic, ver, flags, seq, ts, plen = struct.unpack_from("<HBBIIH", rec, 0)
        if magic != 0x4441 or ver != 2 or plen > 1440 or 14 + plen > len(rec):
            errors.append(f"bad frame header at frame {frames}")
            continue
        if last_seq is not None and seq != (last_seq + 1) & 0xFFFFFFFF:
            errors.append(f"seq jump {last_seq}->{seq} at frame {frames}")
        if last_ts is not None and frame_frames is not None and ts != (last_ts + frame_frames) & 0xFFFFFFFF:
            errors.append(f"ts jump at frame {frames}")
        if frame_frames is None and plen:
            frame_frames = plen // 4
        last_seq, last_ts = seq, ts
        frames += 1
    print(f"frames={frames} errors={len(errors)}")
    for e in errors[:20]:
        print(" ", e)
    return 0 if frames > 0 and not errors else 1


if __name__ == "__main__":
    sys.exit(main())
