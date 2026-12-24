#!/bin/sh
# Run on a freshly generated vulti_ffi.kt ($1). UniFFI counts the calls made
# *on* an object, so destroy() on another thread waits for them, but passes an
# object as an *argument* without that count: destroyed first, its freed
# handle reaches Rust and the process dies. This passes arguments through the
# same count: an object already destroyed throws IllegalStateException.
set -eu
from='return value.uniffiCloneHandle()'
to='return value.callWithHandle { it }'
objects=$(grep -c 'fun uniffiCloneHandle(): Long' "$1")
tmp=$(mktemp)
sed "s/$from/$to/" "$1" > "$tmp"
if [ "$(grep -cF "$to" "$tmp")" != "$objects" ]; then
  rm -f "$tmp"
  echo "guard-kotlin-handles: UniFFI's Kotlin changed; expected $objects objects passed as arguments in $1" >&2
  exit 1
fi
cat "$tmp" > "$1"
rm -f "$tmp"
