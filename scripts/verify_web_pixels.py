#!/usr/bin/env python3
"""AC-05-01 browser visual check: fire/smoke pixels and inter-frame RGB distance.

Zero third-party dependencies: decodes 8-bit RGB/RGBA non-interlaced PNG with the
standard library only (zlib + struct), which is what headless Chromium emits.

Usage:
    python scripts/verify_web_pixels.py <frame1.png> <frame2.png> [--json out.json]

Exit codes: 0 = PASS, 1 = FAIL (criteria not met), 2 = input/format error.
"""
import argparse
import json
import math
import struct
import sys
import zlib

PNG_MAGIC = b"\x89PNG\r\n\x1a\n"


def decode_png(path):
    """Return (width, height, bpp, rows) where rows are unfiltered bytearrays."""
    with open(path, "rb") as fh:
        data = fh.read()
    if not data.startswith(PNG_MAGIC):
        raise ValueError("not a PNG file: %s" % path)
    pos = 8
    idat = bytearray()
    width = height = bitdepth = colortype = interlace = None
    while pos + 8 <= len(data):
        length = struct.unpack(">I", data[pos:pos + 4])[0]
        ctype = data[pos + 4:pos + 8]
        chunk = data[pos + 8:pos + 8 + length]
        pos += 12 + length
        if ctype == b"IHDR":
            width, height, bitdepth, colortype, comp, filt, interlace = struct.unpack(">IIBBBBB", chunk)
        elif ctype == b"IDAT":
            idat.extend(chunk)
        elif ctype == b"IEND":
            break
    if width is None or bitdepth != 8 or interlace != 0:
        raise ValueError("unsupported PNG (need 8-bit non-interlaced): %s" % path)
    if colortype == 2:
        bpp = 3
    elif colortype == 6:
        bpp = 4
    else:
        raise ValueError("unsupported PNG color type %d: %s" % (colortype, path))

    raw = zlib.decompress(bytes(idat))
    stride = width * bpp
    prev = bytearray(stride)
    rows = []
    p = 0
    for _ in range(height):
        f = raw[p]
        p += 1
        line = bytearray(raw[p:p + stride])
        p += stride
        if len(line) != stride:
            raise ValueError("truncated PNG scanline: %s" % path)
        if f:
            for i in range(stride):
                a = line[i - bpp] if i >= bpp else 0
                b = prev[i]
                c = prev[i - bpp] if i >= bpp else 0
                if f == 1:
                    pred = a
                elif f == 2:
                    pred = b
                elif f == 3:
                    pred = (a + b) // 2
                elif f == 4:
                    pa, pb, pc = abs(b - c), abs(a - c), abs(a + b - 2 * c)
                    pred = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
                else:
                    raise ValueError("bad PNG filter %d: %s" % (f, path))
                line[i] = (line[i] + pred) & 0xFF
        rows.append(line)
        prev = line
    return width, height, bpp, rows


def find_canvas(w, h, bpp, rows):
    """Locate the large near-white 3D viewport by row/column white-pixel density.

    A plain bounding box of white pixels is polluted by white button/label text
    outside the viewport, so we first find rows that are mostly white, then the
    columns that are mostly white within those rows.
    """
    xmax = int(w * 0.65)
    white_rows = []
    for y, row in enumerate(rows):
        base = 0
        n = 0
        for x in range(xmax):
            if row[base] > 240 and row[base + 1] > 240 and row[base + 2] > 240:
                n += 1
            base += bpp
        if n > 0.5 * xmax:
            white_rows.append(y)
    if len(white_rows) < 20:
        raise ValueError("cannot locate white 3D viewport (dense white rows=%d)" % len(white_rows))
    y0, y1 = white_rows[0], white_rows[-1] + 1

    col_counts = [0] * xmax
    for y in range(y0, y1):
        row = rows[y]
        base = 0
        for x in range(xmax):
            if row[base] > 240 and row[base + 1] > 240 and row[base + 2] > 240:
                col_counts[x] += 1
            base += bpp
    cols = [x for x, n in enumerate(col_counts) if n > 0.5 * (y1 - y0)]
    if len(cols) < 20:
        raise ValueError("cannot locate white 3D viewport (dense white cols=%d)" % len(cols))
    return cols[0], y0, cols[-1] + 1, y1


def classify(w, bpp, rows, box):
    x0, y0, x1, y1 = box
    fire = smoke = 0
    for y in range(y0, y1):
        row = rows[y]
        base = x0 * bpp
        for _ in range(x0, x1):
            r, g, b = row[base], row[base + 1], row[base + 2]
            base += bpp
            if r >= 180 and g >= 80 and b <= 140 and r > g > b:
                fire += 1
            elif r < 85 and g < 85 and b < 85 and max(r, g, b) - min(r, g, b) < 28:
                smoke += 1
    return fire, smoke


def diff(w, bpp, rows_a, rows_b, box):
    x0, y0, x1, y1 = box
    changed = 0
    total = 0
    sum_dist = 0.0
    max_dist = 0.0
    for y in range(y0, y1):
        a, b = rows_a[y], rows_b[y]
        pa, pb = x0 * bpp, x0 * bpp
        for _ in range(x0, x1):
            d = math.sqrt((a[pa] - b[pb]) ** 2 + (a[pa + 1] - b[pb + 1]) ** 2
                          + (a[pa + 2] - b[pb + 2]) ** 2)
            pa += bpp
            pb += bpp
            total += 1
            sum_dist += d
            if d >= 60.0:
                changed += 1
            if d > max_dist:
                max_dist = d
    return {
        "totalPixels": total,
        "changedPixelsDistGte60": changed,
        "changedRatio": round(changed / total, 6) if total else 0.0,
        "meanRgbDistance": round(sum_dist / total, 3) if total else 0.0,
        "maxRgbDistance": round(max_dist, 3),
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("frame1", help="initial/earlier browser screenshot (PNG)")
    ap.add_argument("frame2", help="advanced/later browser screenshot (PNG)")
    ap.add_argument("--json", dest="json_out", help="also write the report as JSON")
    args = ap.parse_args()

    try:
        w1, h1, bpp1, rows1 = decode_png(args.frame1)
        w2, h2, bpp2, rows2 = decode_png(args.frame2)
        if (w1, h1) != (w2, h2):
            raise ValueError("frame sizes differ: %dx%d vs %dx%d" % (w1, h1, w2, h2))
        box = find_canvas(w1, h1, bpp1, rows1)
        f1, s1 = classify(w1, bpp1, rows1, box)
        f2, s2 = classify(w1, bpp2, rows2, box)
        d = diff(w1, bpp1, rows1, rows2, box)
    except (OSError, ValueError, zlib.error) as e:
        print("[error] %s" % e, file=sys.stderr)
        return 2

    report = {
        "size": [w1, h1],
        "viewportBox": list(box),
        "frame1": {"file": args.frame1, "firePixels": f1, "smokePixels": s1},
        "frame2": {"file": args.frame2, "firePixels": f2, "smokePixels": s2},
        "frameDifference": d,
        "criteria": {
            "firePixelsGt0BothFrames": f1 > 0 and f2 > 0,
            "smokePixelsGt0BothFrames": s1 > 0 and s2 > 0,
            "rgbDistanceGte60PixelsGt0": d["changedPixelsDistGte60"] > 0,
            "fireGrew": f2 > f1,
        },
    }
    report["pass"] = all(report["criteria"].values())

    print("viewport box (x0,y0,x1,y1) = %s" % (box,))
    print("frame1 fire=%d smoke=%d" % (f1, s1))
    print("frame2 fire=%d smoke=%d" % (f2, s2))
    print("RGB distance >=60: %d / %d pixels (%.3f%%), mean=%.3f max=%.3f" % (
        d["changedPixelsDistGte60"], d["totalPixels"], d["changedRatio"] * 100,
        d["meanRgbDistance"], d["maxRgbDistance"]))
    for k, v in report["criteria"].items():
        print("  [%s] %s" % ("PASS" if v else "FAIL", k))
    print("RESULT: %s" % ("PASS" if report["pass"] else "FAIL"))

    if args.json_out:
        with open(args.json_out, "w", encoding="utf-8") as fh:
            json.dump(report, fh, ensure_ascii=False, indent=2)
            fh.write("\n")
    return 0 if report["pass"] else 1


if __name__ == "__main__":
    sys.exit(main())
