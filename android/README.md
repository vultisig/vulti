# Vulti for Android

The Android app (Android 12+, `minSdk` 31, `targetSdk` 36). A full Vulti
device: it can host or join setup, an unlock, Add device, a rename and an
emergency-key export (docs/APP-PROTOCOL.md, protocol v3). The screens are docs/APP-UI.md; the
design is docs/SPEC.md.

Three Gradle modules:

- `:vault` (`org.vulti.app`; the code is in `com.vulti.app`): the app, with an autofill service for
  browsers, a passkey provider (Android 14+), the share-sheet action and
  "Set Up Codes In" for `otpauth://` links.
- `:watch` (`com.vulti.watch`, the same application id): the Wear OS app
  (Wear OS 4+), a co-signer for its phone's vault and nothing else
  (docs/SPEC.md 6.35).
- `:app` (`com.vulti.devicetest`): the on-device test of the core and the
  hardware keystore.

## Layout

- `vault/src/main/java/com/vulti/engine/`: the protocol engine, plain
  Kotlin with no Android imports, so it runs on the desktop JVM (and is
  compiled into the Windows and Linux app, `desktop/`). Framing and the
  secure channel; setup, unlock and the live link (with file blobs), rename,
  Add device and the emergency key in every role; automatic sync and
  Tailscale addresses; the blind vault slots, the main vault, the inbox,
  membership and the blob store; the unlocked vault session (edits, items,
  files, the decoy, sharing, backup and CSV); the quick tier and the Get
  rate limit; the list model; password health; the autofill site rules and
  WebAuthn; photo metadata stripping.
- `vault/src/main/java/com/vulti/app/`: the Android side. `Controller` (the
  state machine) and `MainActivity`; `ui/` (every screen in Jetpack Compose
  with Material 3, and the (?) help sheets); the AndroidKeyStore keys and
  BiometricPrompt; the file store; NSD (`_vulti._tcp`) for hosting,
  finding and automatic sync; the CameraX + ZXing scanner and the in-app
  camera; file preview and photo re-encoding; autofill, passkeys and the
  share sheet; the daily reminder.
- `shared/`: what the phone and watch apps both compile: the keystore
  identity, the Bluetooth link between them and the nearby check's radio.
- `watch/`: the watch app's screen, its state and its sealed store.
- `vault/src/debug/`: `DemoActivity`, every screen from made-up data (debug
  builds only).
- `engine-test/`: the desktop-JVM loopback test of the engine.

## Build

```sh
. scripts/env.sh                # from the repo root: JDK 17, ANDROID_HOME, NDK
scripts/build-android.sh        # core -> bindings/android/jniLibs (must match bindings/kotlin)
scripts/build-onnxruntime.sh    # ONNX Runtime for Scan card and Scan ID (once; about 10 minutes)
cd android
./gradlew :vault:assembleDebug :watch:assembleDebug :app:assembleDebug   # -> vault/build/outputs/apk/debug/vault-debug.apk
```

After any change to `vulti-ffi`, run `scripts/build-bindings.sh` first so
that `bindings/kotlin` and the libraries come from the same build; a
mismatch is a UniFFI checksum error at startup.

## Release

```sh
cd android
./gradlew :vault:bundleRelease      # vault/build/outputs/bundle/release/vault-release.aab, for Google Play
./gradlew :watch:bundleRelease      # watch/build/outputs/bundle/release/watch-release.aab, its Wear OS track
```

The release build is minified (R8, `vault/proguard-rules.pro` keeps JNA and
the generated bindings) and signed with the upload key when one is named,
either in `android/keystore.properties` (ignored by git):

```
storeFile=/path/to/vulti-upload.jks
storePassword=...
keyAlias=upload
keyPassword=...
```

or in `VULTI_UPLOAD_STORE_FILE`, `VULTI_UPLOAD_STORE_PASSWORD`,
`VULTI_UPLOAD_KEY_ALIAS` and `VULTI_UPLOAD_KEY_PASSWORD`. With neither, the
bundle is left unsigned. The `app` test module has no release variant, so
a release build writes the vault's bundle and the watch's. Raise
`versionCode` in `vault/build.gradle.kts` and `watch/build.gradle.kts` (the
same build, a billion up) for every upload.

## Test

**The watch and its phone, on two emulators.** The emulator's virtual radio
joins every emulator on the Mac, so two ordinary phone images can pair (a
450x450 one, 320 dpi, stands in for the watch; no Wear OS image is needed).
Give both a screen lock, pair them in Settings, Connected devices, and
install the debug builds: those take any paired device for a watch, and one
with no off-body sensor as worn. Signal strength there is always 20 dBm, so
distance is not tested.


The engine test needs the macOS build of the core that matches
`bindings/kotlin` (`cargo build -p vulti-ffi`). A number repeats the whole
run to shake out races; `auto` runs only the automatic-sync checks, `cosign`
only co-signers (this phone as the vault's other device, and the co-signer's
own side, which no Android app uses yet):

```sh
android/engine-test/run.sh 5
```

`LoopbackTest.kt` holds `main`; the other files in `engine-test/` are the
harness (`Harness.kt`, `TestHub.kt`) and the checks by feature.

It drives the engine against test peers written from docs/APP-PROTOCOL.md
and between engine instances: setup (two and three devices, the engine
hosting and joining), unlock as guest and host, live sync, lost and silent
connections, files in pieces with other traffic between them and every
rejection rule, several vaults on a device and the inbox, the decoy vault,
rename, Add device in every role, the emergency key (export, recovery,
revocation, the decoy, Add device with the key), sharing as owner and
member, automatic sync, the quick tier with a key that only works inside
an approval window, pending saves, items, password health and history,
photo cleaning, backup, restore and the CSV, activity, the list model and
the autofill site rules. CI runs it on Linux (`.github/workflows/desktop.yml`).

## Install and run

```sh
adb install -r android/vault/build/outputs/apk/debug/vault-debug.apk
adb shell am start -n org.vulti.app/com.vulti.app.MainActivity
adb logcat -s Vulti         # engine outcomes and NSD warnings (never secrets)
adb uninstall org.vulti.app # start over (also deletes the keystore keys)
```

To judge speed, install the `profile` build instead: the release build (R8, not
debuggable) signed with the debug key, so it goes over a debug install and the
vault stays. Compose in a debug build is several times slower.

```sh
./gradlew :vault:assembleProfile
adb install -r android/vault/build/outputs/apk/profile/vault-profile.apk
```

Demo mode (debug builds only) renders the real screens from in-memory,
made-up data; it never creates the `Controller`, so it never touches the
store, the keys or the network. The screen names are in `DemoActivity`:

```sh
adb shell am start -n org.vulti.app/com.vulti.app.DemoActivity --es demo list
adb shell cmd uimode night yes     # or no: check both themes
adb exec-out screencap -p > list.png
```

In debug builds `FLAG_SECURE` is off so screens can be captured; release
builds keep it on every screen that shows a password, the unlock code, a
vault's name or a file. The share QR names no vault and holds no secret, so
its screens are not `FLAG_SECURE`.

## Platform notes

**Keys and biometrics.**

- The quick key is an AndroidKeyStore P-256 `PURPOSE_AGREE_KEY` key
  (StrongBox, TEE fallback) with `setUserAuthenticationParameters(15,
  AUTH_BIOMETRIC_STRONG | AUTH_DEVICE_CREDENTIAL)`: the hardware lets it be
  used for 15 s after an authentication. Per-operation auth would make a
  quick-store rebuild cost one prompt per site, so it is not used. The
  identity key is a StrongBox / TEE signing key with no user check.
- Every Get and Fill shows a BiometricPrompt, and `QuickTier` allows exactly
  one lookup per prompt. That one-site-per-approval rule is enforced by the
  app; the hardware enforces "authenticated in the last 15 s".
- The same key derives a vault's slot from its name and the decoy slot,
  which is why every Scan and every Unlock starts with a BiometricPrompt.
- The quick store belongs to the main vault and is rebuilt after each
  reconcile while it is unlocked. A rebuild that only needs key answers
  already made this unlock (an edit, a Recent change) runs with no prompt,
  at any time. One that needs the key (a new site) runs inside 14 s of an
  approval (the unlock's, a Fill's, or one "Update quick access" prompt,
  while the list is open or at Lock). If the app locks by itself with changes not yet in
  the quick store, Get returns the older contents until the next unlock or
  automatic sync.
- A phone without a secure lock screen cannot create the quick key.

**Autofill.** Settings → Passwords, passkeys & accounts → Preferred service
→ Vulti; in Chrome (135+) and Chromium-based browsers also Settings →
Autofill services → "Autofill using another service", then restart the
browser. Fill is offered only to the browsers in `AutofillPolicy.browsers`
(Vanadium, Chrome, Chrome Beta, Firefox, Brave), signed with the certificate
in `res/raw/privileged_browsers.json`, on https pages (http only
for localhost), for the web domain of the top document. Other apps are filled once linked to a site
(`engine/AppLinks.kt`, SPEC.md "Android autofill in apps"): the user picks a
login, its site's `assetlinks.json` is asked, and the user decides when it
does not list the app. Save opens
Vulti's Add form prefilled; the password stays in the app process and the
Intent carries only a one-time token. Without a main vault, Fill is not
offered and a locked Save does nothing.

**Share sheet.** `ShareActivity` takes shared text (`ACTION_SEND`,
`text/plain`) and uses its first https or http address: **Get** (one lookup
for exactly that site, then Copy) or **New login** (the Add form with the
site and the address as its login page).

**Files.** A decrypted file is never written to storage: Open decodes an
image or text from memory and gives a PDF to `PdfRenderer` through an
anonymous memory file; Export writes only where the user picks. While the
system picker, photo picker or "save as" dialog is in front, going to the
background does not lock (the idle auto-lock still does).

## Storage

Everything is under `noBackupFilesDir/vulti` (`FileStore`), as
docs/APP-PROTOCOL.md "Vaults on a device" lays out:

| Path | What |
|---|---|
| `slots/<tag>` | each vault and its decoy vault, sealed with `VaultSlot`, among 5 to 11 filler files |
| `main.vault`, `quick.bin`, `inbox/`, `activity.bin` | the main vault's public vault, quick store, locked saves and activity box |
| `member.json`, `member/` | a member's membership and what it was given |
| `blobs/<blob id>` | the encrypted files of every vault on the phone |

No file, preference, log line or Intent holds a vault's name or tag.

## Troubleshooting

1. **Crash at startup or on first scan (GrapheneOS)**: the core is called
   through JNA, whose callbacks may need dynamic code loading via memory:
   *Settings → Apps → Vulti → Exploit protection* must allow it. A UniFFI
   "checksum" / "contract version" error means the `.so` and
   `bindings/kotlin` are from different builds: re-run
   `scripts/build-android.sh`.
2. **"Not found. Same Wi-Fi? Vulti open?"**: both devices must be on the
   same Wi-Fi (or on Tailscale for an unlock), and the other one must be
   showing its QR. On GrapheneOS also check the app's *Network* permission.
3. **Get, Scan or Unlock always says "Not approved"**: the phone needs a
   secure lock screen and a strong (class 3) biometric or the device PIN.
4. The app targets SDK 36, so on Android 17 local-network access comes
   with `INTERNET`; it does not declare or request `ACCESS_LOCAL_NETWORK`.
