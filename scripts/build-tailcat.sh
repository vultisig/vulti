#!/bin/sh
# Builds libtailcat (github.com/tailscale/tailcat, BSD-3-Clause) from a pinned
# release, for the transports in docs/APP-PROTOCOL.md "Over tailcat".
#
#   scripts/build-tailcat.sh host      target/tailcat/lib/libtailcat.{dylib,so}
#                                      for the JVM on this machine (the desktop
#                                      app and the Kotlin engine test)
#   scripts/build-tailcat.sh apple     bindings/ios/CTailcat.xcframework
#                                      (macOS, iPhone, simulator)
#   scripts/build-tailcat.sh android   bindings/android/jniLibs/<abi>/libtailcat.so
#   scripts/build-tailcat.sh all       the three above
#
# Needs Go (the version in tailcat's go.mod; `brew install go`), and for
# `apple` Xcode, for `android` the NDK (scripts/env.sh). Windows and Linux
# builds of the desktop library are made on those systems with `host`.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
. scripts/env.sh

# The release and the commit its tag names. Both are checked: a moved tag
# stops the build.
version=v0.8.0
commit=b9491c13c63925af4119aca70bd21b1691ff3d5b

src=target/tailcat/src
if [ ! -d "$src/.git" ] || [ "$(git -C "$src" rev-parse HEAD)" != "$commit" ]; then
  rm -rf "$src"
  mkdir -p target/tailcat
  git clone -q --depth 1 --branch "$version" https://github.com/tailscale/tailcat "$src"
fi
if [ "$(git -C "$src" rev-parse HEAD)" != "$commit" ]; then
  echo "tailcat $version is not commit $commit" >&2
  exit 1
fi
tags=$(cat "$src/build-tags.txt")
export CGO_ENABLED=1

host() {
  case "$(uname -s)" in
    Darwin) lib=libtailcat.dylib ;;
    MINGW* | MSYS* | CYGWIN*) lib=libtailcat.dll ;;
    *) lib=libtailcat.so ;;
  esac
  mkdir -p target/tailcat/lib
  (cd "$src" && go build -buildmode=c-shared -tags "$tags" -ldflags "-s -w" \
    -o "$root/target/tailcat/lib/$lib" ./cmd/libtailcat)
  echo "target/tailcat/lib/$lib"
}

apple() {
  make -C "$src/swift" xcframework
  mkdir -p bindings/ios
  rm -rf bindings/ios/CTailcat.xcframework
  cp -R "$src/swift/CTailcat.xcframework" bindings/ios/
  echo "bindings/ios/CTailcat.xcframework"
}

android() {
  bin="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$(uname -s | tr '[:upper:]' '[:lower:]')-x86_64/bin"
  for pair in arm64-v8a:arm64:aarch64-linux-android24-clang \
    armeabi-v7a:arm:armv7a-linux-androideabi24-clang \
    x86_64:amd64:x86_64-linux-android24-clang; do
    abi=${pair%%:*}
    rest=${pair#*:}
    arch=${rest%%:*}
    cc=${rest#*:}
    mkdir -p "bindings/android/jniLibs/$abi"
    (cd "$src" && GOOS=android GOARCH=$arch GOARM=7 CC="$bin/$cc" \
      go build -buildmode=c-shared -tags "$tags" -ldflags "-s -w" \
      -o "$root/bindings/android/jniLibs/$abi/libtailcat.so" ./cmd/libtailcat)
    rm -f "bindings/android/jniLibs/$abi/libtailcat.h"
    echo "bindings/android/jniLibs/$abi/libtailcat.so"
  done
}

case "${1:-all}" in
  host) host ;;
  apple) apple ;;
  android) android ;;
  all) host; apple; android ;;
  *) echo "usage: $0 [host|apple|android|all]" >&2; exit 2 ;;
esac
