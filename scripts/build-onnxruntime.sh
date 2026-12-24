#!/bin/sh
# Builds ONNX Runtime (github.com/microsoft/onnxruntime, MIT) for the Android
# app's Scan card and Scan ID text reading (PaddleOcr.kt), from a pinned
# release, with only the operators the two PaddleOCR models use. The stock
# Maven package carries every operator: 36 MB per ABI, against about 3 MB here.
#
#   scripts/build-onnxruntime.sh android   bindings/android/onnxruntime-android-<version>-ocr.aar
#                                          (arm64-v8a and x86_64), from the operator
#                                          list android/ocr/required_operators_and_types.config
#   scripts/build-onnxruntime.sh models    after a change to android/ocr/*.onnx: converts
#                                          them to the app's assets/ocr/*.ort and rewrites
#                                          the operator list; then run `android` again
#
# The app loads only ORT-format models (a minimal build has no ONNX parser).
# A model that needs an operator the library lacks fails when its session is
# made, so `models` and `android` go together.
#
# Needs Python 3.12 (`brew install python@3.12`), and for `android` CMake,
# Ninja and pkg-config (`brew install cmake ninja pkgconf`), the Android SDK
# and NDK (scripts/env.sh). ONNX Runtime's build fetches its own C++
# dependencies through vcpkg, from Microsoft's package cache. About 10 minutes.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
. scripts/env.sh

# The release and the commit its tag names. Both are checked: a moved tag
# stops the build. The Python package converting the models is the same
# release, so the models' format matches the library.
version=1.32.0
commit=fab30a46491a40f5e4c968b80e8a59acbbb91b53

work=target/onnxruntime
ocr=android/ocr
config=$ocr/required_operators_and_types.config
assets=android/vault/src/main/assets/ocr
aar=bindings/android/onnxruntime-android-$version-ocr.aar
python=${PYTHON:-python3.12}

venv() {
  if [ ! -x "$work/venv/bin/python" ]; then
    mkdir -p "$work"
    "$python" -m venv "$work/venv"
  fi
  "$work/venv/bin/pip" install -q --disable-pip-version-check \
    "onnxruntime==$version" onnx==1.24.0 flatbuffers==26.12.11 numpy==2.5.5
}

models() {
  venv
  rm -rf "$work/models"
  mkdir -p "$work/models"
  cp "$ocr"/*.onnx "$work/models/"
  # Run outside the source tree: its onnxruntime/ folder would shadow the package.
  (cd "$work" && venv/bin/python -m onnxruntime.tools.convert_onnx_models_to_ort models \
    --optimization_style Fixed --target_platform arm --enable_type_reduction)
  for m in "$work"/models/*.ort; do cp "$m" "$assets/"; echo "$assets/$(basename "$m")"; done
  {
    echo "# The operators and types the models in android/ocr use once ONNX Runtime"
    echo "# $version converts them. Written by scripts/build-onnxruntime.sh models; do not edit."
    grep -v '^#' "$work/models/required_operators_and_types.config"
  } > "$config"
  echo "$config"
}

android() {
  src=$work/src
  if [ ! -d "$src/.git" ] || [ "$(git -C "$src" rev-parse HEAD)" != "$commit" ]; then
    rm -rf "$src"
    mkdir -p "$work"
    git clone -q --depth 1 --branch "v$version" --recurse-submodules --shallow-submodules \
      https://github.com/microsoft/onnxruntime "$src"
  fi
  if [ "$(git -C "$src" rev-parse HEAD)" != "$commit" ]; then
    echo "onnxruntime v$version is not commit $commit" >&2
    exit 1
  fi
  venv
  # Minimal build (ORT-format models only), CPU only, no telemetry (the
  # default off a Windows build), no RTTI or exceptions, and only the kernels
  # and types the models use.
  cat > "$work/settings.json" <<EOF
{
  "build_abis": ["arm64-v8a", "x86_64"],
  "android_min_sdk_version": 31,
  "android_target_sdk_version": 36,
  "build_params": [
    "--enable_lto", "--android", "--parallel", "--cmake_generator=Ninja",
    "--build_java", "--build_shared_lib",
    "--minimal_build", "--disable_rtti", "--disable_ml_ops", "--disable_exceptions",
    "--enable_reduced_operator_type_support", "--skip_tests"
  ]
}
EOF
  (cd "$src" && PATH="$root/$work/venv/bin:$PATH" python tools/ci_build/github/android/build_aar_package.py \
    "$root/$work/settings.json" --build_dir "$root/$work/build" \
    --android_sdk_path "$ANDROID_HOME" --android_ndk_path "$ANDROID_NDK_HOME" \
    --include_ops_by_config "$root/$config")
  mkdir -p bindings/android
  cp "$work/build/aar_out/Release/com/microsoft/onnxruntime/onnxruntime-android/$version/onnxruntime-android-$version.aar" "$aar"
  echo "$aar"
}

case "${1:-android}" in
  android) android ;;
  models) models ;;
  *) echo "usage: $0 [android|models]" >&2; exit 2 ;;
esac
