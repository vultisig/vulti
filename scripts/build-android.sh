#!/bin/sh
# Cross-compiles the core for Android into bindings/android/jniLibs/<abi>/.
# An Android app uses these with bindings/kotlin/uniffi/vulti_ffi/vulti_ffi.kt
# and the JNA dependency (net.java.dev.jna:jna:5.17.0@aar).
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
. scripts/env.sh
export CARGO_TARGET_DIR="$root/target"
cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 -o bindings/android/jniLibs \
  build --release -p vulti-ffi
