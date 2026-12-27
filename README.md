<p align="center"><img src="site/logo.png" alt="Vulti" width="96"></p>

# Vulti

Vulti is a password manager with no Vulti account, hosted vault or master
password. Your devices keep encrypted copies and sync with one another.
They can connect locally or across networks. Depending on the build and
settings, tailcat and iroh can contact third-party relays at startup.
Relays can see connection metadata such as network addresses. Vault traffic
is encrypted between devices.

Vulti stores logins, passkeys, one-time codes, files, photos, cards, IDs,
Wi-Fi networks, secure notes and SSH keys. A different valid vault name
opens a decoy after the same unlock steps. On Mac, Vulti can act as an
SSH agent for `ssh` and `git`. It supports a local key (Secure Enclave
when available, with a software fallback) or signing together with a
second Apple device.

Apps: Mac (macOS 14+), iPhone (iOS 17+), Android (12+), Windows (10 1803+,
11) and Linux (x64, arm64), an Apple Watch or Wear OS app that helps its
phone unlock, plus a browser extension for Chromium browsers and Firefox. Not independently audited.

Out now: iPhone on the [App Store](https://apps.apple.com/app/id6851315119),
Android on [Google Play](https://play.google.com/store/apps/details?id=org.vulti.app),
and Windows, Linux and `vulti-agent` on
[GitHub releases](https://github.com/vultisig/vulti/releases/latest). A new
version can reach the stores later than GitHub.

## What a full unlock protects

Full unlock takes two matching shares and the vault data. A single locked
device with only its own share cannot open the full vault.

| Setup | How to open the vault |
|---|---|
| Three devices | Any two devices. Export an optional fourth share in advance to use one device and the emergency key. |
| Two devices | Both devices, or either one and the emergency key made at setup. |
| One device | The device and either the picture key or the QR code with its passphrase. |
| Phone and watch | The phone and its watch, unlocked and nearby, or the phone and the QR code with its passphrase. The watch never holds the vault. |

**Trust the devices you use for setup and unlock.** The creator generates
the complete vault secret. In a two-device setup both devices also handle
the emergency share temporarily. In a normal paired unlock both devices
recover the vault secret in memory and can read the full vault independently
until they lock. Software running on either unlocked device could keep it.
Replacing a device refreshes shares and leaves the vault secret unchanged.

While locked, an approved **Get** can return several matching logins or
items from a separate store protected by the device key. A locked device
can also submit encrypted additions.

**Keep recovery keys separate from your devices.** A backup contains data
and supplies no extra share. If both devices in a two-device vault are
lost, the emergency key and a backup alone cannot recover it. A one-device
vault can be restored without the device using a backup, both recovery
keys and the QR passphrase. See [recovery](https://vulti.org/docs.html#emergency) and [backups](https://vulti.org/docs.html#backup).

## Documentation

- [docs/SPEC.md](docs/SPEC.md): the design: keys, protocols, storage,
  security properties, limitations and open issues.
- [docs/APP-PROTOCOL.md](docs/APP-PROTOCOL.md): the wire protocol between
  the apps (v3) and what each device stores.
- [docs/APP-UI.md](docs/APP-UI.md): every screen, on every platform.
- [Hybrid design](docs/PQ-HYBRID.md) covers key generation, threshold
  unlock and the scope of hybrid encryption.
- [Claims audit](docs/AUDIT.md) describes AI-assisted checks and their limits.
- [Release check](docs/RELEASE-CHECK.md): what is checked before and after
  every release.
- [docs/store/](docs/store): drafts for release: the privacy policy, the
  store listings and review notes, and the third-party notices.
- Per app: [apple/README.md](apple/README.md),
  [android/README.md](android/README.md),
  [desktop/README.md](desktop/README.md),
  [desktop/PLATFORM-TESTING.md](desktop/PLATFORM-TESTING.md).

## Architecture

The apps call a shared Rust core through generated bindings. They handle
protocol sequencing, transport, storage, platform keys and UI.

| Part | Path | What it does |
|---|---|---|
| Core | `crates/vulti-core` | P-384 distributed key generation, threshold ECDH and a separate Shamir key for unlock, resharing, hybrid sealing, the vault log and its merge, the blind quick store, vault slots, pairing handshake, sharing, emergency key (QR and picture), backup, health, passkeys. |
| Bindings | `crates/vulti-ffi` → `bindings/` | The Swift and Kotlin API (UniFFI 0.33). The generated sources are in git; the native libraries are built by the scripts. |
| Browser relay | `crates/vulti-relay` | The Windows and Linux app's native-messaging host for the extension, and (`vulti-relay mcp`) its MCP server for AI agents. |
| Dev host | `crates/vulti-host` | A development-only native-messaging host with software keys. Not the product. |
| Apple apps | `apple/` | SwiftUI: the Mac app (with its native-messaging helper) and the iPhone app (AutoFill and share extensions). |
| Android app | `android/` | Jetpack Compose app, and the plain-Kotlin protocol engine. |
| Desktop app | `desktop/` | Windows and Linux, Compose Multiplatform; compiles the Android engine in place. |
| Extension | `extension/` | Manifest V3 extension for fill, lookup and save through the local app, including fills for agent-assisted password changes. |
| Agent MCP | `apple/MCP`, `apple/Shared/Core/Agent*.swift`; `vulti-relay mcp` on Windows and Linux | Local password changes for selected logins. The API omits password fields, but an agent can read notes and may see passwords on the filled page. [Server bots](docs/REMOTE-AGENT.md) receive the passwords and notes of the shared logins the owner allows. |
| Landing page | `site/` | Static site, help and claims audit. Run `python3 scripts/build-audit.py` after editing the audit and `python3 scripts/build-help.py` after editing help, privacy or terms. |
| Scripts | `scripts/` | Builds of the bindings, native libraries, extension and dev host. |

## Prerequisites

- Rust (stable, via rustup).
- Apple apps: Xcode (selected with `xcode-select`) and `xcodegen`.
- Android: JDK 17, the Android SDK and NDK, `cargo-ndk` (Gradle comes from the wrapper, `./gradlew`).
- Desktop: JDK 17 (Gradle comes from the wrapper); to cross-build Windows and Linux from a Mac,
  `cargo-zigbuild` and zig.
- Bindings smoke tests and the Android engine test: `kotlinc`.
- tailcat, a transport for reaching devices beyond the local network (`scripts/build-tailcat.sh`): Go
  (`brew install go`). Run it once before building the apps. The Apple
  apps do not link without it; the Android and desktop apps build and
  work without it, over the local network only.
- ONNX Runtime for the Android app's text reading (`scripts/build-onnxruntime.sh`):
  Python 3.12, CMake, Ninja and pkg-config (`brew install python@3.12 cmake
  ninja pkgconf`). Run it once before building the Android app, which does
  not build without it.
- iroh, on trial beside tailcat (`scripts/build-vulti-net.sh apple`,
  `android`, `host`): Rust only, with the NDK and `cargo-ndk` for Android.
  Run it once before building the apps. The Apple apps do not link without
  it; the Android and desktop apps build and work without it, over tailcat
  alone.

`. scripts/env.sh` (from the repo root) puts Rust, JDK 17 and the Android
SDK/NDK on `PATH`, defaulting to a Homebrew install on Apple silicon; set
`JAVA_HOME`, `ANDROID_HOME` or `ANDROID_NDK_HOME` first to use others.

## Build and test

```sh
. scripts/env.sh

git config core.hooksPath .githooks   # once per clone: no real card numbers, keys or home folder paths in a commit, and the Rust format checked before a push
cargo test --workspace           # Rust core and relay tests

scripts/build-bindings.sh        # rebuild the core, regenerate bindings/, run the Swift and Kotlin smoke tests
scripts/build-ios.sh             # bindings/ios/VultiFFI.xcframework (iOS, simulator, macOS)
scripts/build-android.sh         # bindings/android/jniLibs
scripts/build-onnxruntime.sh     # bindings/android/onnxruntime-android-*-ocr.aar (Android text reading)
scripts/build-desktop.sh         # desktop native core and relay (this Mac, Linux x64/arm64, Windows x64)
scripts/build-extension.sh       # target/extension/{chromium,firefox} and store packages
scripts/install-dev-host.sh      # register the dev host with Chrome on macOS (development only)

android/engine-test/run.sh       # the protocol engine over loopback, on the desktop JVM
scripts/interop-inbox.sh         # locked saves handed over by automatic sync, Swift apps <-> Kotlin engine, both ways
(cd desktop && ./gradlew test)      # desktop tests
```

After any change to `crates/vulti-ffi`, run `scripts/build-bindings.sh`
and then the platform script for each app you build: the generated bindings
and the native library must come from the same build, or the app stops at
startup with a UniFFI checksum error.

Each app's README has its build, test and run commands:
[Apple](apple/README.md#build), [Android](android/README.md#build),
[Windows and Linux](desktop/README.md#build).
`.github/workflows/desktop.yml` runs the Rust tests, the desktop tests and
the Android engine test, and builds the Windows and Linux installers.

## Repository layout

```text
crates/      Rust: vulti-core, vulti-ffi, vulti-relay, vulti-host
bindings/    generated Swift and Kotlin bindings, smoke tests, built libraries (not in git)
apple/       Mac and iPhone apps (xcodegen project.yml)
android/     Android app (:vault), on-device core test (:app), engine-test/
desktop/     Windows and Linux app, packaging/
extension/   browser extension
i18n/        the apps' text in each language (scripts/i18n.py)
scripts/     build scripts
docs/        SPEC.md, APP-PROTOCOL.md, APP-UI.md
site/        landing page
```

## Licence and security

Apache-2.0, see [LICENSE](LICENSE). To report a vulnerability, see
[SECURITY.md](SECURITY.md).
