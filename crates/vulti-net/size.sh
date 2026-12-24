#!/bin/sh
# Builds the library as a stripped shared library for this Mac, iPhone and
# Android arm64 and prints each size beside the libtailcat it would replace
# (pass the folder of a checkout that has built tailcat; default: the repo
# this worktree belongs to).
set -eu
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
main=${1:-$(cd "$(git -C "$root" rev-parse --git-common-dir)/.." && pwd)}
cd "$root"
. scripts/env.sh
cd "$here"

cargo build --release --lib -q
cargo build --release --lib -q --target aarch64-apple-ios
cargo ndk -t arm64-v8a build --release --lib -q

size() { if [ -f "$1" ]; then stat -f '%z' "$1" | awk '{printf "%.1f MB", $1/1048576}'; else printf 'not built'; fi; }
row() { printf '%-16s iroh %-10s tailcat %s\n' "$1" "$(size "$2")" "$(size "$3")"; }
row "Mac (dylib)" target/release/libvulti_net.dylib "$main/target/tailcat/lib/libtailcat.dylib"
row "iPhone (dylib)" target/aarch64-apple-ios/release/libvulti_net.dylib ""
row "Android arm64" target/aarch64-linux-android/release/libvulti_net.so "$main/bindings/android/jniLibs/arm64-v8a/libtailcat.so"
