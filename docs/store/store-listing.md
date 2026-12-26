# Vulti store listings (draft)

Character counts were checked with a script; the limits are in brackets.
Claims here are limited to what the code and docs/SPEC.md back.
Publisher, URLs and email are the live site's (vulti.org/privacy.html).
The OWNER notes are filled in before submitting.

---

## Apple App Store (iPhone)

Mac: the Mac app has no App Sandbox entitlement (it writes browser
native-messaging manifests and uses /Users/Shared/Vulti), so it cannot go on
the Mac App Store as built; it ships as a notarized Developer ID download.
The text below is for the iPhone app.

**Name** [30]: `Vulti Password Manager` (22)

**Subtitle** [30]: `Passwords split across devices` (30)

**Promotional text** [170]:
`Keep passwords on your devices with no Vulti account or master password. Open your vault with two devices, or one device and an offline key.` (140)

**Description** [4000]:

```
Vulti is a password manager with no master password and no Vulti account. Your devices store the encrypted vault. Vulti hosts no copy.

Full unlock takes two matching key parts. Use two trusted devices, or one device with a picture key or a passphrase-protected QR code.

HOW IT WORKS
• Choose a vault name and one, two or three devices. Have each additional device scan the setup code.
• The creating device generates the full vault secret. With two devices, the first also makes the emergency part and sends it to the second over an encrypted connection. Both temporarily hold two parts during setup and keep an encrypted copy of the emergency part for picture recovery. Save your emergency key offline, separate from both devices.
• A two-device unlock opens the vault on both. Each can read it independently until it locks. Software running on either device could copy the vault secret.
• A locked device with just its own part cannot open the full vault. Approve a lookup with Face ID, Touch ID or your passcode to see matching logins from a separate local store. One search can show several matches.
• Reachable devices sync automatically, even when locked. Keep Vulti open on your phone. Vulti can contact public relays at startup. Connections can be direct or carry encrypted data through relays run by Tailscale or n0 (iroh).

WHAT IT HOLDS
• Logins and passkeys, with AutoFill in Safari and apps
• One-time 2FA codes, set up by scanning a site's QR code
• Files and photos, payment cards, IDs, Wi-Fi networks, secure notes and SSH keys
• Password history for each login

ALSO
• Keep a second vault on the same device, with its own name, decoy and colour.
• Save a login while locked. New entries can join the vault at the next unlock.
• While locked, showing a 2FA code normally requires another device. Full unlock or the per-login Code on one device option lets one device show both factors.
• A different valid name opens a decoy after the usual unlock steps. It includes selected logins and, by default, retired logins. Holding Get also searches logins shared with you.
• Share selected logins, including passwords and notes. Recipients can request codes and keep copies. Approving a request sends the current and next codes.
• Find reused, weak and old passwords. The optional breach check sends a short hash prefix. Failed requests can leave results incomplete.
• Import from Apple Passwords, Safari or Chrome. Export an encrypted vault backup.
• Open source (Apache 2.0). The same Rust core runs in every Vulti app.

GOOD TO KNOW
• Keep your vault name available for normal unlock. We cannot recover it.
• With three devices, any two can open the vault. Export an optional extra emergency key while all three are available.
• Two remaining devices or one device and a valid emergency key can add a replacement. After using the key to replace a device, export a fresh one. Replacement changes the parts but keeps the same vault secret. It cannot wipe a lost device. Change any passwords that could have been exposed.
• A backup supplies no extra key part. If you lose both devices of a two-device vault, the emergency key alone cannot open a backup.
• With one device, save both the picture key and the QR code, remember its passphrase and update your backup regularly. If you lose the device, you need the backup and both matching keys, including the passphrase. Changes since the backup are lost.
• Vulti's cryptography has not been independently audited.

No account. No analytics. No ads.
```

**Keywords** [100]:
`passkeys,2fa,authenticator,autofill,vault,no master password,local sync,decoy,totp,otp,logins` (93)
("password manager" is in the name, which Apple searches too.)

**Category**: Primary Utilities; secondary Productivity.

**Age rating** (questionnaire): every content question "None"/"No";
Unrestricted Web Access: No (the app opens sites in the user's browser, it
has no in-app browser); Gambling: No; Contests: No; user-generated content
/ messaging: No (sharing is to the user's chosen devices only, no public
content). Result: 4+.

**App Privacy**: "No, we do not collect data" (decided 2026-12-24). Apple
counts only data kept longer than needed to service the request. n0 says it
does not record relay connections, and Tailscale says its relays "do not
log your data". The app does not publish its iroh ID to n0's DNS server.
Ask again if a relay operator or an SDK changes. Vulti hosts no vault. Devices exchange encrypted
vault data and users can share selected items with people and bots.
The app may contact tailcat and iroh relays at startup. Operators can see
IP addresses, connection identifiers, timing and traffic volume. The
optional breach check sends a five-character SHA-1 prefix. Help pages
come from vulti.org. The app has no analytics or crash reporting of its own.

**Export compliance**: uses standard encryption (P-256, P-384, ML-KEM-768,
ML-DSA-65, ChaCha20-Poly1305, SHA-256) for the user's own data protection
and authentication, from its own code rather than Apple's. The owner's answer
(2026-12-24) is exempt: `ITSAppUsesNonExemptEncryption` is `false` in the
iPhone and watch apps. For standard algorithms Apple asks for one document,
a French encryption declaration, and only if the app is distributed in France (free or paid). So
France is left out on Apple and Google Play. Before adding it, file the
declaration with ANSSI, upload it to App Store Connect, set the key to
`true` and add the code Apple gives (`ITSEncryptionExportComplianceCode`).
Apple says exempt apps may still owe the US a yearly self-classification
report (for 2026, due 1 February 2027): confirm with counsel.

**What's new** [4000] (26.9, once 26.7 is public; Apple asks for none on a first version):
`Answer a bot's request for logins while Vulti is locked: Review, approve, then Allow. It works for logins in quick access. Allow also covers a login's 2FA codes for the next 5 minutes when Vulti is unlocked. Every request now has one design and names the whole site, such as accounts.google.com. Someone you remove and add again no longer loses the logins you share. The Inbox is at the top left of the locked home, and explanations are shorter.`

**Privacy policy URL**: https://vulti.org/privacy.html  **Support URL**: https://vulti.org/docs.html  **Marketing URL**: https://vulti.org/

**Copyright**: `2026 Vulti Holdings Limited`

**App Review notes**:

```
Vulti requires no account, so there is no login to give you. A vault is created on the user's own devices, which each hold part of its key.

To test with one device: Add vault > choose the first setup (this device, a picture key and a QR code) > type a name twice > Create vault, then make the QR code (choose a passphrase) and the picture key, save both off the device (Save image), and check them. Unlock then takes the device and one of the two keys.

The + beside the logo adds a second vault. It is optional.

To test with two devices (two iPhones):
1. On device A: Add vault > choose two devices and an emergency key > type a name twice (e.g. "review") > Create vault > approve with Face ID/passcode. A QR code appears.
2. On device B: Scan > scan the code > approve with Face ID/passcode. Both devices can show the emergency key.
3. Make the emergency key that setup asks for (choose Picture, Save image, then Check key, Choose image).
4. Add a login (+). Lock. On the locked home, type the site, tap Get and approve with Face ID to see matching logins.
5. Settings > General > AutoFill & Passwords > turn on Vulti, then sign in to a site in Safari to see AutoFill.
6. To unlock again: on one device tap Unlock, type "review", scan the code with the other device and approve. Both devices unlock.
Both devices must be on the same Wi-Fi network or have internet access.

A video of the full two-device flow is attached (1 min 51 s). It was recorded in the iOS Simulator, which has no camera, so the QR code is chosen as an image there; on an iPhone, point the camera at it.

The app uses Bonjour (_vulti._tcp) on the local network. It can contact tailcat and iroh relays on launch. Vault data stays encrypted between devices. See the privacy policy for connection metadata, the opt-in breach check and help downloads.
```

---

## Google Play (Android)

**Title** [30]: `Vulti Password Manager` (22)

**Short description** [80]:
`A password manager with no master password. Full unlock takes two key parts.` (76)

**Full description** [4000]. Use the App Store description with these changes.

- Replace "Face ID, Touch ID or your passcode" with "your fingerprint,
  face or device PIN".
- Replace the first WHAT IT HOLDS bullet with "Autofill in apps and in
  Chrome, Chrome Beta, Firefox, Brave and Vanadium. Passkeys in supported
  browsers require Android 14 or later." Passkeys in
  apps are excluded.
- Android imports CSV exports from Apple Passwords, Safari and Chrome.
- Replace "in every Vulti app" with "on Android, Mac, iPhone, Windows and
  Linux". (Apple can refuse a description that names other phone systems.)

The answers below are the ones saved on the first Play app (2026-12-23).

**Category**: Tools. Tags: Password manager, Privacy & security.

**Content rating (IARC)**: "All other app types", info@vultisig.com. Users
can share content: Yes, limited to people they invite: Yes. Blocking,
reporting, chat moderation: No. Everything else: No. Result: Everyone /
PEGI 3.

**Target audience**: 18 and over. **Ads**: No. **Advertising ID**: No.
**Government app**, **financial features**, **health**: none.

**Data safety** [OWNER/LEGAL: confirm].
- Device or other IDs: collected and shared, required, processed
  ephemerally (decided 2026-12-24), for app functionality. Google counts
  data sent off the device even when it is not kept; Apple does not. The relays run by Tailscale and n0 see each device's
  connection key and IP address. Vault contents are end-to-end encrypted,
  which Google exempts. No ML Kit, Firebase, Play services or analytics
  is in the build (checked in the 0.1.25 vc3 bundle).
- Encrypted in transit: Yes. No accounts. The deletion question is optional
  and left blank.
- The optional breach check sends a five-character hash prefix. Opening
  help contacts vulti.org. Cloud backup and device transfer are disabled
  (`data_extraction_rules.xml`).

**AI-made images**: the icon, the feature graphic and the six screenshots
(their frames and captions; the app screens are real) are labelled.

**App access**: some functionality is restricted. Name: `Create a test
vault (no account needed)`. Instructions [500]:

```
No account or login exists. Create a vault on the phone:
1. Tap Add vault and pick the first setup (phone + key + code).
2. Type any vault name twice, tap Create vault.
3. Follow the steps: choose a passphrase for the QR code, make the picture key, tap Save image for each, then check them.
4. The vault opens. Tap + to add a login.
To reopen: tap Unlock, choose the saved QR code or picture, and enter the same vault name (and the passphrase for the code). A screen lock must be set on the phone.
```

**What's new** [500] (26.9):
`Answer a bot's request for logins while Vulti is locked: Review, approve, then Allow. It works for logins in quick access. Every request now has one design and names the whole site, such as accounts.google.com. A vault on one device can share with any app. Someone you remove and add again no longer loses the logins you share. Devices reconnect sooner. The Inbox is at the top left of the locked home.`

**Privacy policy URL**: https://vulti.org/privacy.html (required even with no data collected).
**Contact email**: info@vultisig.com (Play shows it publicly). **Website**: https://vulti.org/.

**Permissions declarations**: none of the restricted ones are used
(no SMS, call log, all-files, accessibility, query-all-packages, exact
alarm). Autofill and Credential Manager providers need no declaration.

---

## Chrome Web Store (and Edge Add-ons)

**Name**: `Vulti`
**Summary** [132]: `Fill and save logins with the Vulti app on this computer. The extension uses local browser messaging.` (101)

**Description**:

```
Use the Vulti extension with the Vulti app on this computer (Mac, Windows or Linux).

• Click the Vulti button or press Ctrl+Shift+L (Cmd+Shift+L on Mac) and approve to fill a matching login. Multiple accounts can match.
• Click Save after signing in to send the login to the local app.
• Choose Save 2FA code to scan the visible tab locally for a QR code. The app may receive the whole visible area.
• Allow a local agent to change selected passwords. An agent that can read the page can see filled values.
• Fill a card while your vault is unlocked.
• Works on HTTPS pages and localhost.

The extension communicates with the local app through native messaging. It makes no network requests of its own. The app can sync saved logins to your other devices.

Vulti is open source (Apache 2.0). Its cryptography has not been independently audited.
```

**Category**: Tools (Chrome) / Productivity.

**Single purpose**. Fill and save website credentials with the Vulti app on this computer.

**Permission justifications**
- `nativeMessaging` connects the extension to the local Vulti app for lookups, saves, approved agent fills and QR images.
- `activeTab` lets the extension read the active address and capture the visible tab on a user-requested 2FA scan. It can send QR crops or a scaled image of the full visible area to the local app.
- `scripting` locates possible QR images and fills logins, codes or cards, including previously approved agent changes.
- `storage` holds pending saves, login choices and fill state in `storage.session`. Pending saves expire after five minutes and are cleared on an expiry check, save, dismissal or tab close.
- The content script runs in every frame on `https://*/*`, `http://localhost/*` and `http://127.0.0.1/*`. It detects password fields to ask the app about pending agent fills and reads submitted usernames and passwords for save offers.
- All code is in the package.

**Data usage** (draft). The extension handles authentication information,
site addresses and, on request, images of visible page content. The
extension sends this data to the app locally. Filled values are visible
to the website. [OWNER: confirm the form answers for this behavior.]

**Privacy policy URL**: https://vulti.org/privacy.html (required because of authentication data).

**Extension ID**: `lpoabbcehnneneflmhfkmfahdhieedgm` (the store item's; the apps
allow it from the first release after 2026-12-22, so publish after that).
The upload zip has no manifest `key`. Edge Add-ons assigns its own ID,
which the apps do not allow yet.

**Screenshots**: assets/chrome-web-store (four 1280 x 800, promo tile
440 x 280, icon 128).

---

## Firefox Add-ons (AMO)

**Name**: `Vulti`  **Add-on ID**: `vulti@vulti.app` [OWNER: confirm you
control vulti.app or choose an ID under a domain you control]
**Summary** [250]: same as Chrome's summary.
**Description**: same as Chrome's, with "Firefox 128 or later".
**Categories**: Privacy & Security.
**Data collection** (`data_collection_permissions`): `none`, as built.
Use the Chrome permission notes above to describe local native messaging,
including user-requested capture of visible page content.
**Source code**: none needed (no minification or build step; the package
is the source).
**Reviewer notes**: the extension needs the Vulti desktop app (download
URL). A single device can create a vault with two recovery keys. Include
the same video.
**Support email / site**: info@vultisig.com / https://vulti.org/.
