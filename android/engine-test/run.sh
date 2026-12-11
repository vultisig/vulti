#!/bin/sh
# Desktop JVM loopback test of the companion protocol engine against a test
# hub. Needs the macOS build of the core (cargo build -p vulti-ffi) to match
# bindings/kotlin/uniffi/vulti_ffi/vulti_ffi.kt, and for `tailcat` (the
# tailcat checks only; they need the internet) scripts/build-tailcat.sh host,
# and for `iroh` scripts/build-vulti-net.sh host as well.
set -eu
root=$(cd "$(dirname "$0")/../.." && pwd)
cd "$root"
. scripts/env.sh
jna=bindings/kotlin-smoke/lib/jna-5.17.0.jar
out=$(mktemp -d)
kotlinc bindings/kotlin/uniffi/vulti_ffi/vulti_ffi.kt \
  android/vault/src/main/java/com/vulti/engine/*.kt \
  android/engine-test/*.kt \
  -cp "$jna" -include-runtime -d "$out/test.jar" 2>&1 | grep -v '^warning:' || true
java -Djna.library.path=target/debug:target/tailcat/lib:target/vulti-net/lib -cp "$out/test.jar:$jna" LoopbackTestKt "$@"
