#!/bin/sh
# Builds bindings/ios/VultiFFI.xcframework for iPhone, the iOS simulator and
# macOS. Requires full Xcode, selected with:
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
for target in aarch64-apple-ios aarch64-apple-ios-sim aarch64-apple-darwin; do
  cargo build --release -p vulti-ffi --target "$target"
done
headers=$(mktemp -d)
cp bindings/swift/vulti_ffiFFI.h "$headers/"
cp bindings/swift/vulti_ffiFFI.modulemap "$headers/module.modulemap"
rm -rf bindings/ios/VultiFFI.xcframework
xcodebuild -create-xcframework \
  -library target/aarch64-apple-ios/release/libvulti_ffi.a -headers "$headers" \
  -library target/aarch64-apple-ios-sim/release/libvulti_ffi.a -headers "$headers" \
  -library target/aarch64-apple-darwin/release/libvulti_ffi.a -headers "$headers" \
  -output bindings/ios/VultiFFI.xcframework
