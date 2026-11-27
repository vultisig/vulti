# Vulti for Android

Two modules:

- `:vault` (`com.vulti.app`): the full app of `docs/APP-UI.md` (no vault /
  locked home with Get, Add and Unlock / unlocked vault list, settings) and
  `docs/APP-PROTOCOL.md` v2: setup as guest of the Mac (device 2 or 3),
  unlock as guest (Scan) or host (Show code), and the live-sync link. Also an
  Android autofill service ("Open in app").
- `:app` (`com.vulti.devicetest`): the on-device test of the core and the
  hardware keystore.

## Layout

`vault/src/main/java/com/vulti/engine/` is plain Kotlin with no Android
imports, tested on the desktop JVM:

| File | What |
|---|---|
| `Wire.kt`, `Json.kt` | frames, base64, `Channel` (sealed send + reader thread), `HubFinder` / `Advertiser` interfaces |
| `Engine.kt` | setup (guest), unlock as guest (`join`) and host (`host`); both end unlocked |
| `Link.kt` | the open link: `summary` / `delta` / `changed`, `ping`, 50 s loss, `bye` |
| `VaultSession.kt` | the unlocked vault: add / edit / delete / resolve, reconcile, `changed` detection |
| `Quick.kt` | quick tier: Get, locked Add, rebuild policy; site-field parsing |
| `ListModel.kt` | list search and sort, pending-save banner |
| `AutofillPolicy.kt` | which site an autofill request is for |
| `Store.kt` | what is persisted (`VaultStore`) |

`vault/src/main/java/com/vulti/app/` is the Android side: `ui/` (every
screen in Jetpack Compose with Material 3: `Screens.kt`, plus `Model.kt` for
the `UiState` / `Actions` the screens use, `Theme.kt`, `Icons.kt`),
`MainActivity` (hosts the UI and connects it to `Controller`), `Controller`
(state machine), `Keys`
(AndroidKeyStore: identity, share-wrapping key, quick key), `FileStore`,
`NsdHubFinder` / `NsdAdvertiser` (`_vulti._tcp`), `QrScanner` (CameraX +
ZXing), `Biometrics`, `Autofill` + `FillActivity`, `VultiApp` (background
lock, clipboard clear, save hand-off).

## Build

```sh
. scripts/env.sh                # from the repo root: JDK 17, ANDROID_HOME, NDK
scripts/build-android.sh        # core -> bindings/android/jniLibs (must match bindings/kotlin)
cd android
gradle :vault:assembleDebug :app:assembleDebug   # -> vault/build/outputs/apk/debug/vault-debug.apk
```

Desktop test of the engine (needs `cargo build -p vulti-ffi` for the macOS
library that matches `bindings/kotlin`). The optional argument repeats the
whole run to shake out races:

```sh
android/engine-test/run.sh 5
```

It runs setup against a test Mac written from the protocol document, unlock
as guest of that Mac, unlock between two engine instances (one hosting),
live sync both ways, ping / bye / dropped and silent connections, denied,
unknown devices, the quick tier with a software key that only works inside
an approval window, pending saves, list sorting and the autofill site rules.

## Install and launch

```sh
adb install -r android/vault/build/outputs/apk/debug/vault-debug.apk
adb shell am start -n com.vulti.app/.MainActivity
adb logcat -s Vulti         # engine outcome and NSD warnings (never secrets)
```

To start over on one phone use Settings (gear) → Delete vault, or uninstall
(which also deletes the keystore keys):

```sh
adb uninstall com.vulti.app
```

## Demo mode (debug builds only)

To look at every screen without a vault or another device, debug builds have
`DemoActivity` (in `vault/src/debug/`, so it is not in release builds at all).
It renders the real screens from made-up, in-memory logins; it never creates
the `Controller`, so it never reads or writes the store, the keys or the
network. It may show over the lock screen (made-up data only).

```sh
adb shell am start -n com.vulti.app/.DemoActivity --es demo list
adb shell cmd uimode night yes     # or no: check both themes
adb exec-out screencap -p > list.png
```

Screens (`--es demo <name>`):

| Area | Names |
|---|---|
| No vault / scan | `novault`, `novault-nowifi`, `scan`, `scan-nowifi` |
| Working | `finding`, `finding-phone`, `paired`, `creating`, `approve`, `busy`, `busy-nowifi` |
| Unlock | `ask`, `code`, `code-nowifi`, `denied`, `failed`, `failed-long` |
| Locked home | `home`, `home-nowifi`, `home-found`, `home-found2`, `home-none`, `home-saved`, `add-locked`, `add-locked-prefilled` |
| Vault list | `list` (one pending save), `list-pending`, `list-clean`, `list-notlinked`, `list-neversynced`, `list-empty`, `list-loading`, `list-sort`, `list-search`, `list-nomatch` |
| Entry | `detail`, `detail-long`, `detail-note`, `detail-delete`, `detail-gone`, `add`, `edit`, `save-from-browser` |
| Other | `pending`, `pending-one`, `settings`, `delete-vault`, `fill-none` (the autofill "None found") |

Buttons work inside the demo on the made-up data (open a login, sort, search,
add, lock, ...). BiometricPrompt is not shown in the demo.

In debug builds `FLAG_SECURE` is off so screens can be captured; release builds
keep it on every screen that shows a password or the unlock code.

## Biometrics and the quick tier

- The quick key is an AndroidKeyStore P-256 `PURPOSE_AGREE_KEY` key (StrongBox,
  TEE fallback) with `setUserAuthenticationParameters(15,
  AUTH_BIOMETRIC_STRONG | AUTH_DEVICE_CREDENTIAL)`: the hardware lets it be
  used for 15 s after an authentication. Per-operation auth (timeout 0 with a
  `CryptoObject(KeyAgreement)`) would make `QuickStore.rebuild` cost one
  prompt per site, so it is not used.
- Every Get (and every Fill) shows a BiometricPrompt, and `QuickTier` allows
  exactly one lookup (one key operation) per prompt. That one-site-per-approval
  rule is enforced by the app; the hardware enforces "authenticated in the last
  15 s".
- The quick store is rebuilt after each reconcile while unlocked, but only
  inside the 14 s after an approval: the unlock approval itself (guest:
  "Unlock with ...?"; host: the prompt before Show code), a Fill, or, if
  changes arrived later, one "Update quick access" prompt when Lock is tapped.
  If the app locks by itself (background, idle) with changes not yet in the
  quick store, Get keeps returning the older contents until the next unlock.
- A locked Add asks for biometrics on Save (it writes to the quick store).

## Autofill ("Open in app")

Settings → Passwords, passkeys & accounts → Preferred service → Vulti. In
Chrome (135+) and Chromium-based browsers also choose Settings → Autofill
services → "Autofill using another service" and restart the browser.

- Fill: only browsers listed in `AutofillPolicy.browsers` (Vanadium
  `app.vanadium.browser`, Chrome, Chrome Beta, Firefox, Brave), on https
  pages (http only for localhost). The site is the browser-reported web
  domain of the top document. Native apps are not filled or saved in this
  version (no verified package-to-site mapping).
- Save: the browser's save prompt opens Vulti's Add form prefilled (an entry
  if unlocked, a locked save otherwise). The password stays in memory in the
  app process; only a one-time token is in the Intent.

## Troubleshooting

1. **Crash at startup or on first scan (GrapheneOS)**: the core is called
   through JNA, whose callbacks (the keystore keys) may need dynamic code
   loading via memory. Check *Settings → Apps → Vulti → Exploit protection*:
   "Dynamic code loading via memory" must be allowed. A UniFFI "checksum" /
   "contract version" error means the `.so` and `bindings/kotlin` are from
   different builds: re-run `scripts/build-android.sh`.
2. **"Not found. Same Wi-Fi? Vulti open?"**: both devices must be on the same
   Wi-Fi, and the other one must be showing its QR. On GrapheneOS also check
   that the app's *Network* permission is on.
3. **Get always says "Not approved"**: the phone needs a secure lock screen
   and a strong (class 3) biometric or the device PIN; the quick key cannot be
   created without a lock screen.
4. The app targets SDK 36. On Android 17 that keeps local-network access as an
   implicit grant with `INTERNET`; moving to targetSdk 37 will require
   declaring and requesting `ACCESS_LOCAL_NETWORK`.
