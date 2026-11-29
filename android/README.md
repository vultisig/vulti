# Vulti for Android

Two modules:

- `:vault` (`com.vulti.app`): the full app of `docs/APP-UI.md` (locked home
  with Scan and Unlock, plus Get and Add for the main vault / unlocked vault
  list, settings) and `docs/APP-PROTOCOL.md` v3: one vault found only by its
  name, and its decoy vault, which every other name opens; setup as guest of
  the Mac (device 2 or 3), unlock as guest (Scan) or host (Unlock, then the
  vault name), and the live-sync link, with files in the vault (their blobs
  sent over the link); Rename vault as guest of the Mac, and Add device in all three roles (host, the other device that has the vault, the new device). Also an Android autofill service ("Open in app").
- `:app` (`com.vulti.devicetest`): the on-device test of the core and the
  hardware keystore.

## Layout

`vault/src/main/java/com/vulti/engine/` is plain Kotlin with no Android
imports, tested on the desktop JVM:

| File | What |
|---|---|
| `Wire.kt`, `Json.kt` | frames, base64, `Channel` (sealed send + reader thread), `HubFinder` / `Advertiser` interfaces |
| `Engine.kt` | `readScan` (QR to offer, vault name, purpose), setup (guest; also saves the decoy vault the Mac sends), unlock as guest (`join`) and host (`host`) of whatever the name found (`Located`); both end unlocked. Rename vault (`rename`) as guest of the Mac; Add device as host (`hostAddDevice`), as the other device that has the vault (`survive`) and as the new device (`addAsNewPhone`); the phones' `share` session as owner (`hostShare`) and member (`joinShare`); Export emergency key as host (`exportEmergencyKey`) and as one of the other devices (`emergency_request` in `join`); Add device with the emergency key (`addDeviceWithKey`, and `"emergency": true` on the new device) |
| `Emergency.kt` | the emergency key without the network: `isKey`, `open` (wrong passphrase), `recover` (this device's share and the key's, unlocked here alone, no link) |
| `Link.kt` | the open link: `summary` / `delta` / `changed`, `ping`, 50 s loss, `bye`; `blob_want` / `blob` / `blob_none` (one 262144-byte piece per loop turn) |
| `VaultSession.kt` | the unlocked vault: add / edit / delete / resolve, items (`addItem`, `editItem`), files (add, edit, open, missing blobs, `goneBlobs` deleted after every reconcile), reconcile, `changed` detection; in the real vault also the decoy: `keepDecoy` after every reconcile, `setInDecoy`; sharing: the shared state (`setShared`, `setShareAll`, members), taking in a member's saves, the sealed package |
| `Quick.kt` | quick tier of the main vault: Get, locked Add (into the inbox), rebuild policy; site-field parsing; a member's package opened and its quick store built under the scan's one approval |
| `Items.kt` | cards, IDs, Wi-Fi, notes and SSH keys: new and edited item entries from the core's `itemKinds()` |
| `ListModel.kt` | list search, sort, the filter (Passwords / Files / 2FA / the item kinds / All) and the decoy pill's filter, a file's row text ("PDF · 1.2 MB"), which files Open can show, pending-save banner |
| `ListModel.kt` | list search, sort, the All / Logins / Files filter and the decoy pill's filter, a file's row text ("PDF · 1.2 MB"), which files Open can show, pending-save banner |
| `Health.kt` | password health of the unlocked vault (the core's report) and the optional Have I Been Pwned range check (`BreachCheck`, fetch injectable); memory only, cleared at lock |
| `AutofillPolicy.kt` | which site an autofill request is for |
| `Store.kt` | what is persisted: `Slot` (one vault's sealed blob, found by name), `Located` (what a name finds: the vault, or else the decoy vault), `Vaults` (`locate`, fillers, main vault, inbox, delete, migration, membership: accept, leave, saves to send), `BlobStore` (files by blob id, checked with `isFileBlobId`), `DeviceStore` (the files) |
| `Backup.kt` | Backup and export text and helpers; `VaultSession` writes a backup straight to the chosen stream, restores one through the sync path, and makes the logins CSV |

`vault/src/main/java/com/vulti/app/` is the Android side: `ui/` (every
screen in Jetpack Compose with Material 3: `Screens.kt` and `HealthScreens.kt`, plus `Model.kt` for
the `UiState` / `Actions` the screens use, `Export.kt` for Settings, Backup and export, `Theme.kt`, `Icons.kt`),
`MainActivity` (hosts the UI and connects it to `Controller`), `Controller`
(state machine), `Keys`
(AndroidKeyStore: identity, quick key), `FileStore`,
`NsdHubFinder` / `NsdAdvertiser` (`_vulti._tcp`), `QrScanner` (CameraX +
ZXing), `Biometrics`, `Autofill` + `FillActivity`, `ShareActivity` (Vulti in the share sheet), `VultiApp` (background
lock, clipboard clear, save hand-off), `Preview` (Open: images, text and PDF
shown from memory), `PhotoCamera` (+ Take Photo: CameraX capture into
memory), `PhotoPrep` (a photo decoded, turned upright, scaled to 4096 px at
most and re-encoded as a JPEG, then `engine/PhotoClean.strip`: no EXIF, GPS,
XMP or comment is sealed). + Choose from Photos is the system photo picker
(`PickMultipleVisualMedia`, up to 20, no permission). A login's detail shows
its **Password history** (folded, masked, Copy); every edit goes through
`withPasswordHistory` in `VaultSession.edit`.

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
For vaults on a device it checks: the filler slots, one vault per phone (a
pair code for any name is refused once it has one), delete keeping the slot
count and removing that vault's blobs (and no others), a
locked save going to the inbox and joining the main vault at its unlock, a
vault that is not main never touching the quick store, and the migration of
a vault stored before slots existed.
For Rename vault, hosted by the test Mac, it checks: nothing is written before
`rename_commit`; a cancel on the phone or the Mac with one phone ready changes
nothing; a wrong challenge is refused; a rename started from the decoy runs the
same messages to the same result and writes nothing; after the real rename the
new name opens the vault with the same log, share and device id, the slot
count is unchanged, the old name opens the decoy, the decoy slot and main-vault files are untouched, and an
unlock under the new name works; a rename to the current name changes nothing;
and a connection lost after `renamed` leaves both names opening the vault.
For Add device, hosted by a test Mac written from the document, it checks: a
run from the decoy vault takes the same steps and screens, then ends with
"Could not add the device" on both phones and saves nothing anywhere; after the
real run the new phone has the lost phone's id; all three hold the new roster
(only the lost phone's key changed); every share is at the old epoch + 1 with
the same vault key; the new phone holds the vault as its main vault, and both
phones' decoy slots hold the new share; the new phone unlocks with the Mac
(and gets the entries) and with the other phone, also into the decoy vault;
the lost phone still holds its old share, but cannot unlock with the Mac or
the other phone, and its old partial no longer combines with the Mac's.
Then a phone hosts (`Engine.addDevice`): from the decoy vault all three end
with "Could not add the device" and nothing is saved; for real, the two
phones replace the lost Mac, the new device takes id 1, all three hold the
new roster and shares at the next epoch with the same vault key, the
replacement unlocks with a phone and gets the entries, and the old Mac can
no longer unlock.
For the emergency key (`docs/APP-PROTOCOL.md` "The emergency key"), on three
phones: a key that cannot be sealed (passphrase too short) fails on all three
before anything is saved; an export hosted by a phone gives a 172-character
`VULTIK1` key and moves every share (vault and decoy slot) to the next epoch
with the same vault key; the key, its passphrase and either other phone open
the vault with its entries; a wrong passphrase fails, and the key alone does
not open the vault; an export from the decoy vault runs the same steps on all
three, saves nothing, and gives a key of the same length that opens with its
passphrase but opens no vault, while the real key still works; a second
export makes the first key stale on every phone; Add device with the key
(no first code) gives the new device the lower free id, it unlocks with the
survivor and gets the entries, the key is spent, and the replaced phone can
no longer unlock.

For sharing (`docs/APP-PROTOCOL.md` "Sharing"), with the test Mac written from
the document as host and as guest, and a member phone written from the
document: Share / Stop sharing and Share all, files refused; a new phone asked
about and added, Don't refused with `share_denied`, a known member answered with
no question, a removed one sent `share_removed` and left; the membership's
fields; a member's Get finds only what is shared, its Add is a locked save
delivered on the next scan (a new login becomes an entry that is shared, a
change a pending save), at most 256 saves at a time and none over 65536 bytes;
a package opens only with the member's own device key, an older `seq` is
ignored; the owner answering after the guest's approval window still
shares, and a lapsed approval is asked again; a real member scanning the owner
in its decoy vault (or a decoy member the real vault) is denied by the vault
mark and keeps its membership, quick store and inbox, then updates normally
from the right vault; a phone with its own vault cannot join, a member cannot set up and
reaches only its own owner; and the decoy vault's sharing never touches the
real vault's.
For the decoy vault it checks: after setup both phones hold the decoy vault the
Mac sent, in the decoy slot; a wrong name unlocks it on host and guest (also as
guest of the Mac) with the QR carrying the name as typed, and the right name
opens the real vault by the same steps; the decoy starts empty with a decoy
state of its own that names no vault, "Show in decoy" inside it changes only
that state, and it never touches another slot, the quick store or the inbox; a
login chosen
in the real vault appears in that phone's decoy slot at once and in the linked
phone's after sync (each read from the stored blob alone); a password change,
Remove from decoy and deleting the login follow; a file is never mirrored, even
when a record lists it; edits made inside the decoy are overwritten at the next
real unlock, which leaves exactly the chosen logins; a vault with no decoy
state gets one at its first real unlock, the same on both phones; delete
removes both slots and keeps the slot count; and Delete vault asked for in the
decoy leaves fresh fillers only, with nothing openable by any name.

## Storage

Everything is under `noBackupFilesDir/vulti` (`FileStore`), laid out as
`docs/APP-PROTOCOL.md` "Vaults on a device" says:

| Path | What |
|---|---|
| `slots/<tag>` | the vault under the tag of its name, and its decoy vault under the tag of `VaultSlot.decoy`: each `VaultSlot.seal` of the JSON blob (key share, vault, log, roster, peer device names). 5 to 11 `decoyVaultSlot()` filler files are written when the directory is created, at first start, and one more for each slot that Delete vault removes |
| `main.vault` | the main vault's public `Vault.toBytes()`; absent when the phone has no main vault |
| `quick.bin` | the main vault's quick store |
| `inbox/<random>` | locked saves: 8 bytes of SHA-256(`Vault.toBytes()`), then the sealed entry |
| `member.json` | a member's membership (`Membership`, the JSON of `docs/APP-PROTOCOL.md` "Sharing"), beside the main vault's files and never in a slot; absent when the phone is not a member. A member's `main.vault` is the owner's published vault |
| `blobs/<blob id>` | the encrypted files of every vault on the phone (`sealFile`), named by blob id; a name that fails `isFileBlobId` is never used as a path. Deleted when a reconcile lists the id in `goneBlobs`, and with Delete vault (that vault's last `blobs` list) |

A decrypted file is never written to storage by Vulti: Open decodes an image
or a text from memory and gives a PDF to `PdfRenderer` through an anonymous
memory file (`memfd`), all dropped when the preview closes and at lock, so
there is no preview copy to remove at app start. Export writes the decrypted
file only where the user picks in the system "save as" dialog. While the
system picker, photo picker or "save as" dialog is in front, going to the
background does not lock (the idle auto-lock still does). A photo, picked or
taken, is read into memory, re-encoded and sealed there; no copy of it is
written anywhere but the blob store.

No file, preference, log line or Intent holds a vault's name or tag. A name is
in memory only on the screens that show it and, with the `VaultSlot`, while
that vault is unlocked. A slot is derived with the quick key, so always within
the 15 s after a BiometricPrompt: the one after a scan ("Unlock <vault>?" /
"Add vault <vault>?") or after typing the name for Unlock. Setup derives its
slots first and keeps them, because the Mac may wait longer than that for the
second phone.

## The decoy vault

`docs/APP-PROTOCOL.md` "The decoy vault", `docs/APP-UI.md` "Decoy vault".

- **Finding a vault for a name** is `Vaults.locate`: the name's slot and the
  decoy slot are both derived under the one approval (always both, whichever
  holds the vault). The name's slot holds a vault: that is the real one, and
  the decoy slot stays in memory with it while it is unlocked. Otherwise the
  decoy slot's vault is unlocked, through the same engine code, screens and
  messages, with the QR carrying the name as typed. Only a phone with neither
  shows "No vault on this phone"; only such a phone accepts a pair code.
- **Which one is open** is `VaultSession.isDecoy`, set from how the vault was
  found and held in memory only until lock. No file, preference, log line,
  Intent or saved instance state says it, and it is not in `UiState`: the
  screens cannot differ by it.
- **Keeping it up to date** is `VaultSession.keepDecoy`, run inside every
  reconcile of the real vault: the first one after an unlock (with a link, when
  the peer's first delta arrives) and after every change, local or from the
  link. It gives a vault without a decoy one, makes the decoy slot hold that
  decoy vault, and calls `mirror` with the chosen logins. It never runs in the
  decoy vault. `VaultSession.setInDecoy` adds or removes a login.
- **In the list** (the same in both vaults): the pill `<name as typed>` |
  `decoy` above the search field, a "decoy" label on the rows that are marked,
  a long press on a login for Add to decoy / Remove from decoy, and the switch
  "Show in decoy" on its detail. Files offer none of it.
- **The decoy vault looks exactly like a real one**, Settings included. To have
  the same controls it gets a decoy state of its own at its first reconcile
  (`decoyEntry` with an empty `vault` and no ids); "Show in decoy" there changes
  that state's ids and nothing else: no `createDecoy`, `openDecoy`, `mirror` or
  write to another slot. Behind the same look (`Controller`):
  - The decoy vault is never the main vault: no quick-store rebuild, no inbox.
    (There is no "Use for Get and Add" setting: a phone's one real vault is
    always the one Get and Add use.)
  - **Delete vault** (same confirmation) removes every Vulti vault file on the
    phone (`Vaults.wipe`): the real vault's slot cannot be found without its
    name, so all of `slots` goes and starts again with fresh fillers, with the
    main vault's marker, quick store and inbox, and every blob. The phone then
    has no vault, as after a real delete.
  - A browser Save while it is open is saved into the open list as always and
    also put in the main vault's inbox (sealing needs no key, so no prompt), so
    it is not lost when the next real unlock rewrites the decoy.
- A vault set up before this feature has no decoy until its first unlock by
  name; until then another name finds nothing on that phone.

A vault stored by an earlier version (`state.json`, `vault.bin`, `log.bin`,
`share.enc`) keeps serving Get and Add, and at the first approved Scan or
Unlock it moves into the slot for the name "main" and becomes the main vault;
the old files and the keystore key that wrapped the share are then deleted.

## Rename vault

`docs/APP-PROTOCOL.md` "Renaming the vault". The Mac hosts; a phone is only
ever the guest and stays locked. After a Scan and its one approval the first
message is `unlock_request` or `rename_request`; for the second
`Engine` (`rename`) checks the challenge against the vault the name found,
derives the new name's slot under the same approval, answers `rename_ready`
and waits ("Renaming vault / New name: <name>", Cancel works; like setup it
keeps running in the background while the other phone scans). On
`rename_commit` it writes the vault into the new slot and answers `renamed`
(from here Cancel does nothing); on `rename_done` it removes the old slot
(`Vaults.retire`; no filler, the new slot took its place, so the slot count is
unchanged), and the phone shows "Renamed / Unlock with
<new name> from now on". Without `rename_done` both slots stay. In the decoy
vault, and when the new name's slot is the vault's own, the same messages and
screens run and nothing is written or removed. Neither name is stored or
logged (`Outcome.Renamed` prints as "Renamed"). A new name whose slot already
holds another vault (a phone with two vaults from an earlier version) is
refused with "Not renamed" before `rename_ready`.

## Add device

`docs/APP-PROTOCOL.md` "Adding a device". A new device takes the place of a
lost one, the Mac included. A phone can take any of the three roles:

- **Host**: Settings, Add device (with a (?) for "Replacing a device"). After
  biometrics the phone locks (its key share is about to change), finds the
  vault again under its name and shows two codes (`Engine.addDevice`,
  `hostAddDevice`): "Scan with your other device", an ordinary unlock code,
  then "Now scan with the new device" (purpose reshare). It relays the peer
  link between the two, reshares its key share with the other device, sends
  the new device the vault, saves, sends `add_commit`, and shows "Device
  added / Your lost device can no longer unlock the vault". In the decoy
  vault it ends with "Could not add the device" before anything is saved.
- **The other device that still has the vault** scans the host's first
  code. After its one approval the first message is `add_request`; `Engine`
  (`survive`) checks the challenge as for an unlock, shows "Adding a device
  / Now scan <host> with the new device" (like setup it keeps running in the
  background while the new device scans), and reshares its key share with
  the host (`ReshareSession` with the two ids). Its share for the new device
  goes only over the peer link (relayed by the host; the lower id makes the
  offer, the same code as setup). On `add_commit` it writes the new share
  and roster into the vault's slot and the decoy slot (`Vaults.reshared`)
  and answers `saved`; then "Device added". In the decoy vault it never
  writes.
- **The new device** scans the host's second code from its home screen; it
  must have no vault, as for setup ("Add this phone to <name>?", otherwise
  "Already set up"). It takes the lost device's id (`assigned`, any of 1-3),
  learns the host's id from the roster, shows "Adding this phone", gets a
  share from the host and one from the other device (`reshareFinalize`),
  saves the vault and the decoy vault the host sends (`addAsNewPhone`; the
  first vault becomes the main vault) and shows "Phone added / Unlock with
  one of your devices to bring your passwords over". Its entries arrive at
  its first unlock.

The lost device's old share no longer combines with the new ones, and its
identity key is no longer in the roster. Neither outcome's text (which is
logged) holds the vault's name.

## Sharing

`docs/APP-PROTOCOL.md` "Sharing", `docs/APP-UI.md` "Sharing".

- **Owner** (unlocked, real or decoy vault, each on its own state): the pill
  `<name>` | `shared` | `decoy`, a "shared" label on rows, Share / Stop
  sharing in a login's long-press menu and the "Shared" switch on its detail
  (disabled while Share all logins is on; files offer neither), and Settings,
  Sharing: Share all logins, Shared with (Phone / Mac account, Remove), Share
  with a phone. Share with a phone runs `Engine.hostShare` with its own
  listener: the share QR, then "Share with <name>?" (Share / Don't) for a new
  phone, then "Shared with <name>". It needs no approval.
- **Member** (locked): Scan of a share QR, with or without a vault of its
  own (what it is given goes in `member/`, beside it). It connects, and
  when the package arrives (`EngineListener.onShareApproval`, so the owner's
  answer can take its time) one BiometricPrompt ("Get shared logins?") covers
  opening the package (one key operation) and rebuilding the quick store
  (inside the 14 s window); a lapsed approval is asked for again. Then
  "Shared by <name>" or "Updated". `share_hello` carries the membership's
  vault mark: an owner whose unlocked vault has another mark (its decoy, say)
  answers `share_denied`, and the member keeps everything ("Not shared").
  The owner waits up to 120 s for `share_done`. Saves waiting in the inbox go with each scan and are removed
  when the package arrives. Get, Fill and Add then work as with any main vault;
  Add says "Saved. Scan <name>'s code to send it." The locked home shows
  "Shared by <name>" with Leave. A member cannot set up a vault ("Already set
  up") until it leaves.
- The share QR names no vault and holds no secret, so its screen and "Share
  with <name>?" are not `FLAG_SECURE`; the vault list, details and Settings are.

## Install and launch

```sh
adb install -r android/vault/build/outputs/apk/debug/vault-debug.apk
adb shell am start -n com.vulti.app/.MainActivity
adb logcat -s Vulti         # engine outcome and NSD warnings (never secrets)
```

Settings (gear) → Delete vault removes the unlocked vault and its decoy vault
from this phone (their slots, each replaced by a filler; the keys stay). Asked
for while the decoy vault is open it removes every vault file on the phone. To start over on one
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
| Working | `finding`, `finding-phone`, `paired`, `creating`, `unlocking`, `renaming`, `renamed`, `adding`, `adding-new`, `added`, `added-new`, `failed-add`, `busy`, `busy-nowifi` |
| Unlock | `name` (whatever is typed leads to the code), `no-vault` and `no-vault-nowifi` (a phone with no vault at all), `code`, `code-nowifi`, `denied`, `failed`, `failed-long`, `failed-setup` ("Already set up") |
| Locked home | `home-novault` and `home-novault-nowifi` (no main vault: Scan and Unlock only), `home`, `home-nowifi`, `home-found`, `home-found2`, `home-none`, `home-saved`, `add-locked`, `add-locked-prefilled` |
| Vault list | `list` (one pending save), `list-pending`, `list-clean`, `list-notlinked`, `list-neversynced`, `list-empty`, `list-loading`, `list-sort`, `list-search`, `list-nomatch` |
| Entry | `detail`, `detail-long`, `detail-note`, `detail-delete`, `detail-gone`, `add`, `edit`, `save-from-browser` |
| Files | `list-files` (logins and files, filter shown), `list-filter` (filter menu open), `list-only-files`, `list-search-file`, `add-menu` (+ offers Login and File), `list-empty-menu`, `add-file`, `add-file-toolarge`, `file` (On this device), `file-missing` (Not on this device yet), `file-nopreview`, `file-delete`, `edit-file`, `preview-image`, `preview-text`, `preview-pdf` |
| Decoy | `list` and the other list screens show the pill and the "decoy" labels, `list-decoy` (the pill on decoy), `list-decoy-search`, `list-decoy-none`, `list-row-menu` (the long-press menu: Add to decoy), `detail-decoy` (the switch on), `detail` (off). The decoy vault has no screens of its own: it looks the same |
| Sharing, owner | `list` shows the "shared" labels, `list-shared` (the pill on shared, with Show share code and the Shared with rows: up to date, update waiting, never connected), `list-shared-none`, `list-shared-nobody` ("Not shared with anyone yet"), `list-shared-all`, `list-row-menu` (also Share / Stop sharing), `detail-shared` (the switch on), `detail-shared-all` (on and disabled), `settings-sharing` (two phones and a Mac account), `settings-sharing-none`, `settings-remove-member`, `share-code`, `share-code-nowifi`, `share-ask`, `shared-with` |
| Sharing, member | `share-finding`, `shared-by`, `shared-updated`, `share-own-vault`, `share-denied` ("Not shared"), `share-removed` ("No longer shared"), `home-member`, `home-member-saved`, `home-member-leave` |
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
- The same key derives a vault's slot from its name and the decoy slot (one
  operation each), which is why every Scan and every Unlock starts with a
  BiometricPrompt.
- The quick store belongs to the main vault. It is rebuilt after each
  reconcile while that vault is unlocked (never from another vault), but only
  inside the 14 s after an approval: the unlock approval itself (guest: the
  prompt after the scan; host: the prompt after the vault name), a Fill,
  or, if changes arrived later, one "Update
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

## Share sheet

`ShareActivity` takes text shared to Vulti (`ACTION_SEND`, `text/plain`) and
uses the first https or http address in it. It shows the site with **Get**
(biometrics, one lookup for exactly that site as Fill does it, then the
login with Copy for username, password and one-time code; a copy is marked
sensitive and cleared after a minute) and **New login** (the app's Add form
with the site and, as the login page, the shared address without its query
or fragment). The window is `FLAG_SECURE` in release builds. Not yet run on
a device.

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
