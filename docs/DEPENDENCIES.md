# Third-party dependencies

What each Vulti build ships besides its own code, with exact versions, and
what known vulnerabilities in them mean for Vulti. The site's short version
is the "Open-source components" topic in site/docs.html.

Taken on 5 December 2026 from commit `ee1767ac`. The Rust lists come from
`Cargo.lock`, the Go list from the module list embedded in the built
libtailcat, the Android list from the release APK, and the desktop list
from Gradle's resolved runtime classpath. "Regenerating", at the end, has
the commands.

## What each build contains

| Build | Rust core | libtailcat (Go) | JVM libraries | Other |
|---|---|---|---|---|
| iPhone, Mac | yes | yes | | Apple's frameworks only: no Swift packages, CocoaPods or Carthage |
| Android | yes | yes | 80 (AndroidX, Kotlin, JNA, ZXing, ONNX Runtime) | ONNX Runtime is our own build (scripts/build-onnxruntime.sh) |
| Windows, Linux | yes | yes | 110 (Compose Desktop, JNA, jmdns, dbus-java, PDFBox) | `vulti-relay`, a bundled Java 17 runtime |
| Browser extension | | | | none: plain JavaScript |

Every app also has libvulti_net (iroh, on trial beside tailcat; its own
section below), when it was built for that system.

The Rust core (`vulti-ffi`, which wraps `vulti-core`) and libtailcat are the
same code in every app. Each Apple extension (AutoFill, Share) links its own
static copy of the core.

## Rust core

Direct dependencies of `vulti-core`:

- Elliptic curves and hashing (RustCrypto): `p256` 0.14, `p384` 0.14,
  `sha2`, `sha1`, `hkdf`, `hmac`, `chacha20poly1305`
  (`sha2` 0.11, `sha1` 0.11, `hkdf` 0.13 and `hmac` 0.13, which use the
  processor's SHA instructions where it has them; `frost-ed25519` brings
  `sha2` 0.10 for itself)
- Post-quantum (Cryspen, formally verified): `libcrux-ml-kem` 0.0.12
  (ML-KEM-768), `libcrux-ml-dsa` 0.0.12 (ML-DSA-65)
- Ed25519 for SSH keys two devices sign with (SPEC 6.31):
  `curve25519-dalek` 5.1 (the signing root's shares and dealings) and
  `frost-ed25519` 3.0 (Zcash Foundation; FROST, RFC 9591), which brings
  `frost-core`, its own `curve25519-dalek` 4.1 and `rand_core` 0.6. It is
  built without its `serialization` feature, so `postcard` and `heapless`
  are not in the build
- `rand_core` 0.10 and `getrandom` 0.4 (the core's `OsRng`), `zeroize`
- `serde`, `serde_json`, `psl` (public-suffix list), `base32`, `hex`,
  `thiserror`

`vulti-ffi` adds `uniffi` 0.33 (Mozilla), which generates the Swift and
Kotlin bindings. Tests only: `ciborium`, RustCrypto's `ml-kem` and
`ml-dsa`, which cross-check libcrux, and `ed25519-dalek`, which checks
the FROST signatures as plain Ed25519.

<details>
<summary>All 136 crates the core depends on</summary>

This includes macro crates that run only in the compiler (`syn`, `quote`,
`proc-macro2`, `serde_derive`, `thiserror-impl` and uniffi's macros with
the `toml` and `cargo_metadata` crates they read), so somewhat fewer end up
in the binary.

| Crate | Version |
|---|---|
| `aead` | 0.5.2 |
| `anyhow` | 1.0.105 |
| `async-trait` | 0.1.92 |
| `autocfg` | 1.5.1 |
| `base16ct` | 1.0.0 |
| `base32` | 0.5.1 |
| `base64ct` | 1.8.3 |
| `bitflags` | 2.13.2 |
| `block-buffer` | 0.10.4 |
| `block-buffer` | 0.12.1 |
| `byteorder` | 1.5.1 |
| `bytes` | 1.12.2 |
| `camino` | 1.2.6 |
| `cargo-platform` | 0.3.3 |
| `cargo_metadata` | 0.23.1 |
| `cfg-if` | 1.0.5 |
| `chacha20` | 0.9.1 |
| `chacha20poly1305` | 0.10.1 |
| `cipher` | 0.4.4 |
| `cmov` | 0.5.4 |
| `const-crc32-nostd` | 1.3.1 |
| `const-oid` | 0.10.3 |
| `cpubits` | 0.1.1 |
| `cpufeatures` | 0.2.17 |
| `cpufeatures` | 0.3.1 |
| `crypto-bigint` | 0.7.11 |
| `crypto-common` | 0.1.7 |
| `crypto-common` | 0.2.2 |
| `ctutils` | 0.4.8 |
| `curve25519-dalek` | 4.1.3 |
| `curve25519-dalek` | 5.1.0 |
| `der` | 0.8.3 |
| `derive-getters` | 0.5.0 |
| `digest` | 0.10.7 |
| `digest` | 0.11.3 |
| `document-features` | 0.2.12 |
| `ecdsa` | 0.17.0 |
| `either` | 1.19.0 |
| `elliptic-curve` | 0.14.3 |
| `equivalent` | 1.0.3 |
| `errno` | 0.3.15 |
| `fastrand` | 2.5.0 |
| `ff` | 0.14.0 |
| `frost-core` | 3.0.0 |
| `frost-ed25519` | 3.0.0 |
| `frost-rerandomized` | 3.0.0 |
| `fs-err` | 3.3.2 |
| `generic-array` | 0.14.7 |
| `getrandom` | 0.2.17 |
| `getrandom` | 0.4.3 |
| `group` | 0.14.0 |
| `hash2curve` | 0.14.0 |
| `hashbrown` | 0.17.2 |
| `heck` | 0.5.0 |
| `hex` | 0.4.3 |
| `hkdf` | 0.13.0 |
| `hmac` | 0.13.0 |
| `hybrid-array` | 0.4.15 |
| `indexmap` | 2.14.2 |
| `inout` | 0.1.4 |
| `itertools` | 0.14.0 |
| `itoa` | 1.0.19 |
| `libc` | 0.2.191 |
| `libcrux-intrinsics` | 0.0.10 |
| `libcrux-macros` | 0.0.4 |
| `libcrux-ml-dsa` | 0.0.12 |
| `libcrux-ml-kem` | 0.0.12 |
| `libcrux-platform` | 0.0.4 |
| `libcrux-secrets` | 0.0.8 |
| `libcrux-sha3` | 0.0.12 |
| `libcrux-traits` | 0.0.10 |
| `litrs` | 1.1.0 |
| `memchr` | 2.8.3 |
| `num-traits` | 0.2.19 |
| `once_cell` | 1.21.4 |
| `opaque-debug` | 0.3.1 |
| `p256` | 0.14.0 |
| `p384` | 0.14.0 |
| `pem-rfc7468` | 1.0.0 |
| `pkcs8` | 0.11.0 |
| `poly1305` | 0.8.0 |
| `primefield` | 0.14.0 |
| `primeorder` | 0.14.0 |
| `proc-macro2` | 1.0.107 |
| `psl` | 2.1.265 |
| `psl-types` | 2.0.11 |
| `quote` | 1.0.47 |
| `rand` | 0.10.4 |
| `rand_core` | 0.10.1 |
| `rand_core` | 0.6.4 |
| `rfc6979` | 0.6.0 |
| `rustc_version` | 0.4.1 |
| `rustix` | 1.1.6 |
| `sec1` | 0.8.1 |
| `semver` | 1.0.28 |
| `serde` | 1.0.229 |
| `serde_core` | 1.0.229 |
| `serde_derive` | 1.0.229 |
| `serde_json` | 1.0.154 |
| `serde_spanned` | 1.1.3 |
| `serdect` | 0.4.3 |
| `sha1` | 0.11.0 |
| `sha2` | 0.10.9 |
| `sha2` | 0.11.3 |
| `signature` | 3.0.0 |
| `siphasher` | 1.0.4 |
| `spki` | 0.8.1 |
| `static_assertions` | 1.1.0 |
| `subtle` | 2.6.1 |
| `syn` | 2.0.119 |
| `syn` | 3.0.10 |
| `tempfile` | 3.27.0 |
| `thiserror` | 1.0.69 |
| `thiserror` | 2.0.21 |
| `thiserror-impl` | 1.0.69 |
| `thiserror-impl` | 2.0.21 |
| `toml` | 1.2.3+spec-1.1.0 |
| `toml_datetime` | 1.1.3+spec-1.1.0 |
| `toml_parser` | 1.1.7+spec-1.1.0 |
| `toml_writer` | 1.2.0+spec-1.1.0 |
| `typenum` | 1.20.1 |
| `unicode-ident` | 1.0.27 |
| `uniffi` | 0.33.0 |
| `uniffi_core` | 0.33.0 |
| `uniffi_internal_macros` | 0.33.0 |
| `uniffi_macros` | 0.33.0 |
| `uniffi_meta` | 0.33.0 |
| `uniffi_pipeline` | 0.33.0 |
| `universal-hash` | 0.5.1 |
| `version_check` | 0.9.5 |
| `visibility` | 0.1.1 |
| `winnow` | 1.0.5 |
| `wnaf` | 0.14.1 |
| `zeroize` | 1.9.2 |
| `zeroize_derive` | 1.5.0 |
| `zmij` | 1.0.23 |

</details>

Also in `Cargo.lock` but not in the tree above: build scripts, uniffi's
code generator, other versions pulled in at build time, and crates that
appear only on other targets: `autocfg` 1.5.1, `bindgen` 0.73.2, `cc` 1.12.0, `cexpr` 0.6.0, `chacha20` 0.10.2, `clang-sys` 1.9.1, `core-models` 0.0.7, `crabgrind` 0.4.0, `fiat-crypto` 0.3.0, `find-msvc-tools` 0.1.16, `glob` 0.3.4, `hax-lib` 0.3.7, `hax-lib` 0.4.2, `hax-lib-macros` 0.3.7, `hax-lib-macros` 0.4.2, `hax-lib-macros-types` 0.3.7, `hax-lib-macros-types` 0.4.2, `libloading` 0.8.9, `linux-raw-sys` 0.12.1, `log` 0.4.35, `minimal-lexical` 0.2.1, `nom` 7.1.3, `num-bigint` 0.4.8, `num-integer` 0.1.47, `pastey` 0.2.3, `pkg-config` 0.3.34, `prettyplease` 0.3.0, `proc-macro-error-attr2` 2.0.0, `proc-macro-error2` 2.0.1, `r-efi` 6.0.0, `regex` 1.13.2, `regex-automata` 0.4.19, `regex-syntax` 0.8.12, `rustc-hash` 2.1.3, `rustversion` 1.0.23, `shlex` 2.0.1, `uuid` 1.29.3, `version_check` 0.9.5, `wasi` 0.11.1+wasi-snapshot-preview1, `windows-link` 0.2.1, `windows-sys` 0.61.2.

## vulti-relay (Windows and Linux)

The browser's native-messaging host (and, as `vulti-relay mcp`, the
agents' connection to the app) uses `serde_json` on every system: `itoa`
1.0.19, `memchr` 2.8.3, `serde_core` 1.0.229, `serde_json` 1.0.154, `zmij`
1.0.23. On Windows it also uses `uds_windows` for Unix sockets. All of
them: `bitflags` 2.13.2, `cfg-if` 1.0.5, `errno` 0.3.15, `fastrand` 2.5.0, `getrandom` 0.4.3, `itoa` 1.0.19, `libc` 0.2.191, `linux-raw-sys` 0.12.1, `memchr` 2.8.3, `memoffset` 0.9.1, `once_cell` 1.21.4, `proc-macro2` 1.0.107, `quote` 1.0.47, `r-efi` 6.0.0, `rustix` 1.1.6, `serde` 1.0.229, `serde_core` 1.0.229, `serde_derive` 1.0.229, `serde_json` 1.0.154, `syn` 3.0.10, `tempfile` 3.27.0, `uds_windows` 1.2.1, `unicode-ident` 1.0.27, `windows-link` 0.2.1, `windows-sys` 0.61.2, `zmij` 1.0.23.

## libtailcat (Go)

[tailcat](https://github.com/tailscale/tailcat) v0.8.0
(`b9491c13c63925af4119aca70bd21b1691ff3d5b`, BSD-3-Clause), built by
scripts/build-tailcat.sh with Go 1.27.4 and tailcat's
`build-tags.txt`, which leaves out most of Tailscale's optional features
(`ts_omit_*`).

| Module | Version |
|---|---|
| `github.com/anmitsu/go-shlex` | v0.0.0-20200514113438-38f4b401e2be |
| `github.com/coder/websocket` | v1.8.15 |
| `github.com/creack/pty` | v1.1.24 |
| `github.com/fxamacker/cbor/v2` | v2.9.3 |
| `github.com/gaissmai/bart` | v0.29.0 |
| `github.com/go-json-experiment/json` | v0.0.0-20260820222146-c27c302e5fc3 |
| `github.com/golang/groupcache` | v0.0.0-20241129210726-2c02b8208cf8 |
| `github.com/google/btree` | v1.1.3 |
| `github.com/klauspost/compress` | v1.20.2 |
| `github.com/kr/fs` | v0.1.0 |
| `github.com/pkg/sftp` | v1.13.11 |
| `github.com/tailscale/certstore` | v0.1.1-0.20260409135935-3638fb84b77d |
| `github.com/tailscale/gliderssh` | v0.3.4-0.20261026144310-31f7cf365d3a |
| `github.com/tailscale/wireguard-go` | v0.0.0-20261117232807-a1800e9c5305 |
| `github.com/u-root/u-root` | v0.16.0 |
| `github.com/x448/float16` | v0.8.4 |
| `go4.org/mem` | v0.0.0-20240501181205-ae6ca9944745 |
| `go4.org/netipx` | v0.0.0-20260823151212-3075585bcbeb |
| `golang.org/x/crypto` | v0.59.0 |
| `golang.org/x/exp` | v0.0.0-20260908205506-85c1c2202aba |
| `golang.org/x/net` | v0.62.0 |
| `golang.org/x/sys` | v0.50.0 |
| `golang.org/x/term` | v0.48.0 |
| `golang.org/x/text` | v0.44.0 |
| `golang.org/x/time` | v0.16.0 |
| `gvisor.dev/gvisor` | v0.0.0-20261117040555-0303b2605d5e |
| `tailscale.com` | v1.105.0-pre.0.20261118173401-6a92f86aceb2 |

The SSH, SFTP and terminal modules (`gliderssh`, `pkg/sftp`, `kr/fs`,
`creack/pty`, `u-root`, `go-shlex`) are linked although Vulti does not use
them. They are dead code unless something calls them, but they add size and
are worth removing with a build tag if tailcat offers one.

## libvulti_net (Rust, on trial)

`crates/vulti-net`: the same connections as tailcat's over
[iroh](https://github.com/n0-computer/iroh) 1.7.0 (MIT or Apache-2.0),
on trial beside it (APP-PROTOCOL.md "Over iroh"). It is a crate of its own
with its own lock file (`crates/vulti-net/Cargo.lock`), so none of this is
in the core's `Cargo.lock`, and none of it touches a key or a vault: it
carries the same sealed frames tailcat does. Added 17 December 2026; not
yet checked against the vulnerability databases ("Known vulnerabilities"
covers the lists above only).

iroh is built without its `metrics` and `portmapper` features. About 240
crates are linked (239 on the Mac, 242 on Android). The ones that matter
most:

- `iroh`, `iroh-base`, `iroh-relay` 1.7.0, and `noq`, `noq-proto` 1.7.0
  (iroh's QUIC)
- TLS: `rustls` 0.23.48 with `ring` 0.17.14, and ML-KEM in the key
  exchange; relays are checked against `webpki-roots` 1.0.12.
  `rustls-platform-verifier` 0.7.1 is compiled in through `reqwest` but
  iroh gives `reqwest` its own TLS settings
- `tokio` 1.54.1, `hyper` 1.13.1, `reqwest` 0.13.5, `tokio-websockets`
  0.13.3 (the relay connection)
- `ed25519-dalek` 3.0.0 (the endpoint's identity)
- `netwatch` 0.20.3 and `n0-dns-resolver` 0.1.2 (the network's interfaces
  and name servers); on Android also `jni` and `ndk-context` 0.1.1, for
  reading the name servers through the app's context

## Android

Direct dependencies (android/vault/build.gradle.kts):

- `net.java.dev.jna:jna` 5.17.0 (calls the Rust core)
- `com.google.zxing:core` 3.5.3 (QR codes)
- ONNX Runtime 1.32.0 (Scan card and Scan ID text reading, on the device;
  MIT), built from source by scripts/build-onnxruntime.sh: the `v1.32.0`
  tag at commit `fab30a46491a40f5e4c968b80e8a59acbbb91b53`, checked on every
  build, into bindings/android/onnxruntime-android-1.32.0-ocr.aar. Not the
  Maven package `com.microsoft.onnxruntime:onnxruntime-android`, which
  carries every operator (36.3 MB per ABI). Ours is a minimal build with only
  the operators and types the two models use
  (android/ocr/required_operators_and_types.config): 3.1 MB for arm64. It is
  CPU only, without telemetry (no `ai.onnxruntime.TelemetryInitializer` or
  any other telemetry code is in it), RTTI or C++ exceptions. Its C++
  dependencies (Abseil, protobuf, flatbuffers, Eigen and others pinned by
  ONNX Runtime's `cmake/vcpkg.json` and `cmake/deps.txt`) are built in with
  it; the build fetches them through vcpkg. For Android 12 (SDK 31) and up,
  arm64-v8a and x86_64.
- PaddleOCR's PP-OCRv3 English models (Apache-2.0), RapidOCR's ONNX
  conversions of PaddleOCR's official models from
  huggingface.co/SWHL/RapidOCR (converting the official models ourselves is
  still to do). The sources are in android/ocr; the app carries them as
  `det.ort` and `rec.ort` in android/vault/src/main/assets/ocr, converted by
  ONNX Runtime 1.32.0's own tool (`scripts/build-onnxruntime.sh models`, the
  `onnxruntime` 1.32.0 Python package from PyPI), which gives the same
  outputs as the sources:
  - `det.onnx` (`en_PP-OCRv3_det_infer.onnx`), SHA-256
    `f139598bc2af4e4b6fe98dec11574e30edfdd91fc94ac1425c18ace3bd5a866b`
  - `rec.onnx` (`en_PP-OCRv3_rec_infer.onnx`), SHA-256
    `ef7abd8bd3629ae57ea2c28b425c1bd258a871b93fd2fe7c433946ade9b5d9ea`
  - `en_dict.txt`, from PaddleOCR's `ppocr/utils/en_dict.txt` on GitHub,
    SHA-256
    `5662df9d2d03f0e8ca0d3b0649d6acbab904b6a14b3d3521463c71c37c668ce3`
- `androidx.biometric:biometric` 1.1.0, `androidx.credentials:credentials`
  1.6.0 (passkeys, without Play services), `androidx.camera` 1.4.2,
  `androidx.activity` 1.12.4, `androidx.fragment` 1.8.5
- Jetpack Compose (BOM 2026.06.01) with Material 3

<details>
<summary>All AndroidX and Kotlin libraries in the release APK</summary>

| Library | Version |
|---|---|
| `androidx.activity:activity` | 1.12.4 |
| `androidx.activity:activity-compose` | 1.12.4 |
| `androidx.activity:activity-ktx` | 1.12.4 |
| `androidx.annotation:annotation-experimental` | 1.4.1 |
| `androidx.appcompat:appcompat` | 1.2.0 |
| `androidx.appcompat:appcompat-resources` | 1.2.0 |
| `androidx.arch.core:core-runtime` | task |
| `androidx.autofill:autofill` | 1.0.0 |
| `androidx.biometric:biometric` | 1.1.0 |
| `androidx.camera:camera-camera2` | 1.4.2 |
| `androidx.camera:camera-core` | 1.4.2 |
| `androidx.camera:camera-lifecycle` | 1.4.2 |
| `androidx.camera:camera-video` | 1.4.2 |
| `androidx.camera:camera-view` | 1.4.2 |
| `androidx.compose.animation:animation` | 1.11.4 |
| `androidx.compose.animation:animation-core` | 1.11.4 |
| `androidx.compose.foundation:foundation` | 1.11.4 |
| `androidx.compose.foundation:foundation-layout` | 1.11.4 |
| `androidx.compose.material3:material3` | 1.4.0 |
| `androidx.compose.material:material-ripple` | 1.11.4 |
| `androidx.compose.runtime:runtime` | 1.11.4 |
| `androidx.compose.runtime:runtime-annotation` | 1.11.4 |
| `androidx.compose.runtime:runtime-retain` | 1.11.4 |
| `androidx.compose.runtime:runtime-saveable` | 1.11.4 |
| `androidx.compose.ui:ui` | 1.11.4 |
| `androidx.compose.ui:ui-geometry` | 1.11.4 |
| `androidx.compose.ui:ui-graphics` | 1.11.4 |
| `androidx.compose.ui:ui-text` | 1.11.4 |
| `androidx.compose.ui:ui-unit` | 1.11.4 |
| `androidx.compose.ui:ui-util` | 1.11.4 |
| `androidx.core:core` | 1.16.0 |
| `androidx.core:core-ktx` | 1.16.0 |
| `androidx.core:core-viewtree` | 1.0.0 |
| `androidx.credentials:credentials` | 1.6.0 |
| `androidx.cursoradapter:cursoradapter` | 1.0.0 |
| `androidx.customview:customview` | 1.0.0 |
| `androidx.customview:customview-poolingcontainer` | 1.0.0 |
| `androidx.documentfile:documentfile` | 1.0.0 |
| `androidx.drawerlayout:drawerlayout` | 1.0.0 |
| `androidx.dynamicanimation:dynamicanimation` | 1.0.0 |
| `androidx.emoji2:emoji2` | 1.4.0 |
| `androidx.exifinterface:exifinterface` | 1.3.2 |
| `androidx.fragment:fragment` | 1.8.5 |
| `androidx.graphics:graphics-path` | 1.0.1 |
| `androidx.interpolator:interpolator` | 1.0.0 |
| `androidx.legacy:legacy-support-core-utils` | 1.0.0 |
| `androidx.lifecycle:lifecycle-livedata` | 2.9.4 |
| `androidx.lifecycle:lifecycle-livedata-core` | 2.9.4 |
| `androidx.lifecycle:lifecycle-livedata-core-ktx` | 2.9.4 |
| `androidx.lifecycle:lifecycle-process` | 2.9.4 |
| `androidx.lifecycle:lifecycle-runtime` | 2.9.4 |
| `androidx.lifecycle:lifecycle-runtime-compose` | 2.9.4 |
| `androidx.lifecycle:lifecycle-runtime-ktx` | 2.9.4 |
| `androidx.lifecycle:lifecycle-viewmodel` | 2.9.4 |
| `androidx.lifecycle:lifecycle-viewmodel-ktx` | 2.9.4 |
| `androidx.lifecycle:lifecycle-viewmodel-savedstate` | 2.9.4 |
| `androidx.loader:loader` | 1.0.0 |
| `androidx.localbroadcastmanager:localbroadcastmanager` | 1.0.0 |
| `androidx.navigationevent:navigationevent` | 1.0.2 |
| `androidx.navigationevent:navigationevent-compose` | 1.0.2 |
| `androidx.print:print` | 1.0.0 |
| `androidx.profileinstaller:profileinstaller` | 1.4.0 |
| `androidx.savedstate:savedstate` | 1.3.2 |
| `androidx.savedstate:savedstate-compose` | 1.3.2 |
| `androidx.savedstate:savedstate-ktx` | 1.3.2 |
| `androidx.startup:startup-runtime` | 1.1.1 |
| `androidx.tracing:tracing` | 1.2.0 |
| `androidx.tracing:tracing-ktx` | 1.2.0 |
| `androidx.transition:transition` | 1.6.0 |
| `androidx.vectordrawable:vectordrawable` | 1.1.0 |
| `androidx.vectordrawable:vectordrawable-animated` | 1.1.0 |
| `androidx.versionedparcelable:versionedparcelable` | 1.1.1 |
| `androidx.viewpager:viewpager` | 1.0.0 |
| `androidx.window:window` | 1.5.0 |
| `androidx.window:window-core` | 1.5.0 |
| `kotlinx:coroutines_android` | 1.9.0 |
| `kotlinx:coroutines_core` | 1.9.0 |

</details>

`biometric` 1.1.0 brings `appcompat`, `legacy-support-core-utils` and an
old `fragment`, which the build overrides. A newer `biometric` would drop
some of them.

## Windows and Linux

Direct dependencies (desktop/build.gradle.kts): Compose Multiplatform
Desktop 1.12.2 with Material 3, `kotlinx-coroutines` 1.10.2 (core and
Swing), `jna` and `jna-platform` 5.17.0, `zxing` 3.5.3, `jmdns` 3.6.5
(local network discovery), `pdfbox` 3.0.8 with `fontbox` and `pdfbox-io`
(Apache-2.0; draws a PDF file's pages in memory, with no decrypted copy on
disk), and on Linux `dbus-java` 5.2.2 (core and Unix-socket transport).
PDFBox is the one parser here for a complex format that can come from
someone else, such as a PDF in a shared vault, so keep it current. The
installers and `vulti-agent` archives bundle a Java 17 runtime from the
JDK that builds them (Temurin 17 in CI). The agent uses `jlink` to include
only the required modules. See `agentImage` in `desktop/build.gradle.kts`.

<details>
<summary>All 110 libraries on the runtime classpath</summary>

| Library | Version |
|---|---|
| `androidx.annotation:annotation-jvm` | 1.9.1 |
| `androidx.annotation:annotation` | 1.9.1 |
| `androidx.arch.core:core-common` | 2.2.0 |
| `androidx.collection:collection-jvm` | 1.5.0 |
| `androidx.collection:collection` | 1.5.0 |
| `androidx.compose.runtime:runtime-annotation-jvm` | 1.12.1 |
| `androidx.compose.runtime:runtime-annotation` | 1.12.1 |
| `androidx.compose.runtime:runtime-desktop` | 1.12.1 |
| `androidx.compose.runtime:runtime-retain-desktop` | 1.12.1 |
| `androidx.compose.runtime:runtime-retain` | 1.12.1 |
| `androidx.compose.runtime:runtime-saveable-desktop` | 1.12.1 |
| `androidx.compose.runtime:runtime-saveable` | 1.12.1 |
| `androidx.compose.runtime:runtime` | 1.12.1 |
| `androidx.lifecycle:lifecycle-common-jvm` | 2.11.0 |
| `androidx.lifecycle:lifecycle-common` | 2.11.0 |
| `androidx.lifecycle:lifecycle-runtime-compose-desktop` | 2.11.0 |
| `androidx.lifecycle:lifecycle-runtime-compose` | 2.11.0 |
| `androidx.lifecycle:lifecycle-runtime-desktop` | 2.11.0 |
| `androidx.lifecycle:lifecycle-runtime` | 2.11.0 |
| `androidx.lifecycle:lifecycle-viewmodel-compose-desktop` | 2.11.0 |
| `androidx.lifecycle:lifecycle-viewmodel-compose` | 2.11.0 |
| `androidx.lifecycle:lifecycle-viewmodel-desktop` | 2.11.0 |
| `androidx.lifecycle:lifecycle-viewmodel-savedstate-desktop` | 2.11.0 |
| `androidx.lifecycle:lifecycle-viewmodel-savedstate` | 2.11.0 |
| `androidx.lifecycle:lifecycle-viewmodel` | 2.11.0 |
| `androidx.navigationevent:navigationevent-compose-desktop` | 1.1.1 |
| `androidx.navigationevent:navigationevent-compose` | 1.1.1 |
| `androidx.navigationevent:navigationevent-desktop` | 1.1.1 |
| `androidx.navigationevent:navigationevent` | 1.1.1 |
| `androidx.savedstate:savedstate-compose-desktop` | 1.4.0 |
| `androidx.savedstate:savedstate-compose` | 1.4.0 |
| `androidx.savedstate:savedstate-desktop` | 1.4.0 |
| `androidx.savedstate:savedstate` | 1.4.0 |
| `com.github.hypfvieh:dbus-java-core` | 5.2.2 |
| `com.github.hypfvieh:dbus-java-transport-native-unixsocket` | 5.2.2 |
| `com.google.zxing:core` | 3.5.3 |
| `commons-logging:commons-logging` | 1.4.0 |
| `net.java.dev.jna:jna-platform` | 5.17.0 |
| `net.java.dev.jna:jna` | 5.17.0 |
| `org.apache.pdfbox:fontbox` | 3.0.8 |
| `org.apache.pdfbox:pdfbox-io` | 3.0.8 |
| `org.apache.pdfbox:pdfbox` | 3.0.8 |
| `org.jetbrains.androidx.lifecycle:lifecycle-common` | 2.9.6 |
| `org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose-desktop` | 2.9.6 |
| `org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose` | 2.9.6 |
| `org.jetbrains.androidx.lifecycle:lifecycle-runtime` | 2.9.6 |
| `org.jetbrains.androidx.navigationevent:navigationevent-compose-desktop` | 1.1.0 |
| `org.jetbrains.androidx.navigationevent:navigationevent-compose` | 1.1.0 |
| `org.jetbrains.androidx.savedstate:savedstate-compose-desktop` | 1.3.6 |
| `org.jetbrains.androidx.savedstate:savedstate-compose` | 1.3.6 |
| `org.jetbrains.androidx.savedstate:savedstate` | 1.3.6 |
| `org.jetbrains.compose.animation:animation-core-desktop` | 1.12.2 |
| `org.jetbrains.compose.animation:animation-core` | 1.12.2 |
| `org.jetbrains.compose.animation:animation-desktop` | 1.12.2 |
| `org.jetbrains.compose.animation:animation` | 1.12.2 |
| `org.jetbrains.compose.annotation-internal:annotation` | 1.9.1 |
| `org.jetbrains.compose.collection-internal:collection` | 1.9.1 |
| `org.jetbrains.compose.desktop:desktop-jvm-macos-arm64` | 1.12.2 |
| `org.jetbrains.compose.desktop:desktop-jvm` | 1.12.2 |
| `org.jetbrains.compose.desktop:desktop` | 1.12.2 |
| `org.jetbrains.compose.foundation:foundation-desktop` | 1.12.2 |
| `org.jetbrains.compose.foundation:foundation-layout-desktop` | 1.12.2 |
| `org.jetbrains.compose.foundation:foundation-layout` | 1.12.2 |
| `org.jetbrains.compose.foundation:foundation` | 1.12.2 |
| `org.jetbrains.compose.material3:material3-desktop` | 1.9.0 |
| `org.jetbrains.compose.material3:material3` | 1.9.0 |
| `org.jetbrains.compose.material:material-desktop` | 1.12.2 |
| `org.jetbrains.compose.material:material-ripple-desktop` | 1.12.2 |
| `org.jetbrains.compose.material:material-ripple` | 1.12.2 |
| `org.jetbrains.compose.material:material` | 1.12.2 |
| `org.jetbrains.compose.runtime:runtime-desktop` | 1.12.2 |
| `org.jetbrains.compose.runtime:runtime-saveable-desktop` | 1.12.2 |
| `org.jetbrains.compose.runtime:runtime-saveable` | 1.12.2 |
| `org.jetbrains.compose.runtime:runtime` | 1.12.2 |
| `org.jetbrains.compose.ui:ui-backhandler-desktop` | 1.12.2 |
| `org.jetbrains.compose.ui:ui-backhandler` | 1.12.2 |
| `org.jetbrains.compose.ui:ui-desktop` | 1.12.2 |
| `org.jetbrains.compose.ui:ui-geometry-desktop` | 1.12.2 |
| `org.jetbrains.compose.ui:ui-geometry` | 1.12.2 |
| `org.jetbrains.compose.ui:ui-graphics-desktop` | 1.12.2 |
| `org.jetbrains.compose.ui:ui-graphics` | 1.12.2 |
| `org.jetbrains.compose.ui:ui-text-desktop` | 1.12.2 |
| `org.jetbrains.compose.ui:ui-text` | 1.12.2 |
| `org.jetbrains.compose.ui:ui-tooling-preview-desktop` | 1.12.2 |
| `org.jetbrains.compose.ui:ui-tooling-preview` | 1.12.2 |
| `org.jetbrains.compose.ui:ui-unit-desktop` | 1.12.2 |
| `org.jetbrains.compose.ui:ui-unit` | 1.12.2 |
| `org.jetbrains.compose.ui:ui-util-desktop` | 1.12.2 |
| `org.jetbrains.compose.ui:ui-util` | 1.12.2 |
| `org.jetbrains.compose.ui:ui` | 1.12.2 |
| `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.21 |
| `org.jetbrains.kotlinx:atomicfu-jvm` | 0.28.0 |
| `org.jetbrains.kotlinx:atomicfu` | 0.28.0 |
| `org.jetbrains.kotlinx:kotlinx-coroutines-bom` | 1.10.2 |
| `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.2 |
| `org.jetbrains.kotlinx:kotlinx-coroutines-core` | 1.10.2 |
| `org.jetbrains.kotlinx:kotlinx-coroutines-swing` | 1.10.2 |
| `org.jetbrains.kotlinx:kotlinx-datetime-jvm` | 0.7.1 |
| `org.jetbrains.kotlinx:kotlinx-datetime` | 0.7.1 |
| `org.jetbrains.kotlinx:kotlinx-serialization-bom` | 1.7.3 |
| `org.jetbrains.kotlinx:kotlinx-serialization-core-jvm` | 1.7.3 |
| `org.jetbrains.kotlinx:kotlinx-serialization-core` | 1.7.3 |
| `org.jetbrains.runtime:jbr-api` | 1.9.0 |
| `org.jetbrains.skiko:skiko-awt-runtime-macos-arm64` | 0.150.2 |
| `org.jetbrains.skiko:skiko-awt` | 0.150.2 |
| `org.jetbrains.skiko:skiko` | 0.150.2 |
| `org.jetbrains:annotations` | 23.0.0 |
| `org.jmdns:jmdns` | 3.6.5 |
| `org.jspecify:jspecify` | 1.0.0 |
| `org.slf4j:slf4j-api` | 2.0.17 |

</details>

## Known vulnerabilities

Checked on 5 December 2026 against [OSV](https://osv.dev), which collects
RustSec, the Go vulnerability database, GitHub advisories and Maven
advisories. All package versions above were queried, including every
version in `Cargo.lock` (the binding generator's crates too) and the Go
standard library 1.27.4. Two advisories match, both for unmaintained
crates that run only at build time. The crates the SSH signing root added
(SPEC 6.31) were checked on 7 December 2026: one more matches, and does
not apply to how Vulti is built. Everything was checked again on
24 December 2026 for 26.6: the new ones are below, and none affects Vulti.

### RUSTSEC-2026-0620: curve25519-dalek AVX-512 backend (no impact)

A scalar multiplication on an attacker-chosen point could give a wrong
result on the AVX-512 backend, in `curve25519-dalek` 1.1.0 to 5.0.0.
`frost-ed25519` 3.0.0 uses 4.1.3, where that backend exists only when
the crate is compiled with a nightly compiler; Vulti is built on stable
Rust, and for arm64 on Apple devices and phones. Vulti's own use is
5.1.0, which has the fix. Move `frost-ed25519` to a release on
`curve25519-dalek` 5.1 or later when there is one.

### RUSTSEC-2026-0173: proc-macro-error2 unmaintained (no impact)

A build-time macro crate that `libcrux` uses through `hax-lib-macros`. It
runs only in the compiler and is not in any app.

### RUSTSEC-2026-0374: basic-toml unmaintained (no impact)

A TOML parser that uniffi's binding generator uses through `askama`, only
with `vulti-ffi`'s `cli` feature (`scripts/build-bindings.sh`). It runs on
the developer's Mac to write bindings/ and is not in any app.

### RUSTSEC-2026-0649, 0650 and 0659: serde_json (no impact, updated)

Published on 6 December 2026, for `serde_json` before 1.0.157; 26.6 has
1.0.154. The first two (RUSTSEC-2026-0649, RUSTSEC-2026-0650: a crafted
text can pass as a raw value, or overflow the stack) need its `raw_value`
feature, which nothing here turns on. The third (RUSTSEC-2026-0659) needs a
map with true/false keys, which Vulti does not read. `Cargo.lock` has
1.0.157 for the next release.

### RUSTSEC-2026-0543: chrono unmaintained (no impact)

iroh's network watcher (`netwatch`) uses it, only in libvulti_net.

### GO-2026-7077: github.com/pkg/sftp (no impact)

A client can crash an SFTP server. libtailcat links the package, and Vulti
starts no SFTP server.

### GO-2026-7051 and GO-2026-7052: golang.org/x/net 0.62.0 (no impact)

A crafted host name, or many trailers through a reverse proxy, can use a lot
of processor time. Vulti runs no reverse proxy, and libtailcat connects only
to relay names from its relay list. tailcat 0.8.0, its latest release, pins
this version: move with its next one.

### Not covered by this check

- Native code in the Android app: ONNX Runtime (our build; watch its
  GitHub security advisories and rebuild on each fix, since no package
  manager brings the fix) and CameraX's native helpers. OSV tracks the Java
  packages, not the C libraries they bundle. Scan card and
  Scan ID read the camera or a photo the user picks; Android's own decoder
  opens the photo, and ONNX Runtime gets only its pixels.
- Skia inside Compose Desktop (`skiko`), the same way.
- The Java runtime bundled with desktop installers and remote agents.
  Rebuild both with the patched JDK after each Java update.
- Apple's and Google's system frameworks, which the OS updates.
- Vulnerabilities not yet published. Run the check again before each
  release.

## Regenerating

```sh
# Rust: linked crates, and everything including build-time
cargo tree -p vulti-ffi -e normal --prefix none | sort -u
cargo tree -p vulti-ffi -e normal,build --target all --prefix none | sort -u
cargo tree -p vulti-relay -e normal --target all --prefix none | sort -u
# Rust: the crates linked into libvulti_net (its own lock file)
(cd crates/vulti-net && cargo tree -e normal --prefix none --target all | sort -u)
# Go: the modules really linked into libtailcat
go version -m target/tailcat/lib/libtailcat.dylib
# Android: AndroidX and Kotlin versions in the release APK
unzip -l android/vault/build/outputs/apk/release/vault-release-unsigned.apk 'META-INF/*.version'
# Windows and Linux
(cd desktop && ./gradlew -q dependencies --configuration runtimeClasspath)
```

Then query OSV with each name and version (`POST
https://api.osv.dev/v1/querybatch`), or use `cargo audit`, `govulncheck` and
`osv-scanner` where installed.
