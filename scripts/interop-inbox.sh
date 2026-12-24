#!/bin/sh
# The inbox of locked saves (unsynced changes) across the two implementations:
# the Swift apps' code (apple/Harness --interop) and the Kotlin engine
# (android/engine-test interop), each in its own process over 127.0.0.1.
# The Swift Mac hosts setup with a Swift phone and the Kotlin device, then
#   1. the locked Kotlin device's save goes to the unlocked Swift Mac, and
#   2. the locked Swift Mac's save goes to the unlocked Kotlin device,
# both by automatic sync, each taking its notes with it, and
#   3. both locked, each carries the other's saves (a file and its blob too).
# Exits non-zero if either side fails. Logs: <dir>/swift.log, <dir>/kotlin.log.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
. scripts/env.sh
cargo build -q -p vulti-ffi
(cd apple && xcodebuild -scheme VultiHarness -derivedDataPath build build -quiet)
dir=$(mktemp -d -t vulti-interop)
echo "interop: steps and logs in $dir"

android/engine-test/run.sh interop "$dir" > "$dir/kotlin.log" 2>&1 &
kotlin=$!
# The Kotlin side compiles first; the Swift side starts once it runs.
i=0
until [ -f "$dir/kotlin.ready" ]; do
  if ! kill -0 "$kotlin" 2>/dev/null; then cat "$dir/kotlin.log"; echo "interop: the Kotlin side stopped before it started"; exit 1; fi
  i=$((i + 1)); [ "$i" -lt 1800 ] || { echo "interop: the Kotlin side never started"; kill "$kotlin"; exit 1; }
  sleep 0.2
done
apple/build/Build/Products/Debug/VultiHarness --interop "$dir" > "$dir/swift.log" 2>&1 &
swift=$!

status=0
wait "$swift" || status=1
# A failed Swift side leaves the Kotlin side waiting: stop it.
if [ "$status" -ne 0 ]; then kill "$kotlin" 2>/dev/null || true; fi
wait "$kotlin" || status=1

echo "---- Swift (apple/Harness --interop)"
grep -E '^(ok|FAIL)|interop|all checks|Error|error' "$dir/swift.log" || true
echo "---- Kotlin (android/engine-test interop)"
grep -E '^(ok|FAIL)  *interop|checks passed|FAILED|aborted' "$dir/kotlin.log" || true
if [ "$status" -eq 0 ]; then echo "interop: both directions passed"; else echo "interop: FAILED (logs in $dir)"; fi
exit "$status"
