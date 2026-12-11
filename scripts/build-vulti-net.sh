#!/bin/sh
# Builds vulti-net (crates/vulti-net: the "any network" transport on iroh,
# on trial beside tailcat) for the Apple apps:
#
#   bindings/ios/CVultiNet/macos/libvulti_net.a          Apple silicon and Intel
#   bindings/ios/CVultiNet/ios/libvulti_net.a            iPhone
#   bindings/ios/CVultiNet/ios-simulator/libvulti_net.a  simulator, Apple silicon
#
# each with Headers/ (vulti_net.h and the CVultiNet module map). The apps
# link the slice directly, as they do tailcat's (apple/project.yml). The
# crate has its own lock file and target folder (crates/vulti-net/target).
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
. scripts/env.sh
crate=crates/vulti-net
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
