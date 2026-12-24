"""Writes a Windows .ico from square RGBA PNGs, one per size (make-ico.sh).

    python3 -I make_ico.py out.ico 16.png 24.png ... 256.png

Sizes under 256 are stored as 32-bit BMP (DIB) entries, which every Windows
reader takes; 256 is stored as the PNG itself (Vista and later; the classic
layout for a 256 icon). Only the standard library: the PNGs are decoded here
(8-bit RGBA or RGB, non-interlaced, as sips writes them).
"""
import struct
import sys
import zlib


def read_png(path):
    data = open(path, "rb").read()
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise SystemExit(f"{path}: not a PNG")
    pos, idat, ihdr = 8, b"", None
    while pos < len(data):
        (length,) = struct.unpack(">I", data[pos:pos + 4])
        kind = data[pos + 4:pos + 8]
        body = data[pos + 8:pos + 8 + length]
        pos += 12 + length
        if kind == b"IHDR":
            ihdr = struct.unpack(">IIBBBBB", body)
        elif kind == b"IDAT":
            idat += body
        elif kind == b"IEND":
            break
    width, height, depth, color, _, _, interlace = ihdr
    if depth != 8 or color not in (2, 6) or interlace != 0:
        raise SystemExit(f"{path}: need 8-bit RGB/RGBA non-interlaced (got depth {depth}, color {color}, interlace {interlace})")
    bpp = 4 if color == 6 else 3
    raw = zlib.decompress(idat)
    stride = width * bpp
    rows, prev = [], bytearray(stride)
    for y in range(height):
        f = raw[y * (stride + 1)]
        line = bytearray(raw[y * (stride + 1) + 1:(y + 1) * (stride + 1)])
        for i in range(stride):
            a = line[i - bpp] if i >= bpp else 0
            b = prev[i]
            c = prev[i - bpp] if i >= bpp else 0
            if f == 1:
                line[i] = (line[i] + a) & 0xFF
            elif f == 2:
                line[i] = (line[i] + b) & 0xFF
            elif f == 3:
                line[i] = (line[i] + ((a + b) >> 1)) & 0xFF
            elif f == 4:
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                pred = a if pa <= pb and pa <= pc else (b if pb <= pc else c)
                line[i] = (line[i] + pred) & 0xFF
            elif f != 0:
                raise SystemExit(f"{path}: bad filter {f}")
        rows.append(bytes(line) if bpp == 4 else b"".join(bytes(line[i:i + 3]) + b"\xff" for i in range(0, stride, 3)))
        prev = line
    return width, height, rows, data


def bmp_entry(width, height, rows):
    """BITMAPINFOHEADER + bottom-up BGRA + the 1-bit AND mask (all zero: alpha decides)."""
    header = struct.pack("<IiiHHIIiiII", 40, width, height * 2, 1, 32, 0, 0, 0, 0, 0, 0)
    pixels = b"".join(
        b"".join(bytes((r[i + 2], r[i + 1], r[i], r[i + 3])) for i in range(0, len(r), 4))
        for r in reversed(rows)
    )
    mask_stride = ((width + 31) // 32) * 4
    return header + pixels + b"\x00" * (mask_stride * height)


def main(out, pngs):
    entries = []
    for path in pngs:
        width, height, rows, png = read_png(path)
        if width != height or width > 256:
            raise SystemExit(f"{path}: {width}x{height}, need square and at most 256")
        entries.append((width, png if width == 256 else bmp_entry(width, height, rows)))
    entries.sort(key=lambda e: e[0])
    offset = 6 + 16 * len(entries)
    head = struct.pack("<HHH", 0, 1, len(entries))
    dir_, blobs = b"", b""
    for size, blob in entries:
        dim = 0 if size == 256 else size  # 0 means 256
        dir_ += struct.pack("<BBBBHHII", dim, dim, 0, 0, 1, 32, len(blob), offset + len(blobs))
        blobs += blob
    with open(out, "wb") as f:
        f.write(head + dir_ + blobs)


if __name__ == "__main__":
    if len(sys.argv) < 3:
        raise SystemExit("usage: make_ico.py out.ico in.png...")
    main(sys.argv[1], sys.argv[2:])
