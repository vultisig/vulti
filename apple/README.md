# Vulti for Apple platforms

One SwiftUI codebase. The Mac and the iPhone run the same app
(docs/APP-UI.md) over protocol v3 (docs/APP-PROTOCOL.md).

| Target | Platform | Bundle id | What |
|---|---|---|---|
| `Vulti` | macOS 14+ | `com.vulti.mac` | The app (device 1; hosts setup). Bundles `vulti-native-host`. |
| `VultiNativeHost` | macOS CLI | `com.vulti.native-host` | Chrome native-messaging helper, in `Vulti.app/Contents/MacOS`. |
| `VultiPhone` | iOS 17+ | `com.vulti.phone` | The app (device 2 or 3). Embeds `VultiAutoFill`. |
| `VultiAutoFill` | iOS 17+ | `com.vulti.phone.autofill` | AutoFill Credential Provider (Fill; Save on iOS 26.2+). |
| `VultiHarness` | macOS CLI | – | Loopback test of every engine. |

The Rust core is linked from `../bindings/ios/VultiFFI.xcframework`, and
`../bindings/swift/vulti_ffi.swift` is compiled in place. Rebuild both together
whenever the core changes (`sh ../scripts/build-ios.sh`); a mismatch crashes at
startup with a UniFFI checksum error.

## Layout

- `Shared/Core/`: UI-free engines (also built into the harness and the AutoFill extension).
  - `Wire.swift`, `Connection.swift`, `Async.swift`: framing, `FramedConnection`, `SecureChannel`, mailbox.
  - `HostServer.swift`: NWListener + Bonjour `_vulti._tcp`; created only while a QR is shown.
  - `HostLocator.swift`: NWBrowser and the "try every host" connect loop.
  - `Setup.swift`: setup, Mac host (`SetupHost`) and phone guest (`SetupGuest`).
  - `Unlock.swift`: `UnlockHost` / `UnlockGuest` (partials both ways), device names, failure lines.
  - `AddDevice.swift`: Add device in all three roles, from any device: host (`AddDeviceHost`), the other device that has the vault, the new device (`AddDeviceGuest`). A lost Mac is replaced the same way.
  - `EmergencyKey.swift`: the emergency key: Export as host (`EmergencyHost`) and guest (`EmergencyGuest`, inside the unlock answer), opening a scanned key, and Add device with the key (`AddDeviceHost.runWithEmergencyKey`).
  - `Link.swift`: the open link: `summary`/`delta`/`changed`, `ping` (20 s), lost (50 s), `bye`; files with `blob_want`/`blob`/`blob_none` (pieces of 262144 bytes, sent by their own task so the link keeps reading).
  - `VaultSession.swift`: actor that serialises every log operation of an unlocked device.
  - `UnlockedDevice.swift`: session + link + quick-store rebuilds; what the apps mirror.
  - `QuickTier.swift`, `DeviceKeys.swift`: Get, locked Add, rebuild; Secure Enclave key-agreement key and `LAContext` grants.
  - `EntryList.swift`: search, sort, the list filter, new/edited entries.
  - `Items.swift`: cards, IDs, Wi-Fi, notes and SSH keys: new and edited item entries from the core's `itemKinds()`.
  - `SharedContainer.swift`: the main vault's files (public vault, quick store, inbox of locked saves); on the iPhone in the App Group, shared with AutoFill.
  - `BrowserBridge.swift`: Mac socket server for the native-messaging helper, with the peer check.
  - `Storage.swift`, `VaultOps.swift`: identity key, the blind vault slots (`VaultStore`), the main vault; entry operations.
  - `Sharing.swift`: sharing chosen logins (`ShareOps`: the vault's `SharedState`, packages, vault mark); a member's `Membership` (`member/membership.json`, beside the main vault's files) and `MemberOps` (accept a package, list its sites, leave).
  - `ShareSession.swift`: the `share` session: `ShareHost` (owner, unlocked: Share / Don't, update, `share_removed`, taking in saves) and `ShareGuest` (another person's phone).
  - `SharedFolder.swift`: Mac accounts through `/Users/Shared/Vulti` (cards, packages, `.removed`, the shared inbox; only regular files, not links, at most 1 MiB, owned by the right account); `MacMember` (offer, Use, refresh at Get, deliver, leave). Root and file-owner check are injectable for the harness.
  - `HealthModel.swift`, `BreachCheck.swift`: password health of the unlocked vault (the core's report, memory only) and the optional Have I Been Pwned range check (fetch injectable; never used by Get or AutoFill).
  - `BlobStore.swift`: the `blobs` directory (app's own directory, never the App Group), one file per blob id; `VaultFiles` (seal, edit, open a file entry).
- `Shared/UI/`: the app's model and every view, shared by Mac and iPhone. `FileViews.swift`: the file form and detail (Quick Look, Export). `EmergencyModel.swift`, `EmergencyViews.swift`: Export emergency key, the key's QR and Save image, opening with the key. `SharingModel.swift`: sharing in the model (owner's Settings, Sharing and the share QR; a member's locked home).
  - `Backup.swift`: the encrypted backup (made in memory, restored from the file a blob at a time through the sync path) and the logins CSV.
- `Shared/UI/`: the app's model and every view, shared by Mac and iPhone. `FileViews.swift`: the file form and detail (Quick Look, Export). `BackupViews.swift`: Settings, Backup and export. `SharingModel.swift`: sharing in the model (owner's Settings, Sharing and the share QR; a member's locked home).
- `Shared/UI/`: the app's model and every view, shared by Mac and iPhone. `FileViews.swift`: the file form and detail (Quick Look, Export). `ItemViews.swift`: the item form and detail (secrets masked, Copy, Wi-Fi Show QR). `SharingModel.swift`: sharing in the model (owner's Settings, Sharing and the share QR; a member's locked home).
- `Shared/UI/`: the app's model and every view, shared by Mac and iPhone. `FileViews.swift`: the file form and detail (Quick Look, Export). `SharingModel.swift`: sharing in the model (owner's Settings, Sharing and the share QR; a member's "with me" list and Leave).
- `Shared/UI/`: the app's model and every view, shared by Mac and iPhone. `FileViews.swift`: the file form and detail (Quick Look, Export). `HealthViews.swift`: the Password health row and page, the detail's flags, Change password on site, the breach switch. `SharingModel.swift`: sharing in the model (owner's Settings, Sharing and the share QR; a member's locked home).
- `Mac/VultiMacApp.swift` also locks the vault when the screen locks, the Mac sleeps or another account is switched to.
- `Mac/`, `Phone/`: app entry points and platform glue, each with its `QRScanner` (the Mac's uses its camera with Vision). `NativeHost/`: the helper. `AutoFill/`: the extension.
- `Harness/`: loopback test (`main.swift`), sharing (`ShareTest.swift`: phones over the loopback, Mac accounts through a temp shared folder with simulated file owners) emergency key (`EmergencyTest.swift`: export, recovery with one device, revocation, the decoy) and the browser-relay test.
- `Harness/`: loopback test (`main.swift`), sharing (`ShareTest.swift`: phones over the loopback, Mac accounts through a temp shared folder with simulated file owners) backup and export (`BackupTest.swift`) and the browser-relay test.
- `Harness/`: loopback test (`main.swift`), password health (`HealthTest.swift`, the breach check with a fake fetch), sharing (`ShareTest.swift`: phones over the loopback, Mac accounts through a temp shared folder with simulated file owners) and the browser-relay test.
  - `Photos.swift`: a photo made ready to seal, in memory: turned upright, at most 4096 px, JPEG 0.85 through ImageIO, then `Photos.strip` drops every metadata segment (EXIF, GPS, XMP, IPTC, comments).
- `Shared/UI/`: the app's model and every view, shared by Mac and iPhone. `FileViews.swift`: the file form and detail (Quick Look, Export). `PhotoViews.swift`: + Take Photo (iPhone camera sheet), + Choose from Photos (`PhotosPicker`, up to 20, no photo-library permission), the Mac's Continuity Camera import (File > Import from iPhone or iPad), and a photo's picture in its detail. `VaultViews.swift` `PasswordHistorySection`: a login's earlier passwords; edits go through `withPasswordHistory` (`EntryList.edited`). `SharingModel.swift`: sharing in the model (owner's Settings, Sharing and the share QR; a member's locked home).
- `Mac/VultiMacApp.swift` also locks the vault when the screen locks, the Mac sleeps or another account is switched to.
- `Mac/`, `Phone/`: app entry points and platform glue, each with its `QRScanner` (the Mac's uses its camera with Vision). `NativeHost/`: the helper. `AutoFill/`: the extension.
- `Harness/`: loopback test (`main.swift`), password history across two devices and photo metadata stripping (`HistoryPhotoTest.swift`), sharing (`ShareTest.swift`: phones over the loopback, Mac accounts through a temp shared folder with simulated file owners) and the browser-relay test.

## Build

```sh
cd apple
xcodegen generate     # from project.yml (team VZ8YL6UYJY is set there)
xcodebuild -project Vulti.xcodeproj -scheme Vulti -configuration Debug -derivedDataPath build -allowProvisioningUpdates build
xcodebuild -project Vulti.xcodeproj -scheme VultiHarness -configuration Debug -derivedDataPath build -allowProvisioningUpdates build
xcodebuild -project Vulti.xcodeproj -scheme VultiPhone -destination 'id=<iPhone udid>' -configuration Debug -derivedDataPath build -allowProvisioningUpdates build
# no iPhone attached: compile for the Simulator (the xcframework's simulator slice is arm64 only)
xcodebuild -project Vulti.xcodeproj -scheme VultiPhone -destination 'generic/platform=iOS Simulator' -configuration Debug -derivedDataPath build CODE_SIGNING_ALLOWED=NO ARCHS=arm64 build

build/Build/Products/Debug/VultiHarness                       # -v for a frame log
build/Build/Products/Debug/VultiHarness --helper "$PWD/build/Build/Products/Debug/Vulti.app/Contents/MacOS/vulti-native-host"
build/Build/Products/Debug/VultiHarness --probe               # list hosts advertising on this network
```

The Mac AutoFill extension (`VultiMacAutoFill`, for Passwords > Export to
app) needs a Mac provisioning profile. The first time, build the Vulti scheme
once from inside Xcode (signed in under Settings > Apple Accounts): that creates
and caches the profile, which `xcodebuild -allowProvisioningUpdates` then
uses. If Xcode's own build copy registers its extension instead of
`build/…/Vulti.app`, re-register ours:
`pluginkit -a apple/build/Build/Products/Debug/Vulti.app/Contents/PlugIns/VultiMacAutoFill.appex`.

## Export to app (iOS / macOS 26+)

Turn Vulti on in AutoFill & Passwords (Mac: System Settings > General; iPhone:
Settings > General). Passwords > Export to app then lists Vulti; the app
receives the import (see docs/APP-UI.md "Importing passwords").

## Chrome (Mac)

Load `../extension` unpacked in Chrome. Its manifest `key` fixes the id to
`cdjidhmjomifpbpcpkfaafcplpjeffge`. On every launch the Mac app writes
`~/Library/Application Support/Google/Chrome/NativeMessagingHosts/com.vulti.host.json`
pointing at its bundled `vulti-native-host`, which relays to the app over
`~/Library/Application Support/Vulti/browser.sock` and starts the app if needed.
This replaces the development host registration of `scripts/install-dev-host.sh`.

Firefox: `scripts/build-extension.sh` writes the Firefox build to
`target/extension/firefox` (add-on id `vulti@vulti.app`); load it from
`about:debugging`. When Firefox has a profile, the Mac app also writes
`~/Library/Application Support/Mozilla/NativeMessagingHosts/com.vulti.host.json`
with `allowed_extensions`.

## iPhone AutoFill

Settings > General > AutoFill & Passwords: turn on Vulti. In a login form tap
the key icon / Passwords and choose Vulti: Face ID, then the login for that
site. The extension shares the quick store (App Group `group.com.vulti.shared`)
and the quick device key (keychain group `<team>.com.vulti.shared`) with the
app; the key share stays in the app's own keychain group.

## Storage

| What | Where |
|---|---|
| Identity key | Secure Enclave P-256 signing key, handle in the Keychain; software fallback ("software key"). |
| Quick device key | Secure Enclave P-256 key-agreement key, access control `privateKeyUsage + userPresence`; handle in the Keychain (iPhone: shared group). Software fallback. |
| Vaults | `slots/` under `~/Library/Application Support/Vulti/` (iOS: the app container): one encrypted file per vault, named by a tag that only the quick device key and the vault's name give, among decoy files. Each holds the key share, roster, vault, log and device names. No list of vaults or names exists anywhere. |
| File blobs | `blobs/` next to `slots/` (iOS: the app container, not the App Group): one file per blob id, shared by all vaults on the device. Decrypted copies for Quick Look only under the app's temporary directory (`vulti-preview/`), removed on preview close, lock and app start. |
| Main vault (the one Get and Add use) | Mac: `vault.bin`, `quick.bin`, `inbox/` next to `slots/`. iPhone: the same in the App Group container, for AutoFill. |
| Membership (a device that others share with) | `member/` beside the main vault's files: `membership.json`, `vault.bin` (the owner's public vault), `quick.bin` (the shared logins), `package.bin` (the last package, sealed to this device) and `inbox/`. |
| Sharing with other Mac accounts | `/Users/Shared/Vulti/` (`people/`, `shares/`, `inbox/`): public or sealed only, folders 0777, files 0644, no data protection. |

A vault stored by the earlier single-vault version (key share in the
Keychain, `roster.json`, `vault.json`, `log.json`) is moved into the slot
for the name "main" at the first Unlock or Scan.

The Mac build has no keychain-access-groups entitlement, so its items go to the
login keychain (`keychain: using login keychain` in the log), where the
accessibility class is not enforced.
