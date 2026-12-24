#!/usr/bin/env python3
"""Compare canonical screenshots across platforms.

  python3 flows/parity.py desktop/build/screens android/shots mac/shots
  python3 flows/vflows.py parity desktop/build/screens linux/shots --out flows/out/parity

Reads PNG files named `{screen}-{light|dark}.png` (and the native aliases in
screens.py). For every canonical screen present on two or more platforms it
normalises size, scores pixel and perceptual difference, writes side-by-side
and diff PNGs, and a Markdown + JSON summary. Exit 1 if any pair diverges
past --threshold (default 2% of pixels).
"""
import argparse
import json
import os
import struct
import sys
import zlib

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import screens as S  # noqa: E402

PNG_SIG = b"\x89PNG\r\n\x1a\n"


# ------------------------------------------------------------------ PNG (8-bit RGB/RGBA, no interlace)

def _paeth(a, b, c):
    p = a + b - c
    pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
    if pa <= pb and pa <= pc:
        return a
    return b if pb <= pc else c


def read_png(path):
    """(width, height, rgba bytes) — rgba is width*height*4."""
    with open(path, "rb") as f:
        data = f.read()
    if data[:8] != PNG_SIG:
        raise ValueError(f"{path}: not a PNG")
    pos = 8
    width = height = None
    bit_depth = color = interlace = None
    idat = []
    while pos + 8 <= len(data):
        n = struct.unpack(">I", data[pos:pos + 4])[0]
        tag = data[pos + 4:pos + 8]
        chunk = data[pos + 8:pos + 8 + n]
        pos += 12 + n
        if tag == b"IHDR":
            width, height, bit_depth, color, comp, filt, interlace = struct.unpack(">IIBBBBB", chunk)
        elif tag == b"IDAT":
            idat.append(chunk)
        elif tag == b"IEND":
            break
    if width is None:
        raise ValueError(f"{path}: no IHDR")
    if bit_depth != 8 or color not in (2, 6) or interlace:
        raise ValueError(f"{path}: need 8-bit RGB or RGBA, non-interlaced (got depth={bit_depth} color={color})")
    raw = zlib.decompress(b"".join(idat))
    bpp = 3 if color == 2 else 4
    stride = width * bpp
    rows = []
    i = 0
    prev = bytearray(stride)
    for _ in range(height):
        filt = raw[i]
        i += 1
        row = bytearray(raw[i:i + stride])
        i += stride
        if filt == 1:  # Sub
            for x in range(stride):
                row[x] = (row[x] + (row[x - bpp] if x >= bpp else 0)) & 255
        elif filt == 2:  # Up
            for x in range(stride):
                row[x] = (row[x] + prev[x]) & 255
        elif filt == 3:  # Average
            for x in range(stride):
                left = row[x - bpp] if x >= bpp else 0
                row[x] = (row[x] + ((left + prev[x]) // 2)) & 255
        elif filt == 4:  # Paeth
            for x in range(stride):
                left = row[x - bpp] if x >= bpp else 0
                up = prev[x]
                ul = prev[x - bpp] if x >= bpp else 0
                row[x] = (row[x] + _paeth(left, up, ul)) & 255
        elif filt != 0:
            raise ValueError(f"{path}: unknown PNG filter {filt}")
        rows.append(row)
        prev = row
    rgba = bytearray(width * height * 4)
    o = 0
    for row in rows:
        if bpp == 4:
            rgba[o:o + width * 4] = row
            o += width * 4
        else:
            for x in range(width):
                rgba[o:o + 3] = row[x * 3:x * 3 + 3]
                rgba[o + 3] = 255
                o += 4
    return width, height, bytes(rgba)


def write_png(path, width, height, rgba):
    """Write 8-bit RGBA."""
    def chunk(tag, body):
        crc = zlib.crc32(tag + body) & 0xffffffff
        return struct.pack(">I", len(body)) + tag + body + struct.pack(">I", crc)

    raw = bytearray()
    stride = width * 4
    for y in range(height):
        raw.append(0)
        raw.extend(rgba[y * stride:(y + 1) * stride])
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
    with open(path, "wb") as f:
        f.write(PNG_SIG)
        f.write(chunk(b"IHDR", ihdr))
        f.write(chunk(b"IDAT", zlib.compress(bytes(raw), 9)))
        f.write(chunk(b"IEND", b""))


def solid(width, height, color):
    r, g, b = color[:3]
    a = color[3] if len(color) > 3 else 255
    return bytes([r, g, b, a]) * (width * height)


# ------------------------------------------------------------------ image ops

def scale(width, height, rgba, nw, nh):
    """Nearest-neighbour resize."""
    if (width, height) == (nw, nh):
        return rgba
    out = bytearray(nw * nh * 4)
    for y in range(nh):
        sy = min(height - 1, y * height // nh)
        for x in range(nw):
            sx = min(width - 1, x * width // nw)
            si = (sy * width + sx) * 4
            di = (y * nw + x) * 4
            out[di:di + 4] = rgba[si:si + 4]
    return bytes(out)


def compare(a, b, pixel_tol=12):
    """Scores for two same-size RGBA buffers.

    pixel_frac: fraction of pixels whose max channel delta is > pixel_tol
    mae: mean absolute channel difference, 0..1
    perceptual: 0.7 * mae + 0.3 * pixel_frac  (0 = identical)
    """
    if len(a) != len(b) or len(a) % 4:
        raise ValueError("buffers must be the same RGBA size")
    n = len(a) // 4
    diff = 0
    abs_sum = 0
    heat = bytearray(len(a))
    for i in range(n):
        o = i * 4
        dr = abs(a[o] - b[o])
        dg = abs(a[o + 1] - b[o + 1])
        db = abs(a[o + 2] - b[o + 2])
        da = abs(a[o + 3] - b[o + 3])
        m = max(dr, dg, db, da)
        abs_sum += dr + dg + db
        if m > pixel_tol:
            diff += 1
            heat[o:o + 4] = bytes((255, 0, 0, 255))
        else:
            heat[o:o + 4] = bytes((0, 0, 0, 255))
    mae = (abs_sum / (n * 3 * 255)) if n else 0.0
    pixel_frac = (diff / n) if n else 0.0
    perceptual = 0.7 * mae + 0.3 * pixel_frac
    return {"pixel_frac": pixel_frac, "mae": mae, "perceptual": perceptual,
            "diff_pixels": diff, "pixels": n, "heat": bytes(heat)}


def side_by_side(w, h, a, b, heat):
    gap = 4
    nw = w * 3 + gap * 2
    out = bytearray(nw * h * 4)
    def blit(src, x0):
        for y in range(h):
            di = (y * nw + x0) * 4
            si = y * w * 4
            out[di:di + w * 4] = src[si:si + w * 4]
    blit(a, 0)
    blit(heat, w + gap)
    blit(b, w * 2 + gap * 2)
    # gap columns stay 0 (transparent/black)
    return nw, h, bytes(out)


# ------------------------------------------------------------------ discovery

def index_dir(folder):
    """{(canon, mode): path} for PNGs in folder (non-recursive)."""
    found = {}
    if not os.path.isdir(folder):
        return found
    for name in sorted(os.listdir(folder)):
        if not name.lower().endswith(".png"):
            continue
        stem = name[:-4]
        canon, mode = S.canonical_of(stem)
        if canon and mode:
            found[(canon, mode)] = os.path.join(folder, name)
    return found


def platform_label(folder):
    return os.path.basename(os.path.abspath(folder).rstrip(os.sep)) or folder


# ------------------------------------------------------------------ run

def run(dirs, out, threshold=0.02, names=None, pixel_tol=12):
    names = tuple(names) if names else S.CANONICAL_NAMES
    os.makedirs(out, exist_ok=True)
    indexes = [(platform_label(d), d, index_dir(d)) for d in dirs]
    pairs = []
    missing = []
    diverged = []

    for canon in names:
        for mode in S.MODES:
            present = [(lab, idx[(canon, mode)]) for lab, _, idx in indexes if (canon, mode) in idx]
            absent = [lab for lab, _, idx in indexes if (canon, mode) not in idx]
            if absent and present:
                missing.append({"screen": canon, "mode": mode, "missing": absent, "have": [p[0] for p in present]})
            if len(present) < 2:
                continue
            loaded = []
            for lab, path in present:
                w, h, rgba = read_png(path)
                loaded.append((lab, path, w, h, rgba))
            # Compare every pair; normalise to the first image's size, report native sizes.
            base_lab, _, bw, bh, base = loaded[0]
            for lab, path, w, h, rgba in loaded[1:]:
                size_diff = (w, h) != (bw, bh)
                aa = base
                bb = scale(w, h, rgba, bw, bh) if size_diff else rgba
                scores = compare(aa, bb, pixel_tol=pixel_tol)
                heat = scores.pop("heat")
                sw, sh, sheet = side_by_side(bw, bh, aa, bb, heat)
                tag = f"{canon}-{mode}__{base_lab}-vs-{lab}"
                write_png(os.path.join(out, f"{tag}-side.png"), sw, sh, sheet)
                write_png(os.path.join(out, f"{tag}-diff.png"), bw, bh, heat)
                row = {
                    "screen": canon, "mode": mode,
                    "a": base_lab, "b": lab,
                    "a_size": [bw, bh], "b_size": [w, h],
                    "size_diff": size_diff,
                    "pixel_frac": round(scores["pixel_frac"], 6),
                    "mae": round(scores["mae"], 6),
                    "perceptual": round(scores["perceptual"], 6),
                    "threshold": threshold,
                    "diverged": scores["pixel_frac"] > threshold,
                    "side": f"{tag}-side.png",
                    "diff": f"{tag}-diff.png",
                }
                pairs.append(row)
                if row["diverged"]:
                    diverged.append(row)

    summary = {
        "dirs": [platform_label(d) for d in dirs],
        "threshold": threshold,
        "pairs": pairs,
        "missing": missing,
        "diverged": len(diverged),
        "ok": not diverged,
    }
    with open(os.path.join(out, "summary.json"), "w", encoding="utf-8") as f:
        json.dump(summary, f, indent=1)
    lines = ["# Visual parity", "",
             f"Compared {len(pairs)} pair(s) across {', '.join(summary['dirs']) or '(none)'}.",
             f"Threshold: {threshold:.2%} of pixels. Diverged: {len(diverged)}.", ""]
    if diverged:
        lines += ["## Diverged", ""]
        for r in diverged:
            size = f" (sizes {r['a_size']} vs {r['b_size']})" if r["size_diff"] else ""
            lines.append(f"- **{r['screen']} {r['mode']}** {r['a']} vs {r['b']}: "
                         f"{r['pixel_frac']:.2%} pixels, mae {r['mae']:.4f}{size}")
        lines.append("")
    if pairs:
        lines += ["## All pairs", "",
                  "| screen | mode | a | b | pixel % | mae | perceptual | sizes |",
                  "|---|---|---|---|---|---|---|---|"]
        for r in pairs:
            sizes = "differ" if r["size_diff"] else "same"
            flag = " **" if r["diverged"] else ""
            lines.append(f"| {r['screen']} | {r['mode']} | {r['a']} | {r['b']} | "
                         f"{r['pixel_frac']:.2%}{flag} | {r['mae']:.4f} | {r['perceptual']:.4f} | {sizes} |")
        lines.append("")
    if missing:
        lines += ["## Missing on some platforms", ""]
        for m in missing:
            lines.append(f"- {m['screen']} {m['mode']}: missing on {', '.join(m['missing'])}")
        lines.append("")
    with open(os.path.join(out, "summary.md"), "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    return summary


def main(dirs, out=None, threshold=0.02, names=None):
    out = out or os.path.join(HERE, "out", "parity")
    summary = run(dirs, out, threshold=threshold, names=names)
    print(os.path.join(out, "summary.md"))
    print(f"{len(summary['pairs'])} pair(s), {summary['diverged']} diverged, "
          f"{len(summary['missing'])} missing-on-some")
    return 0 if summary["ok"] else 1


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("dirs", nargs="+")
    ap.add_argument("--out", default=os.path.join(HERE, "out", "parity"))
    ap.add_argument("--threshold", type=float, default=0.02)
    ap.add_argument("--names", nargs="*")
    args = ap.parse_args()
    sys.exit(main(args.dirs, out=args.out, threshold=args.threshold, names=args.names))
