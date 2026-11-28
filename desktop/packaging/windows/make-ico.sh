#!/bin/sh
# Makes desktop/packaging/windows/vulti.ico (the installer, launcher and
# Start-menu icon) from desktop/packaging/linux/vulti.png (512 x 512, from
# scripts/make-icons.swift's artwork): 16, 24, 32, 48, 64, 128 and 256.
# macOS only (sips). Run from anywhere:
#
#   sh desktop/packaging/windows/make-ico.sh
set -eu

here=$(cd "$(dirname "$0")" && pwd)
src="$here/../linux/vulti.png"
out="$here/vulti.ico"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

set --
for size in 16 24 32 48 64 128 256; do
    sips -s format png -z "$size" "$size" "$src" --out "$tmp/$size.png" >/dev/null
    set -- "$@" "$tmp/$size.png"
done
python3 -I "$here/make_ico.py" "$out" "$@"
echo "wrote $out"
