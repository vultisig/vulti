#!/bin/sh
# Rebuilds the Rust library, regenerates the Swift and Kotlin bindings into
# bindings/, then compiles and runs the Swift and Kotlin smoke tests on this
# Mac (Kotlin on the desktop JVM, against the macOS build of the library).
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
. scripts/env.sh
export CARGO_TARGET_DIR="$root/target"

cargo build -p vulti-ffi
for lang in swift kotlin; do
  cargo run -q -p vulti-ffi --features cli --bin uniffi-bindgen -- \
    generate --library target/debug/libvulti_ffi.dylib --language "$lang" \
    --out-dir "bindings/$lang" --no-format
done
sh scripts/guard-kotlin-handles.sh bindings/kotlin/uniffi/vulti_ffi/vulti_ffi.kt

out=$(mktemp -d)
swiftc -I bindings/swift -Xcc -fmodule-map-file=bindings/swift/vulti_ffiFFI.modulemap \
  bindings/swift/vulti_ffi.swift bindings/swift-smoke/main.swift \
  target/debug/libvulti_ffi.a -o "$out/smoke"
"$out/smoke"

jna=bindings/kotlin-smoke/lib/jna-5.17.0.jar
if [ ! -f "$jna" ]; then
  mkdir -p bindings/kotlin-smoke/lib
  curl -sSfL -o "$jna" https://repo1.maven.org/maven2/net/java/dev/jna/jna/5.17.0/jna-5.17.0.jar
  echo "33d12735bef894440780fce64f9758d420c7bae2  $jna" | shasum -c -
fi
kotlinc bindings/kotlin/uniffi/vulti_ffi/vulti_ffi.kt bindings/kotlin-smoke/Main.kt \
  -cp "$jna" -include-runtime -d "$out/smoke.jar" 2>&1 | grep -v '^warning:' || true
java -Djna.library.path=target/debug -cp "$out/smoke.jar:$jna" MainKt
