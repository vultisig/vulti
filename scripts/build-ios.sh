#!/bin/sh
# Builds bindings/ios/VultiFFI.xcframework for iPhone, the iOS simulator,
# macOS, Apple Watch and the watchOS simulator. Requires full Xcode, selected with:
#   sudo xcode-select -s /Applications/Xcode.app
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
. scripts/env.sh
export CARGO_TARGET_DIR="$root/target"
if ! xcodebuild -version >/dev/null 2>&1; then
  echo "Xcode is not installed or not selected (see the comment at the top of this script)." >&2
  exit 1
fi
for target in aarch64-apple-ios aarch64-apple-ios-sim aarch64-apple-darwin x86_64-apple-darwin \
  aarch64-apple-watchos aarch64-apple-watchos-sim; do
  rustup target add "$target" >/dev/null
  cargo build --release -p vulti-ffi --target "$target"
done
# The Mac slice is universal (Apple silicon and Intel): a Release build of the
# Mac app links both architectures.
mkdir -p target/universal-apple-darwin/release
lipo -create \
  target/aarch64-apple-darwin/release/libvulti_ffi.a \
  target/x86_64-apple-darwin/release/libvulti_ffi.a \
  -output target/universal-apple-darwin/release/libvulti_ffi.a
# Apple Watch: arm64 is Series 9, Ultra 2, SE 3 and later. The older ones
# (Series 6 to 8, SE 2, Ultra) are arm64_32, for which Rust ships no built
# std: it is built here when the toolchain's own source is installed
# (rustup component add rust-src). Without it the watch app is arm64 only.
watch=target/aarch64-apple-watchos/release/libvulti_ffi.a
if [ -d "$(rustc --print sysroot)/lib/rustlib/src/rust/library/std" ]; then
  RUSTC_BOOTSTRAP=1 cargo build --release -p vulti-ffi --target arm64_32-apple-watchos \
    -Z build-std=std,panic_abort
  mkdir -p target/universal-apple-watchos/release
  lipo -create "$watch" target/arm64_32-apple-watchos/release/libvulti_ffi.a \
    -output target/universal-apple-watchos/release/libvulti_ffi.a
  watch=target/universal-apple-watchos/release/libvulti_ffi.a
else
  echo "rust-src is not installed: the watch library is arm64 only (no Series 6 to 8, SE 2, Ultra)." >&2
fi
headers=$(mktemp -d)
cp bindings/swift/vulti_ffiFFI.h "$headers/"
cp bindings/swift/vulti_ffiFFI.modulemap "$headers/module.modulemap"
rm -rf bindings/ios/VultiFFI.xcframework
xcodebuild -create-xcframework \
  -library target/aarch64-apple-ios/release/libvulti_ffi.a -headers "$headers" \
  -library target/aarch64-apple-ios-sim/release/libvulti_ffi.a -headers "$headers" \
  -library target/universal-apple-darwin/release/libvulti_ffi.a -headers "$headers" \
  -library "$watch" -headers "$headers" \
  -library target/aarch64-apple-watchos-sim/release/libvulti_ffi.a -headers "$headers" \
  -output bindings/ios/VultiFFI.xcframework
