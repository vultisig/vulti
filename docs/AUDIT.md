# Vulti claims audit

After setup, a full unlock requires two matching shares and a copy of the vault. During two-device setup, each device temporarily holds enough shares to open it.

## Unlock review · 19 December 2026

**Trust every device you use for setup or full unlock.** A single locked device with only its own share cannot open the full vault. A successful paired unlock opens it on both devices, including the one that scanned the code. Either device can then read its local vault independently until it locks.

This AI-assisted review traced setup, unlock and recovery in the source at revision 45b6b2a9, which predates this repository's public history. It covers the version 3 vault and 41 targeted functional tests. The broader December 4–5 review appears below as a historical record. Neither review constitutes an independent security audit.

### Who holds the shares at setup?

Every new vault starts with three shares. A matching pair means two distinct shares of the same vault from the same generation, called an epoch. The devices run distributed key generation (DKG) for a P-384 private key called `x`. Each participant contributes randomness, distributes shares and checks what it receives against public commitments. The resulting shares follow Shamir’s scheme. The participants can run on one, two or three physical devices.

| Setup | Where the three participants run | What each device can do during setup |
|---|---|---|
| Three devices | Each device runs one participant. | In the normal setup flow each device holds one share of `x`. The creator sends an unlock contribution to each joining device so it can open the vault too. |
| Two devices | The creator runs two participants, one for itself (1) and one for the emergency key (4). The other device runs participant 2. | The creator sends the emergency share to the second device over the encrypted setup connection. **Both** temporarily have their own share and the emergency share. Each has enough material to reconstruct `x`, though the app does not need to do so. |
| One device | The device runs all three participants locally. | It handles all three shares while preparing the QR code and picture key. |

In the two-device flow, both apps also store an encrypted copy of the emergency share in case you choose a picture key. The picture contains the secret that opens that copy. The alternative, a passphrase-protected QR code, carries the same share. Keep the key away from both devices. Saving it on a device can put two shares in one place.

See the setup participants, the Apple setup messages and how the Apple app and Kotlin engine open the guest’s vault.

### Which secrets does an unlocked device hold?

In every setup, the creator also generates a separate random key `k` and a 32-byte vault secret `m`. The creator splits `k` using Shamir secret sharing. Each participant now has a share of `x` and a share of `k`. The creator encrypts the full vault secret using the public key for `x` together with `k`, then saves the encrypted result. The saved device share omits the creator’s full `k`.

When you use an emergency key, one device computes both unlock contributions locally. On a paired unlock, the two devices exchange contributions over their encrypted connection. Each message carries two different kinds of information.

1. **Threshold ECDH.** Each device uses its own share of `x` to compute a partial result and a proof. The receiver checks and combines the partials to get the shared point `x·R`, where `R` comes from the encrypted vault secret. The underlying shares of `x` stay local. This step does not assemble `x`. The challenge belongs to the encrypted vault secret and stays the same across sessions. The proof checks the contribution. The app must obtain fresh user approval separately.
2. **Shamir reconstruction.** The message includes the sender’s actual share of `k`. Each device combines that share with its own to recover the full `k`.

Each device uses both results to decrypt `m`. Its unlocked session holds `k`, `m` and the keys derived from `m` in memory. The design relies on the app releasing those secrets when the session ends. Compromised software could keep a copy.

### What do you need to recover?

Keep a copy of your vault as well as the means to open it. An emergency key contains no vault records. Remember the vault name for ordinary unlock.

- **Three devices.** Any two can unlock. Exporting an emergency key while all three are available adds a fourth share. One surviving device and that key can then recover the vault even if two devices are lost.
- **Two devices.** Both devices together, or either device with the emergency key, can unlock. If both devices are lost, the emergency key alone cannot open a backup. After using it to replace a lost device, export a fresh key.
- **One device.** The picture key and the passphrase-protected QR code represent distinct shares in this setup. Either works with the device. If you lose the device, restoring onto a replacement requires an exported encrypted backup, the matching picture key, the QR code and its passphrase. Only changes captured in that backup can be restored. File contents must have been available and included.

Replacing a device changes the shares while preserving the underlying vault secret. A previous share does not pair with a newly issued share. A device may temporarily keep its previous share to finish a change interrupted on another device. Replacement cannot erase old copies or revoke data already read. An older matching pair of one-device recovery keys can still open a backup of that vault.

### What can happen without a full unlock?

- **Quick access.** After approval, Get can return logins on several matching domains or multiple items of a kind from a separate local store. The app enforces one query per Get approval. A locked device can also submit new entries and proposed changes. A new login or a label change can apply without further review. A password change to an existing login awaits review.
- **One-time codes.** By default, displaying a code while locked needs another device. The per-login option **Code on one device** permits the same device to show the password and code after approval. A fully unlocked vault can show the code locally.
- **SSH signing.** The Mac agent can sign while locked. Its local key uses the Secure Enclave when available and falls back to software if creation fails. Two-device signing uses a separate signing share and currently requires a second Apple device. The same setup participants also generate the signing shares, so the same setup trust assumptions apply.

### What does the decoy protect?

An unrecognized valid vault name selects the decoy after the usual unlock steps. Capitalization and repeated whitespace do not make a new name. The decoy has a different vault secret and challenge under the same threshold keys. The real vault can manage its decoy. In the test, the contributions used for the decoy could not open the real vault, and the decoy session could not read a real vault record.

Check the list before relying on it. The decoy includes selected entries and, by default, retired logins. Holding Get also searches incoming shared logins. An observer may be able to distinguish the decoy.

### What was tested

All 41 selected Rust tests passed locally at `45b6b2a9` with Cargo’s locked, offline settings. The core tests comprised `flow` (9), `vault_v3` (8), `emergency` (12), `backup` (5) and one decoy test in `sync`. The bindings tests added six. The tests covered opening with each pair, rejecting a single contribution or the same contribution twice, replacing devices and restoring a one-device backup.

The app behavior above also draws on source inspection. These runs did not test production hardware, installed apps, hostile devices or resistance to coercion. They do not establish the mathematical strength of the cryptography.

## Archive · 4–5 December 2026

**The verdicts, counts, severity ratings and fixes below belong to the earlier review.** Its present-tense statements refer to that period. The 19 December review above supersedes the earlier account of setup, unlock, recovery and locked access, particularly A1–A9, B1, B6–B8, C1–C2, E7 and V-18. The remaining findings have not all been rechecked.

D6 and V-23 refer to older handshakes removed since that review. V-04 predates a change to the rules for incoming items and files; since 26 December 2026, in 26.9, a passkey from a member or bot is refused too. A new login and a label still apply without review. V-24 is fixed in that release as well. The network review predates the iroh trial. The historical agent verdict H2 concerns the local browser helper, which since 24 December 2026 answers only a browser on Windows too (V-01). On any platform, an agent that can read the filled page can see passwords. A remote bot receives the passwords and notes of the shared logins the owner allows it: under Ask first (built after this review) only for the time the owner picks, or always for logins set to Always available.

The original report and follow-ups predate this repository's public history.

- **Date:** 4 December 2026
- **Commit:** first review at `848b35b`, followed by two updates after release 0.1.10 through `5fa3a455` and a gallery count update at `5ba1de4a`.
- **Reviewer:** Claude (Anthropic's AI model), asked to do this by the project's owner.
- **Result:** 74 claims checked. 43 hold, 30 hold with limits, 1 is not met. Of 30 findings, 7 were fixed; of the rest, 1 was high, 11 medium, 11 low. The high one, V-01, was fixed on 24 December 2026, for releases after 26.6.

## Archive · Changes to the earlier review

The first review was of commit `848b35b`. Since then:

- **V-01 is fixed on the Mac and open on Windows and Linux.** The Mac app now answers an agent's fill only when the helper that asks was started by a browser (Chrome, Brave or Firefox, checked by code signature). Release 0.1.10 added agent password changes to the Windows and Linux app, whose helper has no such check.
- **V-02 is fixed.** New two-device and one-device vaults are created on the hybrid format, like three-device vaults. A two-device or one-device vault made with 0.1.9 or earlier keeps its P-256 keys; nothing converts it.
- **V-03 is now stated on the site.** The code is unchanged: each device's hardware key rests on P-256. The landing page and docs page say so, so the claims in section D are judged against the new wording.
- **V-28, in part.** The one-device card and the advisory sentence are corrected.

A second round then took the claims still marked "not met":

- **Activity** now records a passkey sign-in, Show code and Show CVV on a locked device (V-07). The first review's note that Windows and Linux record nothing was wrong: that app keeps the same record.
- **V-01 on Linux.** The Linux app answers an agent's fill only when the helper was started by a browser installed by the system. Windows is still open: the app cannot tell there who is asking.
- **Wording.** The docs page, the landing page and the privacy policy now say what the code does about: who holds the key at setup (V-18), AutoFill's same-name list (V-05), skipping the emergency key check (V-27), old keys of a one-device vault (V-13), what the extension reads (V-08), photos added as files (V-09), and the permissions the apps ask for (V-10). Where only the words changed, the behaviour is the same and the finding says so.

A later change, on 24 December 2026:

- **V-01 on Windows.** The Windows app now accepts only its own helper, and answers an agent's fill only when a browser installed in Program Files started that helper. This closes the last open part of V-01. Windows releases up to 26.6 do not have it.

Four findings below also describe behaviour that has since changed:

- **B9.** An unlocked vault locks after 15 minutes idle, and there is no setting. The choice of 1, 5 or 15 minutes is gone.
- **F13 and V-10.** The Android app no longer asks for location.
- **H7.** From 26.8, allowing a bot a login also sends it that login's 2FA codes for the next five minutes. The prompt says so. An ask to change passwords covers codes for 8 hours, as before, and its prompt now says that too. From 26.9 a locked device can allow a login as well, and sends no codes with it. Later codes ask the owner, and the bot never gets the 2FA secret.
- **H1.** The owner picks 1 hour, 1 day or 1 week for a local agent, not 15 minutes to 2 hours.

Four more, found when the code was read again on 24 December 2026:

- **V-12, in part.** The test that hides a key, damages the picture and reads the key back now runs on every change. The damage is still simulated: no real printer or camera is in the tests.
- **V-16 is fixed.** Android no longer writes the emergency key's picture to its cache. It goes straight to the phone's pictures or to the file the person chose. A copy an older version left goes when a key screen next closes.
- **V-28 is fixed.** The spec and `docs/PQ-HYBRID.md` describe the hybrid format as it is used.
- **The extension** fills a 2FA code sent by the owner. The fault noted under the table below is gone.

The fixes were written by the same reviewer and have not been reviewed by anyone else. The rest of release 0.1.10 (one-device vaults, PDFs, the camera and Wi-Fi on Windows and Linux, 2FA codes filling while unlocked, `vulti-agent` for Mac and Windows) and the new Notes page were not reviewed; findings outside the list above stand as first written, and their file and line references are from `848b35b`.

## Archive · Original review scope

**This is not an independent security audit.** It is a review by an AI model, run from the project's own repository at the owner's request. It does not replace an audit by a security firm, and the site's line "Vulti has not had an independent security audit yet" stays true.

What was done:

- Every claim on the landing page, the docs page, the privacy policy, the terms and the README was written down in plain words (Part 1).
- Five reviewers, each a separate Claude instance, read the code for one area: the cryptographic core, what a locked device can do, privacy and network, sharing and agents, and recovery and features. Each was told to look for where the code does not do what is claimed.
- The main findings were then re-read in the source by the lead reviewer. Findings marked **confirmed** were checked that way. Findings marked **reported** come from one reviewer's reading and were not re-checked.
- `cargo test --workspace` was run once: 271 tests passed, 0 failed, 3 ignored.
- For the refreshes, the fixes were tested: the Activity lines in the core and the Android engine, the Linux browser check in the desktop app's tests with a made-up process table (not on a Linux machine), and the first two fixes in the Rust core and bindings, in the Apple test harness on a Mac, and in the Android engine on a desktop JVM. The Mac fix was tried with the real helper started by a program that is not a browser, which was refused. It was not tried through a real browser and extension.

What was not done:

- Apart from the tests of the two fixes, nothing was run on a phone, a Mac, a Windows or Linux machine, or in a browser. No attack was tried. Every finding is from reading code.
- How the Secure Enclave, the Android keystore and a TPM behave is taken from the code, not observed.
- The Tailscale code that tailcat links, the prebuilt libraries and third-party packages were not read.
- Not every file was read. Each reviewer listed what it skipped; the largest gaps are the Android engine, the desktop app's platform code, and the picture key's reader.
- The advisory databases were not queried, so "no known advisory applies" was checked only against the versions in `Cargo.lock`.

A claim marked "holds" means no contradiction was found in the code that was read. It is not a proof.

## Archive · Original summary

Vulti's central promise holds in the code: the vault opens only with two parts of its key, one locked device cannot read, change or delete what is in it, and nothing is sent to a server of Vulti's. The project's own design document (`docs/SPEC.md`) is unusually frank about its limits, and most of what this review found on the cryptographic side is already written there.

The problems are mostly where the public pages say more than the code does:

1. **"The agent never sees a password" was not enforced on Windows.** While a password change was armed, any program running as the user, the agent included, could ask Vulti's browser helper for the old password, the new one and the 2FA code, with no approval. The Mac and Linux apps refused this first; the Windows app does since 24 December 2026 (V-01).
2. **Each device's hardware key is P-256 only.** The store that a locked device reads, the slot that holds its part of the vault key, and shared logins in transit to a member have no post-quantum protection. The site now says so (V-03).
3. A few smaller statements are still wider than the code: what one approval can return, and how well the picture key survives a print.

None of these lets someone who holds one locked device open the vault today. The first is a real gap in the agent feature. The second matters only if P-256 is broken, which is the case the post-quantum design exists for.

Fixed since the first review: two-device and one-device vaults were not post-quantum (V-02), locked uses missing from Activity (V-07), and five statements on the site and in the privacy policy that said more than the code does.

## Archive · Part 1. Claims and verdicts

Verdicts: **Holds**, **Holds, with limits** (true, with a condition the public pages leave out or state elsewhere), **Not met**. "V-07" refers to a finding in Part 2.

### A. The key and who can open the vault

| # | Original claim | December 4–5 verdict | Original notes |
|---|---|---|---|
| A1 | The vault opens with any two of three key parts. One part cannot open it. | Holds | The core refuses fewer than two partials from different parts, each with a valid proof (`crates/vulti-core/src/unlock.rs:93-125`). No copy of the vault's key is kept on disk. |
| A2 | Someone with one locked device, or a copy of its storage, can't open the vault. | Holds, with limits | They cannot open the vault. With the device's passcode they can look things up one approval at a time, which the site says. See B1 to B4. |
| A3 | With three devices, setup makes a secret that no device ever holds. With two or one, the first device makes enough of it to work it out during setup. | Holds | The docs page now says this (`crates/vulti-ffi/src/lib.rs:1650-1664`). |
| A4 | In a two-device vault the emergency part is made in memory and neither device stores it, unless the key is a picture. | Holds | With a picture key, each device keeps that part sealed under the secret hidden in the picture, by design; the docs page now says so. |
| A5 | After a lost device is replaced, its part of the key no longer works. | Holds, with limits | The old part fails against the new parts. The vault's key itself is never changed, so anything already copied from an unlocked device still opens it, and two old parts still work together. The spec says this (issue 7). V-23. |
| A6 | Cheating during setup or unlock is caught (Feldman checks, Schnorr and DLEQ proofs). | Holds | Checked on every dealing and every partial (`sharing.rs:229-274`, `unlock.rs`). |
| A7 | A locked device can add to the vault but can't read, change or delete anything. | Holds, with limits | Changes and deletes need keys only an unlocked session has. Two exceptions: a label change from a locked device applies without review, and new entries are accepted as they come. V-04. |
| A8 | The vault name is never stored. | Holds | No name or hash of it is on disk; finding a vault takes the device's hardware key. |
| A9 | Losing two parts loses the vault and its backups. | Holds, with limits | For a one-device vault, the code and the key together open a backup with no device, which the spec states. |

### B. One locked device

| # | Original claim | December 4–5 verdict | Original notes |
|---|---|---|---|
| B1 | One device, after Face ID, a fingerprint or the passcode, gets one site's logins per approval. | Holds, with limits | Enforced by the app, not the hardware, as the site and spec say. But one approval for the word "card", "note", "wifi" or "id" returns every item of that kind. V-06. |
| B2 | The device's lookup table contains no host names. | Holds | Each slot is found and opened only by running the hardware key on the site name (`quick.rs:540-592`). Passkey sites and usernames are kept outside it in the clear, for the system's passkey list; the spec says so. |
| B3 | The device key is in the Secure Enclave, StrongBox or TPM and needs a user check. | Holds, with limits | iPhone and Mac: yes, with a fallback to a software key if the Secure Enclave refuses, shown in Settings. Android: the key for lookups is in the TEE, not StrongBox. Windows and Linux: the TPM key has no check of its own; the app does the asking. V-15, V-30. |
| B4 | A rate limit slows guessing. | Holds, with limits | Kept across restarts on phones and Macs. On Windows and Linux it is a file the user can delete. V-15. |
| B5 | The extension fills only on the saved domain; a look-alike gets nothing. AutoFill on iPhone and Mac lists same-name logins for you to pick when nothing matches. | Holds, with limits | The pages now describe the list. On a look-alike domain (`paypal.co`) it offers the `paypal.com` login, labelled with its site; nothing is filled unless the person picks it. V-05. |
| B6 | A 2FA code shows only with two devices together. | Holds | The secret is split; a locked device holds one piece. An unlocked device holds whole codes, as any unlocked device holds the vault. |
| B7 | A card's CVV shows only on your other device. A card's PIN and an SSH private key never go in the lookup table. | Holds | `quick.rs:377-426`. |
| B8 | Add a login or file without unlocking; it joins at the next unlock. | Holds | Sealed to the vault's public key; the device cannot read it back. |
| B9 | Lock and auto-lock (1, 5 or 15 minutes; phones on leaving; a Mac with its screen, on sleep, on switching users). | Holds | The key is wiped when the session is dropped. Decrypted file previews sit in a temp folder until close, lock or next start. V-26. |
| B10 | Copied passwords are cleared from the clipboard after 60 seconds where the system allows. | Holds, with limits | A timer in the app. Since 26.9 a Mac copy stays on that Mac, is marked as a password and also goes when the app quits. V-26. |

### C. The decoy vault

| # | Original claim | December 4–5 verdict | Original notes |
|---|---|---|---|
| C1 | Any name other than the vault's opens the decoy. Vulti never reports a wrong name. | Holds | Both slots are always derived; timings are levelled. |
| C2 | The decoy looks the same. | Holds, with limits | The spec lists what still differs (issues 31, 32). This review found three more tells: a "key not saved" banner that shows only in the real vault, a file written only after a real unlock, and automatic sync that runs only for the real vault. V-19. |

### D. Post-quantum

| # | Original claim | December 4–5 verdict | Original notes |
|---|---|---|---|
| D1 | Every new vault is hybrid from the start, with one, two or three devices. | Holds, with limits | True of vaults made with 0.1.10 or later. A two-device or one-device vault made with 0.1.9 or earlier stays on P-256, and nothing converts it; the landing page says so under Limits. V-02. |
| D2 | The vault and its records, pairing and sync, and device identity are hybrid; an attacker has to break both halves. | Holds | For the keys named. |
| D3 | P-256 stays in each device's hardware key, whose post-quantum half is not built, and in passkeys. | Holds | The site now states the gap. What it costs is in V-03. |
| D4 | Sync and every record use both locks. | Holds, with limits | The handshake is hybrid for all vaults. Records are hybrid in every new vault; see D1 for older ones. |
| D5 | The combination is sound: both secrets go into the key. | Holds | `seal3.rs:125-149`, `pairing.rs:383-405`. Both signatures are checked. |
| D6 | The hybrid handshake adds no round trip. | Holds | Three messages. Older, non-hybrid handshakes are still accepted from a device that was pinned before the change. V-23. |
| D7 | ML-KEM comes from libcrux and is cross-checked against RustCrypto. | Holds, with limits | The cross-check is in the tests, not at run time. The formal verification of libcrux was not assessed. |

### E. The emergency key and one-device vaults

| # | Original claim | December 4–5 verdict | Original notes |
|---|---|---|---|
| E1 | The QR code is protected by a passphrase. | Holds, with limits | PBKDF2-SHA256, about a million rounds, 8 characters minimum, no strength check. Someone with the code can guess passphrases offline; success gives one part of the key, not the vault. |
| E2 | The picture key on its own opens nothing. | Holds | It hides a random secret; the key part it unlocks stays on the devices. Picture plus one device opens the vault, as stated. |
| E3 | Nothing in the picture says Vulti. | Holds, with limits | No text or metadata. But the reader needs no secret, so anyone with Vulti's open-source reader can tell a picture is a key, and the gallery's 48 pictures are the same for everyone. The docs page says the first; the landing page does not. V-29. |
| E4 | The picture key still works after a screenshot, a crop, JPEG, or a photo of a print. | Holds, with limits | Tested against simulations of these, not a real printer or camera, and the one end-to-end test does not run in CI. V-12. |
| E5 | A two-device vault says its key is not saved until Vulti has checked it, or you say it is saved on your other device. | Holds | The check can be skipped, and the docs page now says so. |
| E6 | A one-device vault is saved only once both the code and the key are checked. | Holds | On iPhone and Mac. Android was not read. |
| E7 | A one-device vault opens with the picture key each time; the QR code is the backup. | Holds | |
| E8 | After making a new code and key, the old ones no longer work with a device, but together still open a backup. | Holds, with limits | The docs page now says to destroy the old ones. The weakness itself is unchanged. V-13. |
| E9 | With one device the emergency key opens the vault and adds new devices. | Holds | Covered by tests. |

### F. Privacy and network

| # | Original claim | December 4–5 verdict | Original notes |
|---|---|---|---|
| F1 | No servers, no accounts. | Holds | No Vulti server exists in the code. tailcat makes its own identity with no Tailscale account. |
| F2 | No analytics, advertising, tracking or crash reporting. | Holds | None in any app or the extension. tailcat is built with Tailscale's log upload and metrics left out. |
| F3 | The app uses the network only for: sync, Tailscale relays when devices are apart, the breach check, sharing, help pages, opening a site. | Holds, with limits | The apps also download the relay list from `tailcat.dev` and time a connection to each relay region whenever they run, not only when devices are apart. The privacy policy says so since that review. V-20. |
| F4 | Relays and network observers see only encrypted traffic. | Holds, with limits | Contents are encrypted. Each device's identity key is sent in the clear at the start of a session, so an observer can recognise a device. |
| F5 | Devices announce themselves locally under a random name; the device name is included only while showing a code. | Holds | A new random name per start. |
| F6 | The breach check is off by default and sends only the first 5 characters of each password's SHA-1 hash. | Holds | Padding is requested; no username or site is sent. |
| F7 | The extension runs on every https page, notes a login you submit so it can offer to save it, and tells the app which sites have a password field. | Holds | The privacy policy now says this. All of it stays on the computer. V-08. |
| F8 | The extension makes no network requests and passes data only to the Vulti app. | Holds | No requests in the code. It keeps data in the browser's session storage only. |
| F9 | The extension fills a login into that site only. | Holds, with limits | "Site" means the registrable domain, so any subdomain of it. Top frame, https. The spec says so (issue 15). |
| F10 | Photos you take or choose from Photos are stored without their location, time or camera details. | Holds, with limits | A picture added as a file, by drag and drop or import, is stored as it is; the policy now says so. V-09. |
| F11 | Help pages come from vulti.org and nothing about you is sent. | Holds | Plain request, drawn with the app's own views. Two small hardening gaps. V-25. |
| F12 | The website sets no cookies, runs no analytics and loads nothing from other companies. | Holds | |
| F13 | The apps ask for: camera, biometrics, local network, notifications, photos; location and start at boot on Android; Wi-Fi and adding to Photos on iPhone. | Holds | The policy now lists them all. |
| F14 | Secrets are not logged. | Holds | None seen in the log calls that were read. |

### G. Sharing

| # | Original claim | December 4–5 verdict | Original notes |
|---|---|---|---|
| G1 | People you share with see those logins and their notes, and can't see the rest of the vault. | Holds | A member gets a sealed package of the shared logins and no key to anything else. The package also carries a count that grows with the whole vault's activity. |
| G2 | You confirm each share. | Holds | Enforced on the owner's device. The name shown is whatever the other device calls itself (spec issue 30). On a shared computer an account is shown by its system name, for the release after 26.9. V-21. |
| G3 | Members can update and add logins; a change to an existing login waits for you. | Holds, with limits | A member can also add passkeys, cards, notes and files, which appear without review, and labels apply at once. V-04. |
| G4 | Members ask for a 2FA code; your devices show Send code and Decline. | Holds | The member gets digits, never the secret. Ten asks an hour per device. Read on iPhone and Mac only. |
| G5 | Remove stops sharing, but they keep what they have. | Holds, with limits | A removed member's saves can still arrive through a locked device that has not heard of the removal. V-24. |

### H. AI agents

| # | Original claim | December 4–5 verdict | Original notes |
|---|---|---|---|
| H1 | You choose which logins an agent may change and for how long (15 minutes to 2 hours), and can end it. | Holds, with limits | Checked in the app on every call. The grant is not tied to one agent: any program that starts `vulti-mcp` can use it. V-17. Read on the Mac; the Windows and Linux version was not. |
| H2 | The agent never sees a password. | Not met on Windows; fixed 24 December 2026 | No MCP tool returns one. The browser helper answers only a browser. On Windows it gave both passwords and the 2FA code to any local program that asked while a change was armed. V-01. Separately, an agent that reads the page can read what was filled, which the site says. |
| H3 | The extension fills the old and new passwords into that site only. | Holds, with limits | Checked in the app and again in the extension. Any subdomain counts. |
| H4 | Each new password is saved before the site gets it. | Holds | The save is sealed before the change exists (`AgentRotation.swift:386-397`). |
| H5 | A bot on a server sees only what you share. | Holds | It is a member. Its keys and logins sit in files on the server, unencrypted, which the docs say. |
| H6 | The bot's edits wait for your OK. | Holds, with limits | Edits, notes and retiring wait. New logins and labels do not, and see G3. V-04. |
| H7 | For a 2FA code the bot asks your devices. | Holds | As G4. |
| H8 | Install: download the release and unpack it. | Holds, with limits | Releases carry checksums and build attestations. The installers are not signed. V-11. |

### I. Features and status

| # | Original claim | December 4–5 verdict | Original notes |
|---|---|---|---|
| I1 | Encrypted backups that only your vault opens. | Holds, with limits | Sealed to the vault's key and authenticated; restore merges and cannot roll back. Exception: E8. |
| I2 | CSV export for leaving; it is plain text. | Holds | Warned in the app and in the terms. |
| I3 | Passkeys on iPhone, Mac and Android 14+; not on Windows or Linux. | Holds | ES256. The site and origin are checked on Android. A locked device can sign in with one approval. |
| I4 | The generator makes passwords of two to five random words and shows how long each would take to guess. | Holds, with limits | 2048-word list, unbiased, system randomness. The time shown assumes the site stores passwords well; against a carelessly stored list the default takes about 34 seconds, by the code's own figures. V-14. |
| I5 | Password health shows reused, weak and old passwords. | Holds | Worked out when shown; nothing kept on disk. |
| I6 | Files and photos are encrypted and synced like logins. | Holds | A random key per file, XChaCha20-Poly1305, 16 MiB limit. Sizes are visible, as the spec says. |
| I7 | Activity shows the last 100 unlocks, lookups and changes. | Holds | A locked passkey sign-in, Show code and Show CVV are now recorded. |
| I8 | Open source under Apache 2.0; every platform uses the same Rust core. | Holds | |
| I9 | No known advisory applies to the libraries used. | Holds, with limits | `Cargo.lock` has the fixed versions (p256 and p384 0.14.0). The databases were not queried. |
| I10 | Windows and Linux apps are untested on real machines; no independent audit. | Holds | Stated plainly on the site. |

## Archive · Part 2. Findings

Severity is the reviewer's judgement of the harm to a user if nothing changes: **High** breaks a headline promise; **Medium** is a real weakness or a public statement that is wrong in a way that matters; **Low** is hardening or wording.

### High in the original review

**V-01. A program on a Windows computer could read the passwords of an agent's password change.** Confirmed by reading. Fixed on the Mac, on Linux and, since 24 December 2026, on Windows.
The browser extension gets a change's passwords by sending `agent-fill` through Vulti's helper program. Any program can start that helper and speak through it. Unlike every other request that returns a password, `agent-fill` needs no approval. While a change was armed (up to two minutes), a program running as the user that sent `{"type":"agent-fill","host":"<site>"}` received the username, the current password, the new password and the 2FA code. The agents the site names have a shell, so the agent could do this itself.
On the Mac this is closed: the app answers only when the helper's parent process is signed by Google, Brave or Mozilla, and anything else gets "no fill" while the change stays armed. That check was tested with the real helper started by a non-browser, and against a running Brave; a full change through a real browser was not run. On Linux, from the next release, the app answers only when the helper's parent process is a browser's program owned by root; this was tested against a made-up process table, not on a Linux machine, and a browser installed in the home folder is refused. 
On Windows the app checked nothing about the caller. It now asks Windows which process connected. That process must run the bundled helper's file, or the connection is closed. For an agent's fill, the pipe the helper reads must also have been made by Chrome, Edge, Brave, Chromium or Firefox, running from Program Files, and that browser must still hold it: Windows names the maker by a process number, which a browser could have taken over from a program that ended. The parent process is not used, because a Windows program can choose the parent of what it starts. The tests on GitHub's Windows runner start the real helper from a program that is not a browser, which gets no fill while the change stays armed, and from Firefox and Edge with a test extension, which get it. Chrome and Brave, and a full change with Vulti's own extension, were not run. A browser installed for one user only, outside Program Files, gets no agent fills.
What remains, on every system: a program that tampers with the browser, the helper or the app while they run is not kept out, nor is one that starts a browser with an extension of its own that carries Vulti's extension id.
Where: `desktop/src/main/kotlin/com/vulti/desktop/core/BrowserBridge.kt` (`PeerCheck`, `BrowserParent`) and `WindowsCaller.kt` (`WindowsBrowser`); on the Mac, `apple/Shared/Core/BrowserBridge.swift` (`startedByBrowser`).
Disclosed: on the landing page's Limits, for Windows versions up to 26.6.

### Medium in the original review

**V-03. The device key is P-256 only.** Confirmed.
The key each device keeps in its hardware is P-256 with no post-quantum partner. It protects the table a locked device looks logins up in, the slot that holds the device's part of the vault key, and the packages that carry shared logins to a member.
Where: `crates/vulti-core/src/quick.rs:540-571`, `vaults.rs:89-99`, `share.rs:26-32`, `device.rs:25-31`.
Needs: a device's storage, or a recorded share package, and a break of P-256. Gains: that device's saved logins, shared logins, and one part of the vault key, with no biometric.
Disclosed: yes, since this refresh, on the landing page and the docs page. It was High while the site said P-256 was "never on its own".
Fix: build the device key's post-quantum half (`docs/PQ-HYBRID.md`).

**V-04. A member, a bot or a locked device can add entries nobody reviews.** Reported; the filter was confirmed.
A member's change to an existing login waits for the owner. Anything new does not: a login for a site the vault lacks, and also a passkey, a card, a note or a file, none of which sharing is meant to carry. Labels from a member apply at once. A bot whose server is taken over could plant a login or passkey for a bank's site, which every device would then offer.
Where: `crates/vulti-ffi/src/lib.rs:2704-2729`, `crates/vulti-core/src/sync.rs:468-487`, `:572-575`, `:807-858`.
Disclosed: for new logins (spec issue 28). Not for passkeys, items, files or labels; the site says a bot's edits "wait for your OK".
Fix: refuse passkeys, items and files from members, and show new logins from a member as waiting.

**V-05. AutoFill on iPhone and Mac offers logins from other sites with the same name.** Confirmed.
With no exact match, AutoFill lists logins whose site has the same name, marked with their real site, for the person to pick. A look-alike domain is exactly the case where that list is dangerous.
Where: `apple/Shared/Core/QuickTier.swift:330-354`, `apple/Shared/Extension/QuickViews.swift:114-129`, `apple/MacAutoFill/CredentialProviderViewController.swift:275-290`.
Disclosed: yes, since the second refresh, on the docs page and in the spec.
Fix: remove the fallback from AutoFill, or keep it only for subdomains of the saved site.

**V-06. One approval can return every card, note, Wi-Fi password or ID.** Confirmed.
Items are filed under their kind as well as their title, so looking up "card" returns every card's number, holder and expiry, and "note" returns every secure note.
Where: `crates/vulti-core/src/quick.rs:245`, `:268-279`.
Disclosed: the feature is described; it is not listed as a limit of "one site per approval".
Fix: drop the kind words from the locked table, or list this under "Not protected".

**V-11. Downloads carry no checksum or signature.** Confirmed.
The release workflow uploads installers and `vulti-agent` as they are. The site's install line for a bot pipes the download straight into `tar`. No Apple, Android or extension build runs in CI.
Where: `.github/workflows/desktop.yml:246-295`.
Fix: publish SHA-256 sums and build attestations, sign the installers, and check the sum in the install instructions.
Since 26 December 2026, in 26.9: `SHA256SUMS` and GitHub build attestations for every download, and how to check them in `docs/REMOTE-AGENT.md`. Since 27 December 2026 the install lines for a bot check the sum before they unpack, and so does the prompt in the apps after 26.9. Still open: the installers are not signed.

**V-12. The picture key's robustness is tested only by simulation.** Confirmed.
"Screenshot, crop, JPEG, or a photo of a print" rests on a simulated JPEG, a simulated print and one crop size. No real printer, camera or JPEG library is in the tests. The one test that hides a key and reads it back is skipped in debug builds, which is how CI runs.
Where: `crates/vulti-core/src/picture/hidden/attack.rs`, `hidden/tests.rs:72`, `:98-99`; `.github/workflows/desktop.yml:82`.
Disclosed: the spec says real printers and cameras were not tested. The site states it as fact.
Fix: run that test in release mode in CI, test with real prints, and soften the sentence until then.

**V-13. Old keys of a one-device vault still open its backups.** Confirmed.
Restoring from a code and a key checks only that the pair belongs to the vault, not that it is the current pair.
Where: `crates/vulti-core/src/emergency.rs:502-546`.
Disclosed: in the spec, and on the docs page since the second refresh.
Fix: change the vault's key when keys are remade.

**V-14. The generator's "time to guess" shows only the kind figure.** Confirmed.
The line assumes a site that stores passwords properly (100,000 guesses a second). The code also holds a figure for careless storage (a million million a second) and never shows it. By the code's own test, the default password "takes about 11 years" on the first and 34 seconds on the second. The generator also offers shapes that Vulti's own health check calls weak: two or three bare words.
Where: `crates/vulti-core/src/genpass.rs:100-106`, `:198-210`; `health.rs:670-677`.
Fix: default to four words, show both figures, and do not offer shapes the health check rejects.

**V-15. On Windows and Linux the user check is the app's, not the hardware's.** Confirmed for Linux; reported for Windows.
The TPM key has an empty authorisation, so any program running as the user can use it without a prompt. The rate limit is a file the user can delete. Setting `VULTI_DEV=1` starts the shipped app with software keys and no user check, in a separate data folder.
Where: `desktop/.../platform/linux/TpmKeys.kt:21-25`, `desktop/.../platform/PlatformFactory.kt:15-22`, `desktop/.../core/Prefs.kt:13-33`.
Disclosed: the spec (10.1). The docs page says the key "needs a user check".
Fix: say so on the docs page, and leave the development platform out of release builds.
Since 27 December 2026 the docs page says so, and, for the release after 26.9, an installed app ignores `VULTI_DEV`. The rest is unchanged: nothing found lets the TPM ask for the user itself.

**V-16. Android writes the picture key to a cache file when saving it.** Reported; the write was confirmed.
"Save image" writes the picture to the app's cache folder for the share sheet and deletes it when the screen changes. If the app is killed first, the picture stays on the device beside the part of the key it unlocks.
Where: `android/.../app/MainActivity.kt:225-233`.
Fix: delete leftovers at start, and hand the picture over without a file.

**V-17. An agent's grant is wider than it looks.** Reported.
The grant belongs to the app, not to one agent, so a second program running `vulti-mcp` can use it. A change started under one grant can still be filled and finished after a new grant leaves that login out. Notes are given to the agent as written, and people keep recovery codes in notes.
Where: `apple/Shared/Core/AgentRotation.swift:57`, `:202`, `:218-235`, `:406-462`.
Fix: tie the grant to one connection, clear open changes on a new grant, and warn about notes on the grant screen.
Since 27 December 2026, for the release after 26.9: a new grant ends the open changes of every login it leaves out, on the Mac, Windows and Linux. The rest is unchanged.

### Low in the original review

| # | Finding | Where | Status |
|---|---|---|---|
| V-19 | Three more ways to tell the real vault from the decoy: the "key not saved" banner, `quick-memo.bin`, and automatic sync. | `apple/Shared/Core/Storage.swift:392`, `QuickTier.swift:189-197`, `AutoSyncModel.swift:140` | Banner confirmed; others reported |
| V-20 | The apps fetch the relay list and time every relay region whenever they run. The site's policy said Tailscale is involved only when devices are apart. | `apple/Shared/Core/Tailcat.swift:82-97`, `android/.../engine/Tailcat.kt:81-126` | Words fixed: the policy now says relays can be contacted at startup, even when devices are near |
| V-21 | On a shared Mac, the account name shown when sharing is chosen by the other account. | `apple/Shared/Core/SharedFolder.swift:188-196` | Confirmed, on Windows and Linux too. Fixed on 27 December 2026, for the release after 26.9 |
| V-22 | Two extension calls check the rate limit but are not counted by it, and one returns a site's usernames. | `apple/Shared/Core/QuickTier.swift:396-458` | Fixed on 27 December 2026, for the release after 26.9 |
| V-23 | A recorded unlock partial stays useful after a lost device is replaced (the spec says "until the next reshare"). Older, non-hybrid handshakes are still accepted. | `crates/vulti-core/src/unlock.rs:44-61`, `pairing.rs:802-834` | Reported |
| V-24 | A removed member's saves can still be taken in through a locked device. | `apple/Shared/Core/LockedInbox.swift:795-812`, `AutoSync.swift:1350-1368` | Fixed on 26 December 2026 in 26.9 |
| V-25 | Help pages: on Apple an image address in the downloaded file is not held to vulti.org; on Android a help link can open any kind of address. Both need vulti.org to be compromised. | `apple/Shared/UI/HelpViews.swift:929-931`, `android/.../ui/HelpScreens.kt:187` | Fixed on 27 December 2026, for the release after 26.9 |
| V-26 | A Mac copy is not marked as a password, so Universal Clipboard and clipboard managers get it. Decrypted previews sit in a temp folder and survive a crash. | `apple/Shared/Core/Clipboard.swift:14-22`, `apple/Shared/UI/AppModel.swift:2014-2033` | The copy: fixed on 26 December 2026 in 26.9. It stays on that Mac, is marked as a password, and goes when the app quits. Previews: for the release after 26.9, quitting the app with one open removes it too (27 December 2026). After a crash it still goes at the next start |
| V-28 | Stale lines in the design documents. The spec still names P-256 only among its primitives (10.5), and `docs/PQ-HYBRID.md` opens by saying the hybrid seal is unused. The two site lines first listed here are corrected. | as named | Confirmed |
| V-29 | Anyone with Vulti's reader can tell a picture is a key, and gallery pictures are the same for everyone. The landing page says only "Nothing in it says Vulti". | `crates/vulti-core/src/picture/hidden/mod.rs:61-66`, `:213-218` | Reported |
| V-30 | Android's lookup key is in the TEE, never StrongBox. On Apple, a Secure Enclave failure falls back to a software key without asking (Settings shows it). | `android/.../app/Keys.kt:281`, `apple/Shared/Core/DeviceKeys.swift:150-158` | Reported |

Also seen, not security: in the extension, a 2FA code sent by the owner is never filled, because `fillInPage` assigns to a constant when it fills a code alone (`extension/background.js:189`, `:206`). Passwords and codes the extension is holding are dropped the next time it looks, not on a timer.

### Marked fixed in the original review

**V-02. Two-device and one-device vaults were not post-quantum.** Was High.
Only three-device setup asked for the hybrid format, so the smaller vaults' records, vault key, backups and emergency keys rested on P-256 alone while the site said "Every vault is hybrid from the start". Both setups now make hybrid vaults, with a hybrid emergency key, code and picture key, and a one-device vault restores from a backup with its code and key. Tested in the Rust core and bindings, the Apple harness and the Android engine.
Where: `crates/vulti-ffi/src/lib.rs:1650-1664`, `crates/vulti-core/src/emergency.rs`.
Left over: a two-device or one-device vault made with 0.1.9 or earlier is not converted.

**V-07. Some locked uses left no trace in Activity.** Was Medium.
A passkey sign-in, Show code and Show CVV on a locked device recorded nothing. They are now recorded on iPhone, Mac and Android, and in the Windows and Linux app, which shares Android's engine. Tested in the core and the Android engine; on Apple the change was compiled and the code tests run.
Where: `apple/Shared/Core/QuickTier.swift` (`codeWith`, `passkeys`), `android/.../engine/Quick.kt`, `crates/vulti-core/src/activity.rs`.

**V-08. The extension did more than the privacy policy said.** Was Medium. Words only.
The policy now says the extension runs on every https page, notes a submitted login so it can offer to save it, and tells the app which sites have a password field. The code is unchanged; it could still ask the app about agent fills only while one is armed.

**V-09. Photos added as files keep their location.** Was Medium. Words only.
The policy and the landing page now promise this only for photos taken in Vulti or chosen from Photos. A picture added as a file is still stored as it is.

**V-10. Android asks for location, and the policy did not say so.** Was Medium. Words only.
The policy now lists location and start at boot on Android, and Wi-Fi and adding to Photos on iPhone.

**V-18. "A secret no device ever holds" was true only for three-device vaults.** Was Low. Words only.
The docs page now says which device can work the secret out at setup, and that a picture key's part is kept sealed on the devices.

**V-27. The emergency key check can be skipped in a two-device vault.** Was Low. Words only.
The docs page no longer says the vault "isn't ready until this passes".

## Archive · Part 3. Original recommendations

1. **V-01.** Done on 24 December 2026: the helper path on Windows is closed. Still to do: run one agent password change through a real browser on each platform.
2. **V-04, V-05.** Two code changes that remove ways to put the wrong login in front of someone. V-05 is now described on the site, which does not make the list safe on a look-alike domain.
3. **V-20.** Done: the privacy policy says relays can be contacted at startup, even when devices are near.
4. **V-11.** Done in 26.9, but for signed installers: releases carry checksums and build attestations.
5. **V-03, and older vaults under V-02.** Build the device key's post-quantum half, and a way to move an older two-device or one-device vault to the hybrid format.

## Archive · What held up well

- The two-of-three rule is enforced by the mathematics, not by a check that could be skipped, and the tests cover the failure cases.
- A locked device really cannot change or delete: those need signatures it cannot make.
- No telemetry of any kind, and the Tailscale library is built with its logging and metrics removed.
- The breach check, local discovery and the help pages do what the policy says.
- The spec's lists of limits and open issues are honest and specific. Most cryptographic weaknesses found here were already written down there.
