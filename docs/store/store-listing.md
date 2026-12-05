# Vulti store listings (draft)

Character counts were checked with a script; the limits are in brackets.
Claims here are limited to what the code and docs/SPEC.md back. The
bracketed fields (URLs, legal entity, video) and the OWNER notes are
filled in before submitting.

---

## Apple App Store (iPhone)

Mac: the Mac app has no App Sandbox entitlement (it writes browser
native-messaging manifests and uses /Users/Shared/Vulti), so it cannot go on
the Mac App Store as built; it ships as a notarized Developer ID download.
The text below is for the iPhone app.

**Name** [30]: `Vulti Password Vault` (20)
Fallback if taken: `Vulti: Passwords & Passkeys` (27)

**Subtitle** [30]: `Passwords split across devices` (30)

**Promotional text** [170]:
`A password vault with no master password and no account. Any two of your devices open it, or one device and your emergency key. Your vault never goes to a cloud server.` (168)

**Description** [4000]:

```
Vulti is a password manager with no master password, no account and no cloud copy of your vault.

The key that opens your vault is split between your own devices: two devices and an emergency key, or three devices. Any two of them together open the vault. One device on its own can't. A vault can also live on one device, opened with that device and a QR code (with its passphrase) or a picture key.

HOW IT WORKS
• Create a vault on one device and scan its code with your other device. Each device makes its own part of the key.
• To open everything, scan a code shown by one of your devices with another.
• For everyday sign-ins, one device fills the login for one site after Face ID, Touch ID or your passcode.
• Your devices sync directly with each other: on the same Wi-Fi, over your own Tailscale network, or through encrypted public relays run by Tailscale when they are apart. The relays pass encrypted traffic; they never see your vault.

WHAT IT HOLDS
• Logins and passkeys, with AutoFill in Safari and apps
• One-time 2FA codes, set up by scanning a site's QR code
• Files and photos, payment cards, IDs, Wi-Fi networks, secure notes and SSH keys
• Password history for each login

ALSO
• Save new logins while locked; they join the vault at the next unlock.
• Decoy vault: any name other than your vault's opens a decoy that shows only the logins you chose for it.
• Share chosen logins with family members' phones. They can use and add to them, but can't see the rest of your vault.
• Password health: reused, weak and old passwords, and an optional breach check that never sends your passwords.
• Replace a lost device: two remaining parts (two devices, or one device and the emergency key) bring in a new one, and the lost device's part stops working.
• Import from Apple Passwords, Safari or Chrome. Encrypted backups that only your vault can open.
• Open source (Apache 2.0). The same Rust core runs on Mac, iPhone, Android, Windows and Linux.

GOOD TO KNOW
• Vulti runs on iPhone, Mac, Android, Windows and Linux. With two or three devices, no key is needed to open the vault.
• The vault name can't be recovered if you forget it. Losing two parts of the key (two devices, or a device and the emergency key) loses the vault and its backups.
• If a device is lost, someone who also knows its passcode could look up its saved logins one site at a time. Change those passwords after you replace it.
• Vulti's cryptography has not been independently audited.

No account. No analytics. No ads.
```

**Keywords** [100]:
`password manager,passkeys,2fa,authenticator,autofill,vault,no master password,local sync,decoy,totp` (99)

**Category**: Primary Utilities; secondary Productivity.

**Age rating** (questionnaire): every content question "None"/"No";
Unrestricted Web Access: No (the app opens sites in the user's browser, it
has no in-app browser); Gambling: No; Contests: No; user-generated content
/ messaging: No (sharing is to the user's chosen devices only, no public
content). Result: 4+.

**App Privacy**: "Data Not Collected".
Justification: the developer runs no server and receives nothing. Vault
data moves only between the user's own devices, end to end encrypted. No
third-party SDKs, analytics or crash reporting. The tailcat relays (Tailscale)
process IP addresses only to route encrypted traffic in real time, and
the optional breach check sends a 5-character SHA-1 prefix that does not
identify the user or the password; neither is linked to an identity or used
for tracking. [OWNER/LEGAL: confirm this reading of Apple's "collect"
definition for the Tailscale relays; if in doubt, declare nothing as
collected but describe the relays in the privacy policy, as drafted.]

**Export compliance**: uses standard encryption (P-256, P-384, ML-KEM-768,
ML-DSA-65, ChaCha20-Poly1305, SHA-256) for the user's own data protection
and authentication. `ITSAppUsesNonExemptEncryption` is in the iPhone app's
Info.plist (`true`); confirm the answer with counsel (most password
managers qualify for the exemption).

**Privacy policy URL**: [URL]  **Support URL**: [URL]  **Marketing URL**: [URL]

**Copyright**: `2026 [LEGAL ENTITY NAME]`

**App Review notes**:

```
Vulti has no account and no server, so there is no login to give you. A vault is created on the user's own devices, which each hold part of its key.

To test with one device: Add vault > type a name twice > 1 device > Create vault, then make the QR code (choose a passphrase) and the picture key, save both off the device (Save image), and check them. Unlock then takes the device and one of the two keys.

To test with two devices (two iPhones, or an iPhone and a Mac running Vulti from [DOWNLOAD URL]):
1. On device A: Add vault > type a name twice (e.g. "review") > 2 devices > Create vault. A QR code appears.
2. On device B: Scan > scan the code > approve with Face ID/passcode. Both devices now show the empty, unlocked vault.
3. Make the emergency key that setup asks for (choose Picture, Save image, then Check key, Choose image).
4. Add a login (+). Lock. On the locked home, type the site and tap Get: Face ID, then that one login.
5. Settings > General > AutoFill & Passwords > turn on Vulti, then sign in to a site in Safari to see AutoFill.
6. To unlock again: on one device tap Unlock, type "review", and scan the code with the other device.
Both devices must be on the same Wi-Fi network or have internet access.

A video of the full two-device flow is here: [VIDEO URL].

Network use: devices talk over the local network (Bonjour _vulti._tcp) and, when apart, through tailcat (open-source, by Tailscale) relays. No data is sent to us.
```

---

## Google Play (Android)

**Title** [30]: `Vulti Password Vault` (20)

**Short description** [80]:
`Password manager with no master password. Two of your devices open the vault.` (77)

**Full description** [4000]: use the App Store description above with
these changes: "Face ID, Touch ID or your passcode" becomes "your
fingerprint, face or device PIN"; "AutoFill in Safari and apps" becomes
"autofill in Chrome, Chrome Beta, Firefox, Brave and Vanadium (not in
other browsers or apps) and passkeys on Android 14 or later"; "Import from
Apple Passwords, Safari or Chrome" stays (Android imports their CSV
exports); "iPhone, Mac, Android, Windows and Linux" stays. (Browser list
from `AutofillPolicy.browsers`.)

**Category**: Tools (alternative: Productivity). Tags: Password manager,
Security.

**Content rating (IARC)**: category "Utility, Productivity, Communication
or Other"; violence, sexuality, language, controlled substances, gambling:
No; user interaction / shares user location / digital purchases: No (the
sharing feature is between devices the user chooses, no public content).
Expected: Everyone / PEGI 3.

**Data safety**:
- Does your app collect or share any of the required user data types? **No.**
- Is all user data encrypted in transit? **Yes.**
- Do you provide a way for users to request that their data be deleted?
  Answer per the form: no data is collected; users delete everything by
  deleting the vault or uninstalling.
- Justification notes (for your records): no developer server; vault data
  only moves between the user's own devices, end to end encrypted; network
  traffic through Tailscale's relays is routing only (IP addresses,
  encrypted payload); the opt-in breach check sends a 5-character hash
  prefix. Cloud backup and device transfer are disabled
  (`data_extraction_rules.xml`). [OWNER/LEGAL: confirm.]

**App access**: "All or some functionality is restricted". Instructions:
same as the App Review notes (two Android phones, or a phone and a
computer), plus the video URL.

**Privacy policy URL**: [URL] (required even with no data collected).
**Contact email**: [EMAIL] (Play shows it publicly). **Website**: [URL].

**Permissions declarations**: none of the restricted ones are used
(no SMS, call log, all-files, accessibility, query-all-packages, exact
alarm). Autofill and Credential Manager providers need no declaration.

---

## Chrome Web Store (and Edge Add-ons)

**Name**: `Vulti`
**Summary** [132]: `Fill and save logins with the Vulti app on this computer. One site per approval, nothing sent to the internet.` (110)

**Description**:

```
The Vulti extension fills and saves website logins using the Vulti password manager installed on this computer (Mac, Windows or Linux). It does nothing on its own: you need the Vulti app.

• Fill: click the Vulti button or press Ctrl+Shift+L (Cmd+Shift+L on Mac), approve in the Vulti app with your fingerprint, face, PIN or system password, and the login for that one site is filled.
• Save: after you sign in, the button shows "+"; click Save to send the login to Vulti.
• One site per approval. The site name comes from the browser's address, never from the page.
• Works on https pages (and localhost).

The extension has no network access of its own. It talks only to the Vulti app on the same computer, through the browser's native messaging. It collects nothing and sends nothing to the developer or anyone else.

Vulti is open source (Apache 2.0). Its cryptography has not been independently audited.
```

**Category**: Tools (Chrome) / Productivity.

**Single purpose**: `Fill and save website logins from the Vulti password manager app installed on the same computer.`

**Permission justifications**:
- `nativeMessaging`: the only channel to the Vulti app on this computer, which holds the logins and asks the user to approve each fill or save.
- `activeTab`: to read the active tab's address when the user clicks the button or presses the shortcut, so the app is asked for that site only.
- `scripting`: to insert the chosen username and password into the active tab's login form, only after the user's action and approval.
- `storage`: `storage.session` only, to hold a login the user just submitted for up to 5 minutes until they choose Save or ignore it. Nothing is stored on disk.
- Host access (content script on `https://*/*`, `http://localhost/*`, `http://127.0.0.1/*`): to notice when the user submits a login form on any site, so it can offer to save it. It reads only password fields and the matching username field at submit, and only in the top frame.
- Remote code: **No**. All code is in the package.

**Data usage** (form): conservatively tick **Authentication information**
(usernames and passwords typed into login forms are read and passed to the
local Vulti app) and certify: not sold, not used or transferred for
purposes unrelated to the single purpose, not used for credit decisions.
In the explanation say the data never leaves the computer. [OWNER: some
reviewers accept "none" for data that only reaches a local native app;
ticking it is the safer reading.]

**Privacy policy URL**: [URL] (required because of authentication data).

**Extension ID**: the Mac and desktop apps allow only
`cdjidhmjomifpbpcpkfaafcplpjeffge`. The store must publish under that ID
(keep the `key`, or upload the matching private key with the first
submission per Chrome's docs). Edge Add-ons assigns its own ID, which the
apps do not allow. [OWNER: resolve before submission.]

---

## Firefox Add-ons (AMO)

**Name**: `Vulti`  **Add-on ID**: `vulti@vulti.app` [OWNER: confirm you
control vulti.app or choose an ID under a domain you control]
**Summary** [250]: same as Chrome's summary.
**Description**: same as Chrome's, with "Firefox 128 or later".
**Categories**: Privacy & Security.
**Data collection** (`data_collection_permissions`): `none`, as built.
Explain in the reviewer notes: authentication data read from forms goes
only to the local Vulti app through native messaging, never off the
computer.
**Source code**: none needed (no minification or build step; the package
is the source).
**Reviewer notes**: the extension needs the Vulti desktop app (download
URL) and at least two devices to create a vault; include the same video.
**Support email / site**: [EMAIL] / [URL].
