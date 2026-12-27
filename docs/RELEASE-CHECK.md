# Release check

Everything a release touches, checked top to bottom, twice: before the tag,
and once the release is live. Record each run at the end.

A check that could not be run is written down as not checked, never as
passed. What only a real device can show says so.

The site waits for the release. Once main holds the new version's changelog
entry, `pages.yml` publishes nothing until that version is the latest release,
and then the release runs it. So merge the changelog with, or before, the
features it describes: without the entry, a merge publishes their help early.
A fix to the site or the policies that can't wait is published from a branch
(the top of `pages.yml` says how).

## Before the tag

`python3 scripts/release-check.py before v26.N` covers the first group. CI
runs it on the tag too, and nothing is released if it fails.

1. **By script**
   - One version and build in every app and the extension, the app ID, and a
     changelog entry.
   - Both privacy policies explain every permission the apps ask for, with
     the same date.
   - The help and audit pages match their sources, every language is
     complete, and the flow model holds.
   - No picture is of a screen that has changed (`scripts/pictures.py`), the
     claims in `docs/claims.json` match the code (`scripts/claims.py`), and
     every test is run by something (`scripts/check-suites.py`).
   - Store texts fit their limits. Links inside the site and the docs work.
   - No published advisory in what ships that `docs/DEPENDENCIES.md` does
     not answer.
2. **Tests.** The `desktop` and `flows` runs are green on the commit to be
   tagged, not on one before it. CI fails if fewer tests ran than last time
   or one was skipped. Run `desktop` by hand with `version` 26.N too: its
   `installed` job updates the public 26.6 with a vault in it to this
   version, and has an agent change a password in Chrome and Brave
   (`desktop/update-check`). Every gallery picture holds a key: `cargo test
   --release -p vulti-core --lib every_gallery_picture -- --ignored`, too
   long for CI. On a Mac: `sh scripts/test-apple.sh` with the built
   `VultiHarness` (with no argument the harness leaves out ten sections),
   and Apple with Android (`scripts/interop-inbox.sh`).
3. **Coverage.** `python3 flows/vflows.py status`: nothing failing, and every
   feature in the changelog has a check that ran since it was written. The
   ledger holds only what really ran: compare its last days with the runs.
4. **Bugs.** No open issue or known bug that loses data, exposes a secret or
   stops an unlock.
5. **Security.** Read the changes since the last release for keys, crypto,
   IPC, permissions and what is logged or kept in a plain file. `docs/AUDIT.md` still says what is
   true, and names the version a fix arrives in.
6. **Personal data.** None in the changes, the screenshots or the release
   notes.
7. **Words.** The script knows only the claims on its list. Read the site,
   docs, store texts and `docs/AUDIT.md` for the rest: is each claim true of
   this version, and is there a test or a line of code that shows it? Add
   the ones with a number, a limit or a promise to `docs/claims.json`. For
   each changelog line, read what the site, docs, READMEs,
   privacy policy, terms and store listings say about it. A change to what
   leaves a device also changes the store privacy answers in
   `docs/store/store-listing.md`.
8. **Pictures.** `python3 scripts/pictures.py` names each stale one on the
   site and in the App Store, Play and Chrome listings, and how to retake
   it. Look at every retaken picture, then record it with `pictures.py
   taken`. The script sees changes in the code it is told about, so also
   leaf through them all beside the app.
9. **Licences.** The script sees that `site/licences.txt` is current. A new
   kind of dependency, such as a model or a font, is added to
   `scripts/build-licences.py` by hand.
10. **Devices.** Update over the last release, never a fresh install only, on
    a Mac, an iPhone, an Android phone and a watch: unlock, sync, fill, a
    2FA code. The extension in Chrome and in Safari.

## Once it is live

`python3 scripts/release-check.py after v26.N` covers the first item. Use a
checkout of what the site was deployed from.

1. **By script.** It is the latest release, every download opens under both
   addresses and has the SHA-256 that `SHA256SUMS` says, the site shows the
   version, and every page is the one in the repo.
2. **The files themselves.** Download them. `vulti-agent --version` and the
   installers' own version say 26.N, and each carries the runtime's licences.
3. **Stores.** Each listing that is live shows 26.N, the right pictures and
   the right privacy answers. The site links the listings that are live, and
   no others.
4. **An update** from the last release on each device keeps the vault and
   syncs.

## Runs

Newest first.

### 26.9 (26 December 2026, once live)

**Right**

- `release-check.py after`: 26.9 is the latest release, all 11 downloads and
  `SHA256SUMS` open, and every page of vulti.org is the one in the repo.
- Every download matches `SHA256SUMS` and the SHA-256 GitHub lists, and GitHub
  has an attestation for each. The release job checked those before 26.9
  became the latest.
- The five `vulti-agent` archives, the `.deb`, `.rpm` and `.msi` files are
  26.9. The Linux x64 agent starts with no Java installed. The agents and the
  `.deb` files carry the licences.
- The tag's own run, every job at the first try: 26.6 with a vault in it,
  updated on Windows 24 of 24, with the `.deb` 23 of 23 and the `.rpm` 2 of 2,
  and an agent's password change in browsers on both.

- What had been left on a Mac before the tag, on fd40ba8 with test copies.
  `test-apple.sh`, the part `couple`: 109 checks, so all 13 parts pass, 2,562
  checks in two sittings. `interop-inbox.sh`, both ways: 17 checks in Swift and
  83 in Kotlin. `vflows.py daily` for the Mac and iPhone: 10 of 10 runs, 40
  pairs, without the checks that need the internet and the five walks by hand.
- 26.9 is on the owner's Mac and iPhone, and works.

**Not checked**

- `gh attestation verify` on a download, from here: the network blocks it.
- Store listings for 26.9: neither store has it yet. Google Play has 26.8. The
  App Store has 26.7 since 27 December: its description is word for word
  v26.7's, the seller, age rating and iOS version are right, and the site links
  it. Its eight pictures and its privacy answers can't be read from here.
- The Windows `.exe`'s own version, and the Windows, macOS and Arm programs
  beyond the version in their files.
- A bot's ask while locked with real Touch ID, and on the phones.
- That a password copied on a Mac stays off the iPhone's clipboard.
- An update on a real Android phone or watch.
- The extension in Safari, and in branded Chrome on a Mac.

### 26.9 (26 December 2026, before the tag)

**Found and fixed before the release**

- The spec said that answering a bot while locked keeps nothing a stolen
  device's quick store does not already give up. It keeps a list: someone with
  the device, its passcode and a way past the app reads those logins without
  guessing each site. `docs/SPEC.md` and the site's security page say so now.

**Right**

- `release-check.py before`: versions, builds, app IDs, changelog, policies,
  pictures, claims, tests, languages, store text lengths and links.
- Advisories, from OSV's bulk files of the same day: seven match what ships,
  and `docs/DEPENDENCIES.md` answers each. No dependency changed since 26.8.
- The whole engine test, 1,580 checks, on the code of 31ac58a (only docs
  changed after it). `harness` and `flows` there, the five `vulti-agent`
  builds, and the Linux Arm app.
- On a Mac at 31ac58a, by hand on test copies with a stand-in for the user
  check. An iPhone in the Simulator and an Android emulator, updated from 26.8
  with a vault in it: unlock, link, a login saved on Android while locked
  before the update, sync from Android to the iPhone, a 2FA code on both, and
  fill in Chrome and Safari (Safari's field was filled, not read back). A real
  `vulti-agent` asking the locked Mac app: only the quick access login was
  listed and sent, and after a reopen a new ask showed in 6 seconds. A
  password copied on the Mac is marked as one, and is gone after Vulti quits.
- On a Mac at 31ac58a, `test-apple.sh`: 2,453 checks pass in 12 of its 13
  parts, none fails. The last is below.
- The release files' checksums and attestations: main's first `attest` job
  signed 11 files.
- Read for security: the changes since 26.8. No personal data in them. Every
  retaken picture was looked at.
- `vulti-core` has not changed since 26.8, so the gallery pictures were not
  run again.

**Known, for the next release**

- A locked device keeps whichever list of members reached it last. An older
  one from another device can bring back a removed member, or drop a new bot,
  until it next syncs with an unlocked device that is up to date. A bot's ask
  still needs the owner's Allow.
- An iPhone or Mac that asks someone else for a login or code can wait 40
  seconds or more after that person closes and reopens Vulti.
- The rest of V-04 in `docs/AUDIT.md`. The Windows installer is not signed.

**Not finished or not run**

The owner chose to release without waiting for these.

- At 31ac58a the Windows and Linux x64 jobs of `desktop` had not finished,
  nor the installers updated from 26.8. The tag's own run does those builds
  and tests again, and the update from 26.6, before the release becomes the
  latest.
- `test-apple.sh`, the part `couple`: stopped before it had a result.
  `interop-inbox.sh` and `vflows.py daily`: not run, so the ledger has nothing
  new for this release.
- After the update: a login added on the iPhone, and opening a file or a
  password there. The Mac and watch apps were not updated from 26.8.
- A bot's ask while locked with real Touch ID, and on the phones.
- That a password copied on a Mac stays off the iPhone's clipboard.
- An update on a real Mac, iPhone, Android phone or watch.
- The extension in Safari, and in branded Chrome on a Mac.

### 26.8 (25 December 2026, once live)

**Right**

- `release-check.py after`: 26.8 is the latest release, all 11 downloads open
  under both addresses, and every page of vulti.org is the one in the repo.
- Every download matches the SHA-256 GitHub lists and is 26.8: the five
  `vulti-agent` archives, the `.deb`, `.rpm` and `.msi` files. The Linux x64
  agent starts with no Java installed and answers an agent. The agents and the
  `.deb` files carry the licences.
- The tag's own run did the `installed` job for the first time: 26.6 with a
  vault in it, updated on Windows 24 of 24, with the `.deb` 23 of 23 and the
  `.rpm` 2 of 2, and an agent's password change in browsers on both.

**Found, for the next release**

- That run's first Linux x64 build failed one engine check, "ask: A hears it
  was answered", and passed when run again. The cause is most likely in the
  test: a connection begun before that step could bring the ask to the second
  device first, so the first, stopped at once, never had it to close. Seen once
  more under heavy load, with a trace; that step alone passed 640 times.
- Looked into with it: a connection turned away while the last link was still
  closing doubled its wait each time, up to a minute. In 26.7 too.
- An unlock code shown while the last link was still closing could stop being
  found on the local network. Android, Windows, Linux and `vulti-agent`, in
  26.7 too. Closing and showing the code again works around it.

**Not checked**

- The App Store listing: not public yet. Google Play had 26.8 on 26 December,
  with the version, "What's new", data safety answers and privacy link that
  `docs/store` has. Its pictures could not be opened from here.
- The Windows `.exe`'s own version, and the Windows, macOS and Arm programs
  beyond the version in their files.
- An update on each real device.

### 26.8 (25 December 2026, before the tag)

**Found and fixed before the release**

- Locking Android, Windows, Linux or vulti-agent just as a member's device
  connected could tell that device it was removed, and it then deleted the
  shared logins. 26.6 and 26.7 have this too; Mac and iPhone do not. One of
  two builds of the same commit showed it, in
  `automaticSyncWithTheDesktopAsHost`. With a delay added by hand it failed
  every time, and with the fix never.
- With two vaults, the Windows and Linux window could keep the other vault's
  colour after a switch.
- A new rule for the CVV would have offered it for saving as a password. It
  never shipped.

**Right**

- `release-check.py before`: versions, builds, app IDs, changelog, policies,
  pictures, claims, tests, languages, store text lengths and links.
- Advisories, from OSV's bulk files of the same day: seven match what ships,
  and `docs/DEPENDENCIES.md` answers each.
- At 9e6ad59 (only the ledger and docs changed after it), every `desktop` and
  `flows` job, twice for `desktop`. The engine: 1,515 checks in the whole run,
  161 for two devices each in both vaults.
- The 26.8 installers over the public 26.6 with a vault in it: Windows 24 of
  24, the `.deb` 23 of 23, the `.rpm` 2 of 2, with the update cut off part way
  too. An agent changed a password with the installed app: in Chrome on both,
  in Brave on Windows.
- The extension on the 174 test sites, with the code of this release: all
  pass. Its own checks pass.
- Read for security: every change since 26.7. No personal data in them. The
  retaken pictures of the locked home and the watch were looked at.
- On a Mac, the Mac and iPhone code at 56c395b (9e6ad59 changes none of it):
  `test-apple.sh`, 2,531 checks in 13 runs; `vflows.py daily` for the Mac and
  iPhone, 28 checks, then `apple.fetch` by itself. The ledger's six failing
  pairs pass: none is failing now.
- The first of those runs failed, in `whole`, `records`, `apple.full` and
  `apple.key_change`. The Mac had gone to sleep in the middle; the first two
  stopped as it woke. Kept awake, every one passed, with the same build.
- On a Mac at 9e6ad59: the Android engine, 2,413 checks, tailcat and iroh
  included; `interop-inbox.sh`, both ways.
- The store builds, signed: iPhone with the watch at 56c395b, Android and Wear
  OS at 9e6ad59.
- By hand in the Simulator and an emulator, on the bot fixes before they were
  merged: a password request with its 2FA code, the codes ending after 5
  minutes, a code on a subdomain, a request back after a lock.

**Known, for the next release**

- A member removed and added again, or with a new key, may connect to another
  of the owner's devices before that one has synced. It is then told it was
  removed, and deletes its copy. All platforms, as in 26.6.
- V-04, V-11, V-24 and V-26 in `docs/AUDIT.md`.

**Not checked from here**

- An update on a real Mac, iPhone, Android phone or watch, or from 26.7 in the
  Simulator or an emulator.
- Fill card on the payment page that was reported: only a test page made like
  it.
- The extension in Safari, and in branded Chrome on a Mac.
- 43 of 413 feature and platform pairs have never been covered by a check.

### 26.7 (25 December 2026, once live)

**Right**

- `release-check.py after`: 26.7 is the latest release, all 11 downloads open
  under both addresses, and every page of vulti.org is the one in the repo.
- Every download is 26.7: the five `vulti-agent` archives, the `.deb`, `.rpm`
  and `.msi` files. The Linux x64 agent starts with no Java installed and
  answers an agent. The agents and the `.deb` files carry the licences.
- With the real installers, on this code: 26.6 with a vault in it, updated on
  Windows, with the `.deb` and with the `.rpm`; and an agent's password change
  in Chrome and Brave (the `installed` job, not in the tag's own run yet).

**Not checked**

- The App Store listing: not public yet. Google Play had 26.7 on 26 December:
  its version, name, publisher, text, data safety answers and privacy link are
  the ones in `docs/store`, and the site links it. Its pictures could not be
  opened from here.
- The Windows `.exe`'s own version, and the Windows, macOS and Arm programs
  beyond the version in their files.
- An update on each real device.

### 26.7 (25 December 2026, before the tag)

**Found and fixed before the release**

- A bot's ask for logins now shows only in its own vault (Android, Windows,
  Linux).
- A 2FA code approved while the other device asked again was lost.
- Imports dropped the spaces at the ends of passwords and notes.
- The Java inside the installers and `vulti-agent` was not checked when it
  was fetched. It is now fetched by its SHA-256 (`scripts/ci-java.sh`). The
  Java in every 26.6 download was compared with Adoptium's signed files: it
  is theirs.

**Right**

- `release-check.py before`: versions, builds, app IDs, changelog, policies,
  pictures, claims, tests, languages, store text lengths and links.
- Advisories, from OSV's bulk files (the cloud can't reach its API): seven
  match what ships, and `docs/DEPENDENCIES.md` answers each.
- The extension on the 172 test sites: all pass. Its own checks pass.
- The engine with two vaults: 1,487 checks in the whole run, 161 for two
  devices each in both vaults.
- Read for security: the changes since 26.6, two vaults and its move of the
  files included. No personal data in them.
- Every gallery picture holds a key (48 of 48).
- On a Mac, at b996d2c (only tests and docs changed after it):
  `test-apple.sh` 2,511 checks in one run, nothing skipped;
  `interop-inbox.sh` both ways; every part of the Android engine test,
  tailcat and iroh included; `vflows.py daily` for the Mac and iPhone, 28
  checks. The Mac was busy. Two of the 28 and two of the Android engine's
  1,487 failed once, and passed twice each when run again.
- The extension in Brave on a Mac, with a stand-in for the app: the 172 test
  sites, password changes included.
- An update from 26.6 with a made-up vault: Android, from the shipped app, on
  an emulator (logins, files, 2FA code, picture key, a locked Get); iPhone,
  both built from source, in the Simulator (the same, but no files).
- With both updated: a login saved while locked in 26.6 and still waiting
  joins the vault at the first unlock, on Android and iPhone. An Android and
  an iPhone paired in 26.6 unlock together and sync a new login each way.
  AutoFill with the vault locked fills in Chrome on the emulator and in
  Safari in the Simulator.
- vulti-agent at 4ca6c2e on a Mac: `RemoteAgentTest`, with a joined agent
  asked for its status while a request waits. The packaged agent answers too,
  but was only run without a vault.

**Known, for the next release**

- After a refused password, the extension can be too late to see the page's
  error, and tells the bot there was none (test sites s169 and s171, now and
  then). 26.6 gets this wrong every time.
- V-04, V-11, V-24 and V-26 in `docs/AUDIT.md`.

**Not checked from here**

- An update on a real Mac, iPhone, Android phone or watch.
- An update of the Mac app itself: only the harness's move of the files.
- The extension in Safari, and in branded Chrome on a Mac.
- An update of the watch app, and a real watch unlocking a real phone.
- A second vault synced between real devices.
- 43 of 413 feature and platform pairs have never been covered by a check.

### 26.6 (24 December 2026, checked after its release)

**Wrong, and fixed for 26.7**

- No app or download carried its open-source licence notices. Now
  `site/licences.txt`, in Docs, in the Windows and Linux apps and beside
  vulti-agent.
- Neither privacy policy said why the apps ask for Bluetooth and nearby
  devices.
- The iPhone AutoFill extension wrote the address of each site it was opened
  on to a plain-text file on the phone. It was never sent anywhere. The file
  now names no site, and the old one is deleted when AutoFill next opens.
- `scripts/build-audit.py` would have brought old links back to the audit
  page.
- Three published advisories in serde_json. None could reach Vulti; updated
  to 1.0.157.
- The extension on the 168 test sites: 165 passed. s104 is a fault in the
  extension: after an agent signs in, it sometimes never reports that the
  page left the form. s099 and s128 were faults in the test. All three pass
  with the change "Fix the agent sign-in report", four runs of four.

**Right**

- Versions, builds, app IDs, changelog, store text lengths, links, ten
  languages, flow model. All 11 downloads open under both addresses, and
  every page of vulti.org is the one in the repo.
- 301 Rust tests, and the extension checks. The Linux x64 agent and `.deb`
  opened and report 26.6.
- Read for security: the changes since 0.1.25 to the Rust core, the agent,
  the browser bridge, the extension, permissions, entitlements, and the
  Android co-signer, app fill and bot grants. Found: the AutoFill file above.

**Not checked**

- An update on a real Mac, iPhone, Android phone or watch, and the Apple and
  Android test suites.
- The Swift side of the same changes, except the browser bridge and
  AutoFill. The AutoFill fix has not been compiled.
- Screenshots against the current screens. Checked later the same day: seven
  on the site were behind the app and were replaced; Settings, the two
  picture-key screens, the link preview and one Play picture need retaking.
- The Windows, macOS, RPM and Arm downloads, beyond that they open.
- Store listings: not public yet.
- 109 of 418 feature and platform pairs have never been covered by a check.
