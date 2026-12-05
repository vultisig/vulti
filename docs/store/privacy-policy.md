# Vulti privacy policy

Effective: [DATE]. Applies to Vulti for Mac, iPhone, Android, Windows and
Linux, and the Vulti browser extension, version [VERSION] and later.

Vulti is made by [LEGAL ENTITY NAME], [POSTAL ADDRESS] ("we"). Contact:
[CONTACT EMAIL].

## The short version

- Vulti has no accounts. You never sign up or give us your name or email.
- We run no servers. Your vault is stored only on your own devices, and we
  never receive it, any copy of it, or any key to it.
- Vulti has no analytics, no advertising, no tracking and no crash
  reporting of its own.
- To reach each other when they are not on the same network, your devices
  use free public relays run by Tailscale Inc. Those relays see your
  devices' internet (IP) addresses and how much they send, never what they
  send. Details below.

## What stays on your devices

Everything you put in Vulti: logins, passwords, passkeys, one-time-code
secrets, files and photos, cards, IDs, Wi-Fi networks, notes, SSH keys,
your vault's name, its settings and its activity history. It is stored
encrypted on each of your devices. The keys that open it are split
between your devices (and your emergency key, if you made one); each
device keeps its part protected by the device's secure hardware where
the device has it (Secure Enclave, Android Keystore/StrongBox, TPM), or
by the system keychain or keyring where it does not.

- **Phone and computer backups.** On Android, Vulti opts out of cloud
  backup and device-to-device transfer. On iPhone and Mac, the encrypted
  vault files can be included in an iCloud or computer backup you make;
  they cannot be opened from that backup, because the keys stay in this
  device's secure hardware and are never backed up.
- **Exports you make.** An encrypted backup, a CSV export (which is plain
  text and which the app warns about), and your emergency key go wherever
  you save them. We never see them.

## What leaves your device, and who can see it

1. **Your own devices.** Your devices talk to each other directly, over
   your local network (they announce themselves on it under a random
   name, or under the device's name while it shows a code for another
   device to scan), over your own Tailscale network if you use Tailscale, or through
   tailcat (below). Everything they send each other is encrypted end to
   end between your devices.

2. **Relays run by Tailscale (tailcat).** So that your devices can find
   each other from different networks, Vulti includes tailcat, open-source
   software from Tailscale Inc. Whenever the app runs, it downloads the
   list of relays from `tailcat.dev` and times a request to each relay
   region to choose the nearest. While the app is running (Mac and iPhone)
   or connecting to another device (Android, Windows, Linux), it keeps a
   connection to one Tailscale-run relay, which passes traffic between
   your devices when they cannot connect directly.

   Tailscale can see your devices' IP addresses, a random key that
   identifies each device to the relay, when they connect, and how much
   they send. They cannot see the content, which is encrypted twice (by
   tailcat and by Vulti). Vulti sends no account, name, email or vault
   data to Tailscale. Tailscale's own privacy policy applies to its relays:
   https://tailscale.com/privacy-policy. [OWNER: confirm whether this can
   be switched off; today there is no setting.]

3. **Breach check (off by default).** If you turn on the breach check in
   Password health, Vulti asks Have I Been Pwned's "Pwned Passwords"
   service (`api.pwnedpasswords.com`) for the list of breached passwords
   that start the same way as yours. It sends only the first 5 characters
   of a one-way hash (SHA-1) of each password, never the password or its
   full hash, and asks for padded replies so the reply size gives nothing
   away. The service sees your IP address. Its privacy policy:
   https://haveibeenpwned.com/Privacy.

4. **People you share with.** If you share logins with someone, their
   device receives those logins, and later changes to them. They also
   learn an address that lets their device reach yours through tailcat.
   They keep what they received even if you stop sharing.

5. **Help pages.** Docs, Privacy and Terms in the app's Settings download
   those pages from vulti.org, the same as visiting the site. Nothing
   about you or your vault is sent with the request.

6. **Websites you open.** If you tap a site's address in Vulti, your
   browser opens it as usual.

We do not sell, rent or share any data, because we do not have any.

## Permissions the apps ask for

| Permission | Why |
|---|---|
| Camera | To scan the code shown by your other device, a site's one-time-code setup code, or an emergency key; on iPhone and Android also to take a photo you choose to add to the vault. Images are processed on the device. |
| Local network | To find and talk to your other devices on the same network. |
| Face ID / Touch ID / fingerprint / device PIN, Windows Hello, polkit | To check it is you before a login is shown or the vault is opened. The operating system does the check; Vulti never receives your biometric data. |
| Notifications | An optional daily reminder when logins saved while locked have not reached your vault. The reminder is made on the device. |
| Photos | The system photo picker gives Vulti only the photos you choose. A photo you take in Vulti or choose from Photos is stored without its location, time or camera details; a picture added as a file is stored as it is. On iPhone, Vulti asks to add to Photos when you save your emergency key picture there. |
| Location (Android) | Asked for only when you tap **Use current network** for a Wi-Fi entry, because Android gives the network's name only with location access. Vulti reads the name, not where you are. |
| Wi-Fi (iPhone) | To join a saved network when you tap **Join**. The system asks you first. |
| Start at boot (Android) | To set the daily reminder again after the phone restarts. |
| Internet | tailcat (above), the optional breach check and the help pages. |
| AutoFill / autofill service / passkey provider | To fill and save logins and passkeys in browsers and apps when you choose Vulti. |

## The browser extension

The extension works only together with the Vulti app on the same
computer, through the browser's "native messaging", which never leaves
your computer. It has no network access of its own and sends nothing to
us or to anyone else.

- **Filling.** When you click its button or press its shortcut, it sends
  the current tab's site name (taken from the browser, not from the page)
  to the Vulti app, which asks you to approve. If several logins match, it
  holds them in memory for up to 60 seconds while you pick one.
- **Saving.** On https pages (and on localhost), it notices when you
  submit a login form and reads the username and password you typed. It
  keeps them in the browser's session storage for up to 5 minutes, and
  passes them to the Vulti app only if you click Save.
- **Agent password changes.** When a page has a password field, the
  extension asks the Vulti app whether an AI agent's password change is
  waiting for that site, so the app sees that site's address.
- It does not read, collect or send your browsing history or page content.

## Children

Vulti is a general-purpose tool and does not knowingly collect data from
anyone, including children.

## Your rights

Because we hold no personal data about you, there is nothing for us to
access, correct, export or delete on request. To delete everything Vulti
holds, delete the vault in the app on each device, or uninstall it, and
delete any backups or emergency keys you saved. For questions about the
relays or the breach check, contact Tailscale or Have I Been Pwned.

## Changes

If this policy changes, we will update it here and change the date at the
top. If a future version sends any new data off your devices, the policy
will say so before that version is released.

## Contact

[LEGAL ENTITY NAME], [POSTAL ADDRESS], [CONTACT EMAIL].
Security issues: see [SECURITY CONTACT URL OR EMAIL].
