#!/bin/sh
# Rebuilds the Rust library, regenerates the Swift and Kotlin bindings into
# bindings/, then compiles and runs the Swift smoke test on this Mac.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
. "$HOME/.cargo/env"
export SDKROOT="${SDKROOT:-/Library/Developer/CommandLineTools/SDKs/MacOSX.sdk}"

cargo build -p vulti-ffi
for lang in swift kotlin; do
  cargo run -q -p vulti-ffi --features cli --bin uniffi-bindgen -- \
    generate --library target/debug/libvulti_ffi.dylib --language "$lang" \
    --out-dir "bindings/$lang" --no-format
done

out=$(mktemp -d)
swiftc -I bindings/swift -Xcc -fmodule-map-file=bindings/swift/vulti_ffiFFI.modulemap \
  bindings/swift/vulti_ffi.swift bindings/swift-smoke/main.swift \
  target/debug/libvulti_ffi.a -o "$out/smoke"
"$out/smoke"
