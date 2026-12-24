# shellcheck shell=sh
# Source this from the repo root to put the build toolchain on PATH:
#   . scripts/env.sh
# Rust (rustup), JDK 17 and the Android SDK/NDK. The defaults are a Homebrew
# install on Apple silicon; set JAVA_HOME, ANDROID_HOME or ANDROID_NDK_HOME
# beforehand to use others. Nothing here is written to your shell profile.

if [ -f "$HOME/.cargo/env" ]; then . "$HOME/.cargo/env"; fi

brew="${HOMEBREW_PREFIX:-/opt/homebrew}"
export JAVA_HOME="${JAVA_HOME:-$brew/opt/openjdk@17}"
export ANDROID_HOME="${ANDROID_HOME:-$brew/share/android-commandlinetools}"
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  # The tested NDK if installed, else the newest one there.
  ANDROID_NDK_HOME="$ANDROID_HOME/ndk/29.0.14206865"
  if [ ! -d "$ANDROID_NDK_HOME" ] && [ -d "$ANDROID_HOME/ndk" ]; then
    ANDROID_NDK_HOME="$ANDROID_HOME/ndk/$(ls "$ANDROID_HOME/ndk" | sort -V | tail -n 1)"
  fi
fi
export ANDROID_NDK_HOME
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"

# With only the Command Line Tools selected (no Xcode), their newest macOS
# SDK may not link; use the stable MacOSX.sdk link instead.
if [ -z "${SDKROOT:-}" ] && command -v xcode-select >/dev/null 2>&1 &&
  [ "$(xcode-select -p 2>/dev/null)" = /Library/Developer/CommandLineTools ] &&
  [ -d /Library/Developer/CommandLineTools/SDKs/MacOSX.sdk ]; then
  export SDKROOT=/Library/Developer/CommandLineTools/SDKs/MacOSX.sdk
fi
unset brew
