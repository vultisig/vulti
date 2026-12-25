# Vulti privacy policy

Effective: 25 December 2026. Applies to Vulti for Mac, iPhone, Android, Windows and
Linux, and the Vulti browser extension.

Vulti is made by Vulti Holdings Limited, Intershore Chambers, Road Town, Tortola, British
Virgin Islands ("we"). Contact: info@vultisig.com.

## The short version

- You don't need a Vulti account. We host no copy of your vault and
  receive no vault key.
- We run no analytics, advertising, tracking or crash reporting in the
  apps or extension.
- Devices can contact third-party relays at startup, even when nearby.
  The relays can see connection details. Vault data stays encrypted
  between devices.

## What your devices store

Your devices store your encrypted vault, including logins, passkeys,
2FA secrets, files, photos, cards, IDs, Wi-Fi networks, notes and SSH
keys. You enter the vault name for normal unlock. We cannot recover it.

Use devices you trust. The creator generates the full vault secret.
Full unlock requires two matching key parts and the vault data.
During two-device setup the first device creates the emergency part and
sends it to the second over an encrypted connection. Both temporarily
hold two parts and save an encrypted copy for picture recovery. Keep your
emergency picture or QR code and its passphrase away from your devices.

- **Unlock and lookup.** A two-device unlock opens the vault on both
  devices. Each can read its copy independently until it locks.
  Once locked, a device with only its own part cannot open
  the full vault. It can still use a separate local store for approved
  lookups. One lookup can return several matches. The optional **Code
  on one device** setting allows both factors on one locked device.
  Device key storage depends on the platform and may use software.
- **Passkey suggestions.** Vulti lists the site, username, credential ID
  and user handle with the system on iPhone and Mac. Android keeps a
  separate local list. Neither list includes private keys.
- **System backups.** Vulti opts out of cloud backup and device transfer
  on Android. On iPhone and Mac, an iCloud or computer backup can include
  encrypted vault files.
- **Exports.** Encrypted vault backups, plain-text CSV exports and
  emergency keys go where you save them. If you lose the sole device
  of a one-device vault, restoring it requires an exported vault backup,
  the matching picture key and QR code, and the QR passphrase.

## What leaves your device, and who can see it

1. **Your devices.** Devices sync encrypted vault data with each other
   when reachable. Local discovery uses a random name. A device showing
   a code to scan can also announce its device name. Keep Vulti in the
   foreground on phones for automatic sync.

2. **Public relays.** Vulti can contact relays at startup, even before
   you have a vault or when your devices are on the same local network.
   It may test a saved relay or fetch the relay list from `tailcat.dev`
   and time requests to relay regions. Where included, the iroh trial
   runs alongside Tailscale's tailcat by default. Turning off iroh in
   Settings takes effect at the next launch and leaves tailcat enabled.

   Connections may be direct or pass through relays run by Tailscale (tailcat) or by n0 (iroh).
   Operators can see IP addresses, device connection identifiers, timing
   and traffic volume. Vault contents remain encrypted between devices.
   [Tailscale's privacy policy](https://tailscale.com/privacy-policy)
   applies to its relays.

3. **Breach check (off by default).** If you enable it, Vulti sends the
   first five characters of each password's SHA-1 hash to Have I Been
   Pwned, requests padded replies and compares matches locally. The
   service sees your IP address. Vulti sends neither the password nor
   its full hash. See [Have I Been Pwned's privacy policy](https://haveibeenpwned.com/Privacy).

4. **Sharing.** Recipients receive the items you select, updates and
   connection addresses. A shared login includes its password and notes.
   The 2FA secret stays with the owner. Approving a code request sends
   the current and next codes. Recipients can keep copies after you stop
   sharing.

5. **AI agents.** A local agent can read selected login notes and may
   see passwords filled into a page it can read. A bot on a server gets
   passwords and notes for the shared logins you allow it, for the time
   you pick or always. When you allow a login, it also gets that login's
   2FA codes for the next 5 minutes, or for 8 hours if you allow it to
   change the password. It keeps its keys and shared data on the server.

6. **Help pages.** Opening Docs, Privacy or Terms downloads help from
   vulti.org. The host can see your IP address and the files requested.
   Vulti sends no vault contents with the request.

7. **Filling in other apps (Android).** When you pick a login to fill in
   an app Vulti doesn't yet remember for that site, Vulti asks the
   login's own website for its public list of apps. The site can see your
   IP address and that the request came from Vulti. Vulti doesn't send the
   app's name, your username or your password with this request. The apps
   you approve are remembered, encrypted, on that phone only.

8. **Websites you open.** Tapping a site's address opens it in your
   browser.

We do not sell, rent or share your data.

## Permissions the apps ask for

| Permission | Why |
|---|---|
| Camera | To scan the code shown by your other device, a site's one-time-code setup code, or an emergency key; on iPhone and Android also to take a photo you choose to add to the vault. Images are processed on the device. |
| Local network | To find and talk to your other devices on the same network. |
| Face ID / Touch ID / fingerprint / device PIN, Windows Hello, polkit | To check it is you before a login is shown or the vault is opened. The operating system does the check; Vulti never receives your biometric data. |
| Notifications | An optional daily reminder when logins saved while locked have not reached your vault. The reminder is made on the device. |
| Photos | The system photo picker gives Vulti only the photos you choose. A photo you take in Vulti or choose from Photos is stored without its location, time or camera details; a picture added as a file is stored as it is. On iPhone, Vulti asks to add to Photos when you save your emergency key picture there. |
| Wi-Fi (iPhone) | To join a saved network when you tap **Join**. The system asks you first. |
| Bluetooth and nearby devices | Only if you add a watch. To connect your Android phone to it, and to check that the watch is close before it helps unlock or show a 2FA code. Vulti does not use them to find your location. |
| Start at boot (Android) | To set the daily reminder again after the phone restarts. |
| Internet | Encrypted device connections, relay discovery, tailcat and iroh, the optional breach check, checking an app with a login's site (Android) and help pages. |
| AutoFill / autofill service / passkey provider | To fill and save logins and passkeys in browsers and apps when you choose Vulti. |

## The browser extension

The extension uses browser native messaging to communicate with Vulti on
the same computer. It makes no network requests of its own.

- **Filling.** The extension gets the site name from the browser. It can
  keep multiple matching logins in session storage. It checks for
  expiry on access, with a 60-second limit from the last selection. A page can read the values filled
  into it. Card fill requires an unlocked vault.
- **Saving.** On HTTPS pages and local development pages on localhost or
  127.0.0.1, the extension can hold a submitted username, password and
  page address in session storage to offer a save. It ignores offers
  after five minutes and clears them on an expiry check, save, dismissal
  or tab close.
- **Save 2FA code.** If you choose this without typing a setup key, the
  extension captures the visible tab and sends likely QR images to the
  local app for scanning. Without a suitable crop, it may send a scaled
  image of the entire visible area, including unrelated content. The
  images stay on your computer.
- **Agent password changes.** When a password field appears, the
  extension sends the hostname to Vulti to check for an approved fill.

## Children

Vulti is a general-purpose tool and does not knowingly collect data from
anyone, including children.

## Your rights

Because we hold no personal data about you, there is nothing for us to
access, correct, export or delete on request. To delete everything Vulti
holds, delete the vault in the app on each device, or uninstall it, and
delete any backups or emergency keys you saved. For questions about the
relays or the breach check, contact the relay operator or Have I Been Pwned.

## Changes

If this policy changes, we will update it here and change the date at the
top. If a future version sends any new data off your devices, the policy
will say so before that version is released.

## Contact

Vulti Holdings Limited, Intershore Chambers, Road Town, Tortola, British
Virgin Islands, info@vultisig.com.
Security issues: see https://github.com/vultisig/vulti/security.
