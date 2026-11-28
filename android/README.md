# Vulti for Android

Two modules:

- `:vault` (`com.vulti.app`): the full app of `docs/APP-UI.md` (locked home
  with Scan and Unlock, plus Get and Add for the main vault / unlocked vault
  list, settings) and `docs/APP-PROTOCOL.md` v3: several vaults found only by
  name, setup as guest of the Mac (device 2 or 3), unlock as guest (Scan) or
  host (Unlock, then the vault name), and the live-sync link, with files in
  the vault (their blobs sent over the link). Also an Android autofill service
  ("Open in app").
- `:app` (`com.vulti.devicetest`): the on-device test of the core and the
  hardware keystore.

## Layout

`vault/src/main/java/com/vulti/engine/` is plain Kotlin with no Android
imports, tested on the desktop JVM:

| File | What |
|---|---|
| `Wire.kt`, `Json.kt` | frames, base64, `Channel` (sealed send + reader thread), `HubFinder` / `Advertiser` interfaces |
| `Engine.kt` | `readScan` (QR to offer, vault name, purpose), setup (guest), unlock as guest (`join`) and host (`host`); both end unlocked |
| `Link.kt` | the open link: `summary` / `delta` / `changed`, `ping`, 50 s loss, `bye`; `blob_want` / `blob` / `blob_none` (one 262144-byte piece per loop turn) |
| `VaultSession.kt` | the unlocked vault: add / edit / delete / resolve, files (add, edit, open, missing blobs, `goneBlobs` deleted after every reconcile), reconcile, `changed` detection |
| `Quick.kt` | quick tier of the main vault: Get, locked Add (into the inbox), rebuild policy; site-field parsing |
| `ListModel.kt` | list search, sort and the All / Logins / Files filter, a file's row text ("PDF · 1.2 MB"), which files Open can show, pending-save banner |
| `AutofillPolicy.kt` | which site an autofill request is for |
| `Store.kt` | what is persisted: `Slot` (one vault's sealed blob, found by name), `Vaults` (decoys, main vault, inbox, delete, migration), `BlobStore` (files by blob id, checked with `isFileBlobId`), `DeviceStore` (the files) |

`vault/src/main/java/com/vulti/app/` is the Android side: `ui/` (every
screen in Jetpack Compose with Material 3: `Screens.kt`, plus `Model.kt` for
the `UiState` / `Actions` the screens use, `Theme.kt`, `Icons.kt`),
`MainActivity` (hosts the UI and connects it to `Controller`), `Controller`
(state machine), `Keys`
(AndroidKeyStore: identity, quick key), `FileStore`,
`NsdHubFinder` / `NsdAdvertiser` (`_vulti._tcp`), `QrScanner` (CameraX +
ZXing), `Biometrics`, `Autofill` + `FillActivity`, `VultiApp` (background
lock, clipboard clear, save hand-off), `Preview` (Open: images, text and PDF
shown from memory).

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
For files it checks, against the test Mac and between two phones: a file added
on one device arrives on the linked one and opens to identical bytes; blobs
larger than one piece (700 KB, 8 MB) arrive intact in pieces of at most
262144 bytes, never mixed, while logins saved on both sides in mid-transfer
still sync, the sender answers `changed` between its pieces, and the link
does not time out; each id is asked for at most once per link; a wrong hash,
a gap in `seq`, `blob_none` and blobs nobody asked for are dropped with the
link still up and are fetched on the next link; a file added while not linked
reaches the other phone when they link; Edit changes only the label and notes;
delete removes the blob on both devices; over 16 MiB is refused; nothing of a
file reaches the quick store; and the list filter, search, sort and row text.
For vaults on a device it checks: the decoys, two vaults with different names
in one store, a wrong name finding nothing, delete keeping the slot count and
removing that vault's blobs (and no other vault's), a
locked save going to the inbox and joining the main vault at its unlock, a
vault that is not main never touching the quick store, and the migration of
a vault stored before slots existed.

## Storage

Everything is under `noBackupFilesDir/vulti` (`FileStore`), laid out as
`docs/APP-PROTOCOL.md` "Vaults on a device" says:

| Path | What |
|---|---|
| `slots/<tag>` | one file per vault: `VaultSlot.seal` of the JSON blob (key share, vault, log, roster, peer device names). 5 to 11 `decoyVaultSlot()` files are written when the directory is created, at first start, and one more whenever a vault is deleted |
| `main.vault` | the main vault's public `Vault.toBytes()`; absent when the phone has no main vault |
| `quick.bin` | the main vault's quick store |
| `inbox/<random>` | locked saves: 8 bytes of SHA-256(`Vault.toBytes()`), then the sealed entry |
| `blobs/<blob id>` | the encrypted files of every vault on the phone (`sealFile`), named by blob id; a name that fails `isFileBlobId` is never used as a path. Deleted when a reconcile lists the id in `goneBlobs`, and with Delete vault (that vault's last `blobs` list) |

A decrypted file is never written to storage by Vulti: Open decodes an image
or a text from memory and gives a PDF to `PdfRenderer` through an anonymous
memory file (`memfd`), all dropped when the preview closes and at lock, so
there is no preview copy to remove at app start. Export writes the decrypted
file only where the user picks in the system "save as" dialog. While the
system picker or "save as" dialog is in front, going to the background does
not lock (the idle auto-lock still does).

No file, preference, log line or Intent holds a vault's name or tag. A name is
in memory only on the screens that show it and, with the `VaultSlot`, while
that vault is unlocked. A slot is derived with the quick key, so always within
the 15 s after a BiometricPrompt: the one after a scan ("Unlock <vault>?" /
"Add vault <vault>?") or after typing the name for Unlock. Setup derives its
slot first and keeps it, because the Mac may wait longer than that for the
second phone.

A vault stored by an earlier version (`state.json`, `vault.bin`, `log.bin`,
`share.enc`) keeps serving Get and Add, and at the first approved Scan or
Unlock it moves into the slot for the name "main" and becomes the main vault;
the old files and the keystore key that wrapped the share are then deleted.

## Install and launch

```sh
adb install -r android/vault/build/outputs/apk/debug/vault-debug.apk
adb shell am start -n com.vulti.app/.MainActivity
adb logcat -s Vulti         # engine outcome and NSD warnings (never secrets)
```

Settings (gear) → Delete vault removes only the unlocked vault from this
phone (its slot, replaced by a decoy; the keys stay). To start over on one
phone, uninstall (which also deletes the keystore keys):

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
| Scan | `scan`, `scan-nowifi` |
| Working | `finding`, `finding-phone`, `paired`, `creating`, `unlocking`, `busy`, `busy-nowifi` |
| Unlock | `name` (type `main` to get the code, anything else for "No vault named"), `no-such-vault`, `code`, `code-nowifi`, `denied`, `failed`, `failed-long`, `failed-novault` |
| Locked home | `home-novault` and `home-novault-nowifi` (no main vault: Scan and Unlock only), `home`, `home-nowifi`, `home-found`, `home-found2`, `home-none`, `home-saved`, `add-locked`, `add-locked-prefilled` |
| Vault list | `list` (one pending save), `list-pending`, `list-clean`, `list-notlinked`, `list-neversynced`, `list-empty`, `list-loading`, `list-sort`, `list-search`, `list-nomatch` |
| Entry | `detail`, `detail-long`, `detail-note`, `detail-delete`, `detail-gone`, `add`, `edit`, `save-from-browser` |
| Files | `list-files` (logins and files, filter shown), `list-filter` (filter menu open), `list-only-files`, `list-search-file`, `add-menu` (+ offers Login and File), `list-empty-menu`, `add-file`, `add-file-toolarge`, `file` (On this device), `file-missing` (Not on this device yet), `file-nopreview`, `file-delete`, `edit-file`, `preview-image`, `preview-text`, `preview-pdf` |
| Other | `pending`, `pending-one`, `settings`, `settings-notmain`, `delete-vault`, `fill-none` (the autofill "None found") |

Buttons work inside the demo on the made-up data (open a login, sort, search,
add, lock, open a file, ...); + File skips the system picker and offers a
made-up PDF, and Export does nothing. BiometricPrompt is not shown in the demo.

In debug builds `FLAG_SECURE` is off so screens can be captured; release builds
keep it on every screen that shows a password, the unlock code or a vault's
name, and on the file screens (Add, detail, preview).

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
- The same key derives a vault's slot from its name (one operation), which is
  why every Scan and every Unlock starts with a BiometricPrompt.
- The quick store belongs to the main vault. It is rebuilt after each
  reconcile while that vault is unlocked (never from another vault), but only
  inside the 14 s after an approval: the unlock approval itself (guest: the
  prompt after the scan; host: the prompt after the vault name), a Fill,
  turning on "Use for Get and Add", or, if changes arrived later, one "Update
  quick access" prompt when Lock is tapped.
  If the app locks by itself (background, idle) with changes not yet in the
  quick store, Get keeps returning the older contents until the next unlock.
- A locked Add asks for biometrics on Save (it writes to the quick store and
  to the main vault's inbox; the vault's own blob is not touched while locked).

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
- Fill and a locked Save use the main vault. On a phone without one, Fill is
  not offered and a locked Save does nothing.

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
3. **Get, Scan or Unlock always says "Not approved"**: the phone needs a
   secure lock screen and a strong (class 3) biometric or the device PIN; the
   quick key cannot be created without a lock screen.
4. The app targets SDK 36. On Android 17 that keeps local-network access as an
   implicit grant with `INTERNET`; moving to targetSdk 37 will require
   declaring and requesting `ACCESS_LOCAL_NETWORK`.
