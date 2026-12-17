<p align="center"><img src="site/logo.png" alt="Vulti" width="96"></p>

# Vulti

Vulti is a password manager with no servers of its own and no master
password. The vault's key is split 2-of-3 across your own devices: three
devices, two devices and an offline emergency key, or one device with a
QR code (and its passphrase) and a picture key. Any two shares open the
vault; one device alone, after biometrics or its passcode, can look up
one site's logins per approval (a limit the app enforces) and add new
logins. The devices sync directly with each other on the local network or
over Tailscale; when they are apart, their encrypted traffic goes through
Tailscale's public relays (tailcat), which see the devices' network
addresses but not the contents. It holds logins, passkeys, one-time codes, files and photos,
cards, IDs, Wi-Fi networks, secure notes and SSH keys, and has a decoy vault
that any wrong vault name opens. On the Mac it can be the SSH agent for
`ssh` and `git`, with keys that stay in the Mac's Secure Enclave or that
no device holds and two devices sign with together.

Apps: Mac (macOS 14+), iPhone (iOS 17+), Android (12+), Windows (10 1803+,
11) and Linux (x64, arm64), plus a browser extension for Chromium browsers
and Firefox. Not independently audited.

## Documentation

- [docs/SPEC.md](docs/SPEC.md): the design: keys, protocols, storage,
  security properties, limitations and open issues.
- [docs/APP-PROTOCOL.md](docs/APP-PROTOCOL.md): the wire protocol between
  the apps (v3) and what each device stores.
- [docs/APP-UI.md](docs/APP-UI.md): every screen, on every platform.
- [docs/AUDIT.md](docs/AUDIT.md): Vulti's public claims checked against
  the code, by an AI reviewer. Not an independent audit.
- [docs/store/](docs/store): drafts for release: the privacy policy, the
  store listings and review notes, and the third-party notices.
- Per app: [apple/README.md](apple/README.md),
  [android/README.md](android/README.md),
  [desktop/README.md](desktop/README.md),
  [desktop/PLATFORM-TESTING.md](desktop/PLATFORM-TESTING.md).

## Architecture

All cryptography and protocol logic is in one Rust core; each app calls it
through generated bindings and does its own transport, storage, keys and UI.

| Part | Path | What it does |
|---|---|---|
| Core | `crates/vulti-core` | Threshold key (DKG, reshare, threshold ECDH unlock), sealing, the vault log and its merge, the blind quick store, vault slots, pairing handshake, sharing, emergency key (QR and picture), backup, health, passkeys. |
| Bindings | `crates/vulti-ffi` → `bindings/` | The Swift and Kotlin API (UniFFI 0.33). The generated sources are in git; the native libraries are built by the scripts. |
| Browser relay | `crates/vulti-relay` | The Windows and Linux app's native-messaging host for the extension, and (`vulti-relay mcp`) its MCP server for AI agents. |
| Dev host | `crates/vulti-host` | A development-only native-messaging host with software keys. Not the product. |
| Apple apps | `apple/` | SwiftUI: the Mac app (with its native-messaging helper) and the iPhone app (AutoFill and share extensions). |
| Android app | `android/` | Jetpack Compose app, and the plain-Kotlin protocol engine. |
| Desktop app | `desktop/` | Windows and Linux, Compose Multiplatform; compiles the Android engine in place. |
| Extension | `extension/` | Manifest V3 extension: fill and save one site per approval, through the local app; fills an AI agent's password changes. |
| Agent MCP | `apple/MCP`, `apple/Shared/Core/Agent*.swift`; `vulti-relay mcp` on Windows and Linux | An MCP server that lets an AI agent change the passwords of logins the user picks, without seeing them ([SPEC 6.22](docs/SPEC.md)). |
| Landing page | `site/` | Static `index.html`. |
| Scripts | `scripts/` | Builds of the bindings, native libraries, extension and dev host. |

## Prerequisites

- Rust (stable, via rustup).
- Apple apps: Xcode (selected with `xcode-select`) and `xcodegen`.
- Android: JDK 17, the Android SDK and NDK, `cargo-ndk` (Gradle comes from the wrapper, `./gradlew`).
- Desktop: JDK 17 (Gradle comes from the wrapper); to cross-build Windows and Linux from a Mac,
  `cargo-zigbuild` and zig.
- Bindings smoke tests and the Android engine test: `kotlinc`.
- tailcat, the transport devices try second, after the local network (`scripts/build-tailcat.sh`): Go
  (`brew install go`). Run it once before building the apps. The Apple
  apps do not link without it; the Android and desktop apps build and
  work without it, over the local network only.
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

cargo test --workspace           # Rust core and relay tests

scripts/build-bindings.sh        # rebuild the core, regenerate bindings/, run the Swift and Kotlin smoke tests
scripts/build-ios.sh             # bindings/ios/VultiFFI.xcframework (iOS, simulator, macOS)
scripts/build-android.sh         # bindings/android/jniLibs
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
scripts/     build scripts
docs/        SPEC.md, APP-PROTOCOL.md, APP-UI.md
site/        landing page
```

## Licence and security

Apache-2.0, see [LICENSE](LICENSE). To report a vulnerability, see
[SECURITY.md](SECURITY.md).
