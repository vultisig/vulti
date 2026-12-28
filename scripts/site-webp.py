#!/usr/bin/env python3
"""Makes the small copies of site/img that the home page shows: a WebP beside
each PNG it uses, about a sixth of the size. The docs page and the apps' help
keep the PNGs. Run it after retaking a picture (needs Pillow):

    python3 scripts/site-webp.py

Each copy carries the SHA-256 of its PNG, so scripts/pictures.py can say when
one is older than its picture.
"""
import hashlib
import re
from pathlib import Path

SITE = Path(__file__).resolve().parent.parent / "site"


def main():
    from PIL import Image
    used = set(re.findall(r"img/[\w-]+\.webp", (SITE / "index.html").read_text(encoding="utf-8")))
    for old in (SITE / "img").glob("*.webp"):
        if f"img/{old.name}" not in used:
            old.unlink()
    for name in sorted(used):
        copy = SITE / name
        png = copy.with_suffix(".png")
        mark = hashlib.sha256(png.read_bytes()).hexdigest().encode()
        if copy.exists() and mark in copy.read_bytes():
            continue
        Image.open(png).save(copy, "WEBP", quality=90, method=6, xmp=b"png-sha256:" + mark)
        print(f"{name}: {png.stat().st_size // 1000} KB as PNG, {copy.stat().st_size // 1000} KB")


if __name__ == "__main__":
    main()
