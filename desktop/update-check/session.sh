#!/bin/sh
# check.py with what a signed-in desktop session gives it and a CI machine
# lacks: on Linux a session bus, an unlocked keyring and a screen.
set -eu
export PYTHONUTF8=1
here=$(cd "$(dirname "$0")" && pwd)
if [ "$(uname -s)" != Linux ]; then exec python "$here/check.py" "$@"; fi
if [ -z "${VULTI_CHECK_SESSION:-}" ]; then
    export VULTI_CHECK_SESSION=1
    exec xvfb-run -a dbus-run-session -- sh "$0" "$@"
fi
printf 'update-check' | gnome-keyring-daemon --unlock --components=secrets >/dev/null
exec python3 "$here/check.py" "$@"
