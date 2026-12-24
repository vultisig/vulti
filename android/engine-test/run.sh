#!/bin/sh
# Desktop JVM loopback test of the companion protocol engine against a test
# hub. Needs the macOS build of the core (cargo build -p vulti-ffi) to match
# bindings/kotlin/uniffi/vulti_ffi/vulti_ffi.kt, and for `tailcat` (the
# tailcat checks only; they need the internet) scripts/build-tailcat.sh host,
# (VULTI_RUST=off: the Kotlin rules there were, not the core's: engine/SitesBefore.kt, ListBefore.kt),
# and for `iroh` scripts/build-vulti-net.sh host as well.
set -eu
root=$(cd "$(dirname "$0")/../.." && pwd)
cd "$root"
. scripts/env.sh
# `netlab` times what the apps do, so it runs on the release core (cargo build
# -p vulti-ffi --release): the debug one seals a vault's file 20 times slower.
core=debug
if [ "${1:-}" = netlab ]; then
  core=release
  if [ ! -f target/release/libvulti_ffi.dylib ] || [ target/debug/libvulti_ffi.dylib -nt target/release/libvulti_ffi.dylib ]; then
    echo "netlab: building the release core" >&2
    cargo build -q -p vulti-ffi --release
  fi
fi
jna=bindings/kotlin-smoke/lib/jna-5.17.0.jar
out=$(mktemp -d)
kotlinc bindings/kotlin/uniffi/vulti_ffi/vulti_ffi.kt \
  android/vault/src/main/java/com/vulti/engine/*.kt \
  "android/vault/src/rust/${VULTI_RUST:-on}"/*.kt \
  android/engine-test/*.kt \
  -cp "$jna" -include-runtime -d "$out/test.jar" 2>&1 | grep -v '^warning:' || true
java -Djna.library.path=target/$core:target/tailcat/lib:target/vulti-net/lib -cp "$out/test.jar:$jna:i18n" LoopbackTestKt "$@"
