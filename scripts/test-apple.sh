#!/bin/sh
# Every Apple harness test that can run by itself. `VultiHarness` with no
# argument is not all of them: the ones in `alone` make their own devices and
# end the process, so each is a run of its own.
#
#   sh scripts/test-apple.sh path/to/VultiHarness [folder for the logs]
#
# Fails if any run fails, stops before its last line, or left something out
# ("skip"). scripts/check-suites.py checks that no test is missing from here.
set -u
harness=$1
logs=${2:-$(mktemp -d)}
mkdir -p "$logs"
alone="--identity --join-steps --card-scan --wifi-scan --cosigner --refresh --records --relay --fetch --login-asks --homes --couple"
bad=0
for s in whole $alone; do
  log=$logs/${s#--}.log
  if [ "$s" = whole ]; then "$harness" > "$log" 2>&1; else "$harness" "$s" > "$log" 2>&1; fi
  code=$?
  if [ $code != 0 ] || ! tail -n 1 "$log" | grep -q '^all checks passed$'; then
    echo "✗ $s: ended with $code after: $(tail -n 1 "$log")"; bad=1
  else
    echo "$s: $(grep -cE '^(ok|PASS)' "$log") checks passed"
  fi
  if grep -E '^skip' "$log"; then bad=1; fi
done
echo "logs in $logs"
exit $bad
