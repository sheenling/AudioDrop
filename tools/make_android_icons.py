"""Generate the Android launcher bitmaps (legacy, API 23-25) from the same mark as the Windows icon.

Adaptive icons (API 26+) use res/mipmap-anydpi-v26/ic_launcher.xml with a vector foreground and the
indigo background colour (#3E63DD), so only the legacy PNGs are produced here.

    python tools/make_android_icons.py
"""

import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from make_icon import render  # noqa: E402

SIZES = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}


def write_png(path, size, round_mask):
    rows = render(size)
    try:
        from PIL import Image
    except ImportError:
        raise SystemExit("Pillow is required: pip install pillow")
    img = Image.new("RGBA", (size, size))
    px = img.load()
    for y in range(size):
        for x in range(size):
            px[x, y] = rows[y][x]
    if round_mask:
        mask = Image.new("L", (size, size), 0)
        mpx = mask.load()
        c = (size - 1) / 2.0
        r = size / 2.0
        for y in range(size):
            for x in range(size):
                dx, dy = x - c, y - c
                d = (dx * dx + dy * dy) ** 0.5
                mpx[x, y] = max(0, min(255, int((r - d) * 255)))
        img.putalpha(mask)
    img.save(path)


def main():
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    res = os.path.join(root, "android", "app", "src", "main", "res")
    for bucket, size in SIZES.items():
        out_dir = os.path.join(res, "mipmap-" + bucket)
        os.makedirs(out_dir, exist_ok=True)
        write_png(os.path.join(out_dir, "ic_launcher.png"), size, False)
        write_png(os.path.join(out_dir, "ic_launcher_round.png"), size, True)
        print("wrote", out_dir, size)


if __name__ == "__main__":
    main()
