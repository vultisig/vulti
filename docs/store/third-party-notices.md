# Third-party notices (outline)

Status: the notices themselves are in [licences.txt](../../site/licences.txt),
made by `scripts/build-licences.py` and live at vulti.org/licences.txt. Every
app reaches them from Docs, Open-source components. The Windows and Linux
installers and `vulti-agent` carry the file from the release after 26.6. This
page is the review behind it.

Sources: `cargo metadata` over Cargo.lock (runtime deps of vulti-ffi and
vulti-relay), `go version -m` on the built libtailcat.so,
android/vault/build.gradle.kts, desktop/build.gradle.kts. "Ships in" says
which products carry it. Licence fields were taken from the package
metadata; confirm each against the package's own LICENSE file when you
generate the final text.

## 1. Rust core (libvulti_ffi; all apps) and vulti-relay (Windows, Linux)

| Family | Crates | Licence | Notes |
|---|---|---|---|
| RustCrypto | p256, p384, ecdsa, elliptic-curve, primeorder, primefield, hash2curve, wnaf, hybrid-array, ctutils, cmov, cpubits, sha2, sha1, hkdf, hmac, chacha20, chacha20poly1305, poly1305, aead, cipher, digest, crypto-bigint, ff, group, sec1, der, spki, pkcs8, signature, rfc6979, base16ct, base64ct, pem-rfc7468, const-oid, crypto-common, block-buffer, inout, universal-hash, opaque-debug, cpufeatures, serdect, zeroize | MIT OR Apache-2.0 | Choose MIT or Apache-2.0; include the text and the copyright lines. |
| dalek | subtle | BSD-3-Clause | Notice required in binaries. |
| serde | serde, serde_core, serde_json, itoa, (serde_derive at build) | MIT OR Apache-2.0 | |
| UniFFI runtime | uniffi, uniffi_core (+ macros, bindgen at build) | **MPL-2.0** | The generated `bindings/swift/vulti_ffi.swift` and `bindings/kotlin/.../vulti_ffi.kt` contain UniFFI template code. MPL-2.0: tell users where the source of MPL files is available (a link to the uniffi-rs repo at v0.33.0 is enough if unmodified). |
| Public Suffix List | psl 2.1.x, psl-types | MIT/Apache-2.0 (crate); the embedded list data is **MPL-2.0** (Mozilla) | Same MPL notice as above. |
| Misc | rand_core, getrandom, num-traits, base32, hex, thiserror, once_cell, cfg-if, libc, bytes, anyhow, log, static_assertions, generic-array (MIT), typenum, unicode-ident (MIT/Apache + Unicode-3.0) | MIT / Apache-2.0 / Unicode-3.0 | |
| Windows relay | uds_windows | MIT | Windows build of vulti-relay only. |
| BIP-39 English word list | `crates/vulti-core/src/words/bip39-english.txt` (from bitcoin/bips) | [OWNER: verify; the bips repo states the licence per BIP] | Used by the password generator. |

Build-only crates (askama, goblin, textwrap, toml, cargo_metadata, etc.)
do not ship and need no notice.

## 2. tailcat (libtailcat; Mac, iPhone, Android, and Windows/Linux when built)

Pinned: github.com/tailscale/tailcat v0.8.0 (commit b9491c13c639...). Linked
Go modules (`go version -m`):

| Module | Licence |
|---|---|
| github.com/tailscale/tailcat | BSD-3-Clause (Tailscale Inc & contributors) |
| tailscale.com | BSD-3-Clause |
| github.com/tailscale/wireguard-go | MIT (and WireGuard trademark notice: "WireGuard" is a registered trademark of Jason A. Donenfeld) |
| gvisor.dev/gvisor | Apache-2.0 (check for a NOTICE file to carry) |
| golang.org/x/crypto, net, sys, term, text, time, exp | BSD-3-Clause (The Go Authors) |
| Go standard library and runtime | BSD-3-Clause (The Go Authors) |
| github.com/tailscale/gliderssh | BSD-3-Clause [verify] |
| github.com/pkg/sftp, github.com/kr/fs | BSD-2-Clause / BSD-3-Clause [verify] |
| github.com/creack/pty | MIT |
| github.com/u-root/u-root | BSD-3-Clause |
| github.com/klauspost/compress | BSD-3-Clause / Apache-2.0 / MIT (mixed per package) [verify] |
| github.com/fxamacker/cbor/v2, github.com/x448/float16 | MIT |
| github.com/coder/websocket | ISC |
| github.com/gaissmai/bart | MIT |
| github.com/go-json-experiment/json | BSD-3-Clause |
| github.com/golang/groupcache, github.com/google/btree | Apache-2.0 |
| go4.org/mem, go4.org/netipx | Apache-2.0 / BSD-3-Clause [verify] |
| github.com/anmitsu/go-shlex | MIT |

Note: the library links an SSH/SFTP server and pty code (gliderssh,
pkg/sftp, creack/pty, u-root) that Vulti does not use. Not a licence
problem, but worth asking tailcat for a build tag that leaves them out.

## 3. Android app (org.vulti.app)

| Dependency | Licence |
|---|---|
| AndroidX: activity, activity-compose, fragment, biometric, credentials, camera-camera2/lifecycle/view (CameraX) | Apache-2.0 |
| Jetpack Compose (BOM 2026.06.01): material3, foundation, ui, and their transitive AndroidX/Kotlin libs | Apache-2.0 |
| Kotlin standard library, kotlinx-coroutines (transitive) | Apache-2.0 |
| ZXing core 3.5.3 | Apache-2.0 (carry its NOTICE if present) |
| JNA 5.17.0 (aar, includes native libjnidispatch.so) | Dual LGPL-2.1-or-later OR Apache-2.0: elect Apache-2.0 and say so |
| Rust core, tailcat | sections 1 and 2 |

Tip: the `com.google.android.gms:oss-licenses-plugin` or AboutLibraries
can generate the Maven part automatically.

## 4. Windows and Linux app (Compose Multiplatform desktop, jpackage installers)

| Dependency | Licence |
|---|---|
| Compose Multiplatform 1.12.2 (desktop, material3), Skiko | Apache-2.0 |
| Skia and its third-party code bundled inside Skiko's native library (e.g. FreeType, HarfBuzz, ICU, libpng, zlib, expat) | BSD-3-Clause, FreeType License, MIT, Unicode/ICU, zlib, etc.: take Skiko's own notices file |
| Kotlin stdlib, kotlinx-coroutines-core/swing 1.10.2 | Apache-2.0 |
| JNA and jna-platform 5.17.0 | LGPL-2.1-or-later OR Apache-2.0 (elect Apache-2.0) |
| ZXing core 3.5.3 | Apache-2.0 |
| JmDNS 3.6.5 | Apache-2.0 |
| dbus-java-core and transport-native-unixsocket 5.2.2 (Linux) | MIT |
| The bundled Java runtime (jpackage: OpenJDK / JetBrains Runtime) | GPL-2.0 with Classpath Exception, plus its own third-party notices: ship the runtime's `legal/` directory (jpackage normally includes it; check it survives `repack.sh`) |
| Rust core, vulti-relay, tailcat (if bundled) | sections 1 and 2 |

The standalone `vulti-agent` archives also ship a Java 17 runtime linked with
`jlink`. Preserve its notices in `vulti-agent/runtime/legal/` on every platform.

## 5. Mac and iPhone apps

No Swift packages or CocoaPods. Bundled third-party code: the Rust core
(section 1, via VultiFFI.xcframework) and tailcat (section 2, via
CTailcat.xcframework, Mac and iPhone apps only; the extensions build
without it). MPL-2.0 and BSD/MIT terms are compatible with App Store
distribution; the notices must still be reachable in the app.

## 6. Browser extension

No third-party code (background.js, content.js, popup.js are original).
Nothing to list beyond Vulti's own Apache-2.0 notice.

## 7. Vulti itself

NOTICE: "Copyright 2026 The Vulti contributors". Decide the copyright
holder for the stores (a legal entity or person) and use the same string
in NOTICE, the site footer (now "© 2026 Vulti"), the Mac app's
NSHumanReadableCopyright (now empty), the desktop installer `vendor`
("Vulti") and the store listings.
