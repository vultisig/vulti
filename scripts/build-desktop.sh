#!/bin/sh
# Builds the native parts of the Windows / Linux desktop app (desktop/):
# vulti-ffi (the core, loaded with JNA) and vulti-relay (the browser's
# native-messaging host) for
#   x86_64-unknown-linux-gnu (glibc 2.28), aarch64-unknown-linux-gnu (glibc 2.28),
#   x86_64-pc-windows-gnu, and this Mac (development).
# Linux and Windows are cross-built with cargo-zigbuild (zig 0.17).
#
# Where they go:
#   desktop/native/<jna prefix>/        libvulti_ffi.so / vulti_ffi.dll / libvulti_ffi.dylib,
#                                       on the app's classpath, where JNA finds them
#   desktop/appResources/<os>-<arch>/   vulti-relay(.exe), packaged beside the app
#                                       (compose.application.resources.dir)
# Then: cd desktop && ./gradlew run | test | packageDistributionForCurrentOS.
#
# The library and bindings/kotlin must come from the same build of vulti-ffi
# (a UniFFI checksum error at startup otherwise): after changing vulti-ffi,
# run scripts/build-bindings.sh first.
#
# Usage: scripts/build-desktop.sh [--host-only]
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
. scripts/env.sh
export CARGO_TARGET_DIR="$root/target"

native="$root/desktop/native"
res="$root/desktop/appResources"

# target  jna-prefix  compose-dir  library-file  relay-file
targets="
x86_64-unknown-linux-gnu.2.28 linux-x86-64 linux-x64 libvulti_ffi.so vulti-relay
aarch64-unknown-linux-gnu.2.28 linux-aarch64 linux-arm64 libvulti_ffi.so vulti-relay
x86_64-pc-windows-gnu win32-x86-64 windows-x64 vulti_ffi.dll vulti-relay.exe
"

place() { # src dest
  mkdir -p "$(dirname "$2")"
  cp "$1" "$2.tmp"
  mv "$2.tmp" "$2"
}

# This Mac, for development (and the debug core the tests load from target/debug).
cargo build -p vulti-ffi -p vulti-relay
cargo build --release -p vulti-ffi -p vulti-relay
case "$(uname -m)" in
  arm64) mac=darwin-aarch64; macres=macos-arm64 ;;
  *) mac=darwin-x86-64; macres=macos-x64 ;;
esac
place target/release/libvulti_ffi.dylib "$native/$mac/libvulti_ffi.dylib"
place target/release/vulti-relay "$res/$macres/vulti-relay"
echo "built $mac"

[ "${1:-}" = "--host-only" ] && exit 0

echo "$targets" | while read -r target prefix dir lib relay; do
  [ -n "$target" ] || continue
  cargo zigbuild --release -p vulti-ffi -p vulti-relay --target "$target"
  out="target/${target%.2.28}/release"
  place "$out/$lib" "$native/$prefix/$lib"
  place "$out/$relay" "$res/$dir/$relay"
  echo "built $target"
done
