"""Generate desktop/app/app.ico (the AudioDrop mark) without any image library.

The icon is the teal rounded square with three waveform bars, baked into a multi-size .ico so
Explorer, the taskbar and the title bar all get a native-size bitmap.

    python tools/make_icon.py

Writes classic 32-bit BMP entries (XOR bitmap + AND mask), which every Windows version accepts.
"""

import os
import struct

SIZES = (16, 20, 24, 32, 40, 48, 64, 128, 256)
# The original indigo mark (#3E63DD). The UI palette moved to a light teal/sky theme, but the icon
# is the product's identity and the user asked for it back, so the two are deliberately independent.
ACCENT = (0x3E, 0x63, 0xDD)
INK = (0xFF, 0xFF, 0xFF)
SUPERSAMPLE = 4


def rounded_box(px, py, cx, cy, hw, hh, r):
    qx = abs(px - cx) - (hw - r)
    qy = abs(py - cy) - (hh - r)
    ox, oy = max(qx, 0.0), max(qy, 0.0)
    return (ox * ox + oy * oy) ** 0.5 + min(max(qx, qy), 0.0) - r


def bar(px, py, x0, y0, x1, y1):
    dx = max(max(x0 - px, px - x1), 0.0)
    dy = max(max(y0 - py, py - y1), 0.0)
    outside = (dx * dx + dy * dy) ** 0.5
    inside = min(max(x0 - px, px - x1), max(y0 - py, py - y1))
    return outside + min(max(inside, -1.0), 0.0)


def render(size):
    """Return size*size RGBA rows, top-down, straight (non-premultiplied) alpha."""
    ss = SUPERSAMPLE
    rows = []
    for y in range(size):
        row = []
        for x in range(size):
            acc = [0.0, 0.0, 0.0, 0.0]
            for sy in range(ss):
                for sx in range(ss):
                    fx = (x + (sx + 0.5) / ss) * 32.0 / size
                    fy = (y + (sy + 0.5) / ss) * 32.0 / size
                    cov = max(0.0, min(1.0, 0.5 - rounded_box(fx, fy, 16.0, 16.0, 15.4, 15.4, 7.4)))
                    if cov <= 0.0:
                        continue
                    ink = 0.0
                    for bx0, by0, bx1, by1 in ((9.0, 12.5, 11.6, 19.5),
                                               (14.7, 8.5, 17.3, 23.5),
                                               (20.4, 13.5, 23.0, 18.5)):
                        ink = max(ink, max(0.0, min(1.0, 0.5 - bar(fx, fy, bx0, by0, bx1, by1))))
                    rgb = [ACCENT[i] * (1.0 - ink) + INK[i] * ink for i in range(3)]
                    acc[0] += rgb[0] * cov
                    acc[1] += rgb[1] * cov
                    acc[2] += rgb[2] * cov
                    acc[3] += cov
            n = ss * ss
            a = acc[3] / n
            if a <= 0.0:
                row.append((0, 0, 0, 0))
            else:
                row.append((round(acc[0] / n), round(acc[1] / n), round(acc[2] / n), round(a * 255)))
        rows.append(row)
    return rows


def bmp_entry(size):
    rows = render(size)
    # XOR bitmap: bottom-up BGRA
    xor = bytearray()
    for y in range(size - 1, -1, -1):
        for (r, g, b, a) in rows[y]:
            xor += bytes((b, g, r, a))
    # AND mask: 1 bit per pixel, rows padded to 4 bytes, all zero (alpha channel decides)
    mask_stride = ((size + 31) // 32) * 4
    and_mask = bytes(mask_stride * size)
    header = struct.pack('<IiiHHIIiiII', 40, size, size * 2, 1, 32, 0, len(xor) + len(and_mask), 0, 0, 0, 0)
    return header + bytes(xor) + and_mask


def main():
    here = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    out_path = os.path.join(here, 'desktop', 'app', 'app.ico')

    images = [(s, bmp_entry(s)) for s in SIZES]
    offset = 6 + 16 * len(images)
    dir_entries = bytearray()
    blob = bytearray()
    for size, data in images:
        dir_entries += struct.pack('<BBBBHHII', 0 if size == 256 else size, 0 if size == 256 else size,
                                   0, 0, 1, 32, len(data), offset + len(blob))
        blob += data

    with open(out_path, 'wb') as f:
        f.write(struct.pack('<HHH', 0, 1, len(images)))
        f.write(dir_entries)
        f.write(blob)
    print('wrote %s (%d bytes, sizes %s)' % (out_path, 6 + len(dir_entries) + len(blob), ','.join(map(str, SIZES))))


if __name__ == '__main__':
    main()
