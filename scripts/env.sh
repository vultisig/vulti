# Source this to get the mobile toolchain on PATH:  . scripts/env.sh
# Nothing here is written to your shell profile.
. "$HOME/.cargo/env"
export JAVA_HOME=/opt/homebrew/opt/openjdk@17
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/29.0.14206865"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"
# This Mac's default SDK (MacOSX27.0.sdk) doesn't link; use the stable one
# until Xcode is installed and selected.
if [ "$(xcode-select -p)" = /Library/Developer/CommandLineTools ]; then
  export SDKROOT=/Library/Developer/CommandLineTools/SDKs/MacOSX.sdk
fi
