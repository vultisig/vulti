#!/bin/sh
# Builds vulti-net (crates/vulti-net: the "any network" transport on iroh,
# on trial beside tailcat).
#
#   scripts/build-vulti-net.sh apple     the Apple apps link these directly,
#                                        as they do tailcat's (apple/project.yml):
#       bindings/ios/CVultiNet/macos/libvulti_net.a          Apple silicon and Intel
#       bindings/ios/CVultiNet/ios/libvulti_net.a            iPhone
#       bindings/ios/CVultiNet/ios-simulator/libvulti_net.a  simulator, Apple silicon
#     each with Headers/ (vulti_net.h and the CVultiNet module map)
#   scripts/build-vulti-net.sh android   bindings/android/jniLibs/<abi>/libvulti_net.so
#   scripts/build-vulti-net.sh host      target/vulti-net/lib/libvulti_net.{dylib,so}
#                                        (vulti_net.dll on Windows) for the JVM on
#                                        this machine: the desktop app, which
#                                        bundles it, and the Kotlin engine test
#   scripts/build-vulti-net.sh all       the three above
#
# No argument: apple. The crate has its own lock file and target folder
# (crates/vulti-net/target). `android` needs the NDK and cargo-ndk
# (scripts/env.sh), as scripts/build-android.sh does.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
. scripts/env.sh
crate=crates/vulti-net

apple() {
  # The apps' minimum systems (apple/project.yml), for the C parts too.
  export MACOSX_DEPLOYMENT_TARGET=14.0 IPHONEOS_DEPLOYMENT_TARGET=17.0
  for target in aarch64-apple-ios aarch64-apple-ios-sim aarch64-apple-darwin x86_64-apple-darwin; do
    rustup target add "$target" >/dev/null
    cargo build --release --lib --manifest-path "$crate/Cargo.toml" --target "$target"
  done
  out=bindings/ios/CVultiNet
  rm -rf "$out"
  for slice in macos ios ios-simulator; do
    mkdir -p "$out/$slice/Headers"
    cp "$crate/include/vulti_net.h" "$crate/include/module.modulemap" "$out/$slice/Headers/"
  done
  lipo -create \
    "$crate/target/aarch64-apple-darwin/release/libvulti_net.a" \
    "$crate/target/x86_64-apple-darwin/release/libvulti_net.a" \
    -output "$out/macos/libvulti_net.a"
  cp "$crate/target/aarch64-apple-ios/release/libvulti_net.a" "$out/ios/"
  cp "$crate/target/aarch64-apple-ios-sim/release/libvulti_net.a" "$out/ios-simulator/"
  echo "$out"
}

android() {
  mkdir -p bindings/android/jniLibs
  (cd "$crate" && cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 -o "$root/bindings/android/jniLibs" \
    build --release --lib)
  # cargo-ndk also copies two small libraries of iroh's own crates: the app does not use them.
  rm -f bindings/android/jniLibs/*/libiroh.so bindings/android/jniLibs/*/libiroh_relay.so
  for abi in arm64-v8a armeabi-v7a x86_64; do echo "bindings/android/jniLibs/$abi/libvulti_net.so"; done
}

host() {
  cargo build --release --lib --manifest-path "$crate/Cargo.toml"
  mkdir -p target/vulti-net/lib
  for lib in libvulti_net.dylib libvulti_net.so vulti_net.dll; do
    if [ -f "$crate/target/release/$lib" ]; then
      cp "$crate/target/release/$lib" target/vulti-net/lib/
      echo "target/vulti-net/lib/$lib"
    fi
  done
}

case "${1:-apple}" in
  apple) apple ;;
  android) android ;;
  host) host ;;
  all) apple; android; host ;;
  *) echo "usage: $0 [apple|android|host|all]" >&2; exit 2 ;;
esac
