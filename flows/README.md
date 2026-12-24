# User flows

A model of everything a Vulti user can do, happy and bad, on every
platform, with ten personas walking it. It ties each action to the checks
that exercise it, so you can see what is covered and run only what a
persona or platform needs.

```text
flows/
  graph.py          states, context and the user actions (happy and bad)
  personas.py       the ten users and their journeys
  platforms.py      the 9 platforms and the check registry (which harness section covers what)
  vflows.py         the CLI: check, personas, tree, paths, coverage, plan, run, report, daily, status, parity
  screens.py        canonical screenshot names shared by every platform
  parity.py         side-by-side + diff of those screenshots
  agent_mcp.py      vulti-agent mcp over stdio (scale, concurrency, multi-device tcs)
  ledger/           per-host daily ledgers (macos.json, ubuntu.json, windows.json)
  ledger.json       leftover combined ledger; still merged for coverage
  drivers/extension.mjs   the browser extension's worker under a fake chrome.* and a fake app
  drivers/frames.mjs      pages with hostile frames in a real Chromium, the real suffix list behind them
  drivers/sites.mjs       the extension loaded in a real Chromium, on the fake sites, with a fake app
  drivers/fakeapp.mjs     that fake Vulti app, and a second device that sends or declines codes
  drivers/android-sites.mjs  Chromium on an Android emulator, on the fake sites, with the real app (debug build) as autofill service
  drivers/cdp.mjs         Chromium over DevTools, for the Android driver
  sites/                  172 fake sites: catalog.mjs (the variants), server.mjs, totp.mjs
  report.template.html    the report page (vflows.py report writes flows/out/report.html)
  gaps.md                 what is still untested and what each gap needs, highest risk first
  bugs-found.md, .json    every bug found by hand (2026-11-27 to 2026-12-21) and whether a test catches it now
```

## The model

A **node** is the state the user sees (`start`, `fresh`, `locked`,
`unlocked`, `decoy`, `gone`) plus a little context: how many devices the
vault has, whether there is a backup, an emergency key, items, the browser
extension, a lost device, a share, pending locked additions, and so on.

An **action** has where it can start (`from`), what it needs (`needs`, e.g.
`setup>=2`, `!lost`, `backup`), where it ends, what it changes, the
platforms that offer it (from docs/APP-UI.md "Where each feature exists"),
the outcome the user should see (`expect`), and its `checks`. A **bad**
action is a mistake, a cancel, a missing device or a hostile page, and its
`expect` is the safe outcome.

From any start, the explorer finds every reachable node and every action
in it. For the ten personas that is 650 to 4,920 situations and 13,000 to
113,000 (situation, action) pairs. A naive enumeration gives 100,000 to
500,000 sequences of six steps. The tree view handles this by growing on
demand and stopping wherever a path comes back to a situation it has
already passed.

## The personas

| | Who | Platforms | Shows |
|---|---|---|---|
| P01 | Maya, brand new | iPhone (+ Safari on iPhone) | one-device vault, wrong passphrase, cancelled Face ID, losing the only device and restoring from backup |
| P02 | Tom, brand new | Windows, Android, Chrome, Chrome on Android | no device lock, peer drops mid-setup, bad import file, http page |
| P03 | Priya, regular | Mac, iPhone, Safari on Mac | 2FA codes, picking from several logins, too slow to pick, save while locked |
| P04 | Diego, regular | Android, Linux, Chrome, Chrome on Android | locked adds and file drops merging on unlock, cards, sync while locked |
| P05 | Sam, power | Mac, iPhone, Windows, Chrome | three devices, two vaults, SSH agent, AI agent password rotation (and a refusal) |
| P06 | Lena, power | Linux, Mac, Android, Chrome | add device, files over the limit, damaged backup, rename with a device away |
| P07 | Ruth, recovering | Mac, iPhone | stolen phone, wrong emergency key, emergency unlock, replacing the device, change cut short |
| P08 | The Okafors, family | Android, iPhone, Windows, Chrome | sharing, wrong share code, member asks for a code, revoking |
| P09 | Nadia, at risk | iPhone, Android | decoy vault from retired logins, mistyped name, peer says No |
| P10 | Jun, error-prone | Mac, Chrome | app not running, hostile page, tab moved during approval, nothing to fill, dismissing Save |

`python3 flows/vflows.py personas` prints each journey step by step.

## The platforms and what can drive them

| Platform | Status | Automated driver | Level |
|---|---|---|---|
| mac, iphone | built | `apple/Harness` sections (`VultiHarness --one-device`, ...) | engine (both apps' engines, in one process) |
| android | built | `android/engine-test/run.sh <mode>` | engine |
| windows, linux | built, native calls unverified | the same Kotlin engine (engine-test), and `desktop` gradle tests | engine, ui (headless) |
| chrome-ext | built | `flows/drivers/sites.mjs` (the loaded extension on 172 fake sites); `flows/drivers/extension.mjs`; Mac relay via `VultiHarness --relay <native host>`; `BrowserBridgeTest` | browser, logic, engine |
| safari-ext-mac | built, never run in Safari | the same worker cases (it is the same `background.js`) | logic |
| safari-ext-iphone | **not built** | nothing | gap |
| android-browser | built: Chrome on Android has no extensions, the route is the Android autofill service | `flows/drivers/android-sites.mjs` (Chromium on an emulator, the app's debug build, the sign-in and 2FA sites); Save and cards by hand | device |

Device-level checks are listed as `manual.*`, never run. They are the
Windows and Linux checklists in desktop/PLATFORM-TESTING.md, driving the
real app UI (the iOS Simulator, computer use on the Mac, an emulator or
the Pixel), Safari, and Chrome on Android.

A Linux test machine with no logind session (so polkit shows no dialog)
can walk the desktop app with `VULTI_DEV=1`. That dev app keeps its own
browser socket and host name; add `VULTI_DEV_BROWSER=1` to have it stand
in for the installed app, so the stock extension reaches it. Never set it
where Vulti is installed.

Windows Server 2022 cloud VMs have no Windows Hello, so Unlock-gated walks
used to be skipped. `VULTI_DEV=1` on Windows now takes the same development
platform as Linux: software keys, `DevUserCheck` answers yes, data in
`%LOCALAPPDATA%\Vulti-Desktop-dev`. The gate is the exact value `1`; any
other value, and every release build, still uses Windows Hello. Launch
from a build tree (`VULTI_DEV=1` then the desktop app), not the installed
product.

## Ubuntu cloud VMs and the Android emulator

`.cursor/environment.json` sets `"virtualization": "nested"` so a Linux
cloud-agent VM gets `/dev/kvm`. Nested virtualisation is a Linux (and
Windows WSL) setting; it has no effect on a macOS VM.

Assumptions for Android UI walks and `DemoActivity` screenshots:

- `/dev/kvm` is readable and writable (`emulator -accel-check`).
- Android SDK with platform-tools, emulator, and a system image (the
  store shots use `vulti-store`, Pixel 9, Android 16 `google_apis`).
- JDK 17, `adb`, and the debug APK (`:vault:assembleDebug`).
- Canonical demo names: `locked-home`, `vault-list`, `login-detail`,
  `settings` (aliases of `home`, `list`, `detail`, `settings`).
- `adb shell cmd uimode night yes|no` for dark and light.

Without nested virtualisation the emulator cannot boot; record those
walks as `skipped` and keep the engine tests.

## Visual parity

Every platform writes light and dark PNGs. Canonical stems:

| Canonical | Desktop `ScreenshotTest` | Android `DemoActivity` | Apple shots |
|---|---|---|---|
| `locked-home` | `02-home` | `home` / `locked-home` | `locked` |
| `vault-list` | `27-list` | `list` / `vault-list` | `list` |
| `login-detail` | `35-detail-login` | `detail` / `login-detail` | `detail` |
| `settings` | `45-settings` | `settings` | `settings` |

```bash
python3 flows/vflows.py parity desktop/build/screens android/shots mac/shots
# writes flows/out/parity/{summary.md,summary.json,*-side.png,*-diff.png}
```

Dimension differences are reported and the second image is scaled before
the score. Exit 1 if more than 2% of pixels differ (override with
`--threshold`).

## vulti-agent MCP harness

`flows/agent_mcp.py` speaks JSON-RPC to `vulti-agent mcp` over real stdio.

- **Scale (#7):** `vulti_list` on a large ask-first vault must stay within
  80 KB of text.
- **Concurrency (#9):** a pending `vulti_need_logins` must not block
  `vulti_status` past a 60 s client timeout (the harness waits 10 s).
- **Offline fallback (#8):** two or more owner devices; after the sharing
  device goes offline, `member.json` `tcs` must cover every roster id so
  another device can approve `vulti_need_logins` / `vulti_need_code`.

Unit tests drive a fake stdio server and always run. Live checks need a
built agent and `VULTI_AGENT_LIVE=1`. Until the production fixes for #7–#9
land, a live failure is printed as a **known gap** and does not fail CI.
`--strict` turns those gaps into failures.

Coverage maps actions to harness *sections*, so a green cell means "a
check for this feature exists on this platform", not "this exact action
is asserted". Tighten a mapping by pointing the action at a narrower check
when one is written.

## The fake sites

`flows/sites` serves 132 pages modelled on real ones, each on its own host
(`s001.vulti.test` ...) over https:

- sign-in: 8 layouts (one form, username first, Next reveals the password,
  a dialog, drawn by script, a same-site frame, another site's frame, a
  shadow root) x 6 username boxes, sent by a form, fetch, Enter, a
  role=button or a link; and 16 odd ones (honeypot, show-password, React
  inputs, account chooser, lockout, CAPTCHA, SSO redirect ...);
- 2FA: TOTP boxes of every kind, six one-digit boxes, 8 digits, the code
  on the password page, emailed and texted codes, backup codes;
- a code on another device: Send code or Decline there (a code that needs
  two devices), Ask owner for code on a shared login;
- sign-up, change password, reset password (link, code, expired, used
  twice, with 2FA), turning on 2FA (QR, small QR, key only), checkout
  (autocomplete, lists, MM/YY boxes, a same-site frame, a known
  payment provider's frames, an unknown one's frame);
- the rules: plain http, the tab moving to another site meanwhile.

`flows/drivers/sites.mjs` walks them in headless Chromium (Chrome for
Testing, Chromium, Brave, Chrome or Edge; `--browser` or `VULTI_BROWSER`)
with the extension loaded (`--load-extension`, or CDP `Extensions.loadUnpacked`
on branded Google Chrome, which ignores that switch): its worker, its popup pressed like a user (Get,
the list, Get 2FA code, Ask owner for code, Edit, Generate, Save, Save 2FA
code, Fill card, the Save offer), `chrome.scripting` and `content.js` in
every frame. The user's own steps on the page are trusted clicks, typing
and Enter. `drivers/fakeapp.mjs` answers as the Vulti app, from a vault each
site's test sets up, and plays the other device. Results are read from the
site (signed in, changed, paid, 2FA on) and from what the app was asked.

The extension is loaded from a copy with two test-only changes: host
permission `<all_urls>` for the Turn on 2FA sites alone (a popup opened by a script gets no activeTab grant, which the tab picture needs)
and `native()` posting to the fake app over local http. Never let a test
browser use native messaging on a Mac with Vulti installed: Chromium finds
the native host per user, not per profile, so it reaches the real app.

`expect` in catalog.mjs is what a good password manager does on the page;
`gap` notes where Vulti falls short on purpose or for now, reported as a
known gap (and as a failure once it works, so the note is removed). A frame
from another site (an SSO widget, a payment provider not on the
extension's list) is never filled with the tab's login or card, by design.
A sign-in frame the page shows from another host of its own site
(`id.<site>`) is filled by Get; the test sites' other site is
`*.vultipay.test`, since every test site shares `vulti.test`.
A listed provider's card frames are filled with the card (the test sites'
provider is `provider.vultipay.test`).

### Android Chrome

`flows/drivers/android-sites.mjs` walks the sign-in and 2FA sites in
Chromium on an Android **emulator** (never a phone: it refuses any serial
that is not `emulator-*`), with the real Vulti app as Android's autofill
service. The page is read over DevTools (`drivers/cdp.mjs`, the same helpers
as the desktop driver); Vulti's side is tapped like a person through adb:
the suggestion "Vulti: Get <site>", the PIN for the app's check, the login.

Chromium stands in for Chrome (which installs only from Play). Only the
app's **debug** build serves it: `BuildConfig.TEST_BROWSER` names
`org.chromium.chrome` and the Android test key Google's snapshot builds are
signed with; release and profile builds serve the listed browsers alone.

Once per emulator:

1. An emulator with a screen-lock PIN (1234, or set `VULTI_PIN`); a
   Chromium snapshot from Google's `chromium-browser-snapshots` bucket
   (`Android_Arm64` or `Android`, `chrome-android/apks/ChromePublic.apk`)
   installed with `adb install`.
2. The Vulti debug build: `cd android && ./gradlew :vault:installDebug`,
   then a one-device vault holding the flows login: ana@example.com,
   Correct-Horse-1, site vulti.test, 2FA key JBSWY3DPEHPK3PXP.
3. `node flows/drivers/android-sites.mjs prepare`: the sites' CA as a user
   certificate (kept in `flows/out/sites-cert`, made once; a page with a
   certificate error gets no autofill), Chromium's flags (the sites' names
   go to the Mac at 10.0.2.2), Vulti as the autofill service.
4. In Chromium: Settings > Autofill services > Autofill using another service.

Sites the one test vault cannot serve (a phone number as username, an
8-digit key, a second login, a login without a 2FA key for an emailed
or texted code) are left out; `--list` says which and why.
Vulti allows 30 fills that find a login, then one every 2 minutes
(`GetThrottle`); the driver resets that allowance every 8 sites, on the
emulator only, since a long run is not what the limit is for.

The test login's **Code on one device** is on: the emulator's vault has
no second device, so a split code would wait for a Send code that never
comes. Send code and Decline are played by the desktop run (`sites.mjs`).

Known gaps on Android go in `ANDROID_GAP`, `ANDROID_GAP_LAYOUT` and
`ANDROID_GAP_TWOFA` in the driver; none now. The two this run found
(2026-12-21) are fixed: a username-first step is offered (an empty answer
there kept Chrome from asking again on the password step), and a code box
known only by its label or six one-digit boxes are filled
(`AutofillPolicy.codeField`, `codeBoxes`, `userField`).

## The network lab

Most bugs found by hand on devices were networks the harness never had: a
phone on mobile data, Wi-Fi that keeps devices apart, a link cut or gone
quiet part way (bugs-found.md, layer multi-device-network). The lab runs
the real engines over an in-memory stand-in for tailcat and iroh, offline,
with per-pair latency, bandwidth, silence, cuts after N bytes and devices
going offline, plus a local host that takes a hello and never answers.

- Apple: `apple/Harness/NetLab.swift`, `NetLabTest.swift`;
  `VultiHarness --net-lab` (also in the full run). About 2 minutes.
- Android: `android/engine-test/NetLabTests.kt`; `sh android/engine-test/run.sh netlab`.
  It runs on the release core, as the apps do (it builds it if needed): the
  debug core seals a big vault's file about 20 times slower, which made 30
  saves look like 22 s when the app takes under 4.
- The seam: `TailcatLab` in `Tailcat.swift` and `Tailcat.kt`, a node's
  `lab`. Null in the apps; set only by the lab.

Each run checks setup and unlock with nothing local, the silent local host,
1,500 logins over mobile data and the bytes of a later edit, 30 changes, a
big sync cut part way, a link cut every 150 KB, the bytes of a connection
with nothing to sync, devices from before sketches, a device going quiet and
coming back, and an offline device not holding up the others. A check
prints `GAP` instead of failing for a known gap; it becomes a check once
fixed. Gaps on 2026-12-22:

- Apple: a save in a vault of 1,500 logins takes about 300 ms (release build
  too).

Fixed 2026-12-22: each connection opened with both sides' summaries, 32
bytes a record (283 KB for 4,500 logins), so a link that dropped before they
were through never synced; and a big change went in parts of up to 512 KB,
kept only whole. Now a connection opens with sketches (about 14 bits a
record, 13 KB both; docs/APP-PROTOCOL.md "Sketches"), parts are 64 KB, each
taken into the log as it lands, and the log is reconciled once a run of
parts stops. A connection with nothing to sync costs 33 KB; a link cut every
150 KB gets 1,500 logins across (Android about 50 s, Apple about 90 s: its
lab guest dials again every 4 s).

The core has the same idea without a network: `crates/vulti-core/tests/convergence.rs`
(three devices, random edits, imports, locked saves and cut merges, by
seed), `quick_agrees.rs` (a locked Get finds what the vault holds) and
`import_counts.rs`. Its `#[ignore = "bug: ..."]` tests are the merge bugs
found: a locked label edit can wipe a newer notes edit; two devices editing
different fields keep one; the same import on two unlocked devices doubles
every login. Run them with `cargo test -p vulti-core --test convergence -- --ignored`.
Fixed 2026-12-21: a locked edit that arrived before its login became a second
login; now that early copy is folded into the login when it comes, and what
it changes waits for review (`fold_early_logins` in sync.rs).

## Running

```bash
python3 flows/vflows.py check                 # the model is consistent: journeys legal, no dead actions, checks known
python3 flows/vflows.py tree -p P07 -d 3      # what Ruth could do, three steps deep
python3 flows/vflows.py coverage -p P02       # Tom's actions x his platforms
python3 flows/vflows.py plan -p P05 --platform windows
python3 flows/vflows.py run  -p P10 --platform mac --root /path/to/vulti
python3 flows/vflows.py daily --platform windows  # one platform's least-recently-tested actions
python3 flows/vflows.py status                # coverage merged from ledger.json and ledger/*.json
python3 flows/vflows.py merge-ledger          # flows/out/ledger-merged.json
python3 flows/vflows.py report                # flows/out/report.html (serve flows/out: it is ~7 MB)
python3 flows/vflows.py parity DIR [DIR ...]  # canonical screens across platforms
python3 -m unittest discover -s flows/tests -v
python3 flows/agent_mcp.py                    # fake stdio; --live talks to vulti-agent
node flows/drivers/extension.mjs              # the 26 extension cases alone
node flows/drivers/frames.mjs                 # what frames an attacker controls get, in a real browser (needs cargo build -p vulti-host)
node flows/drivers/sites.mjs --jobs 6         # every fake site, the extension loaded (about 8 minutes)
node flows/drivers/sites.mjs --kind device    # one kind: login 2fa device signup change reset otp-setup checkout rules
node flows/drivers/sites.mjs s010 s097 -v     # some sites, with each failure's detail
node flows/drivers/android-sites.mjs --kind 2fa   # Chrome on Android: login or 2fa (a prepared emulator; about 15 s a site)
```

`run` takes `--scope journey` (default: the persona's journey) or
`--scope explore` (every action the persona can reach). It runs each
Apple or Android section once in its own process, all desktop classes in
one Gradle run, and all extension cases in one Node run. It never runs a
whole harness unless you pass `--allow-full`, and never needs the internet
unless you pass `--allow-net`. Results go to `flows/out/run-*.json`.

A device walk goes in the ledger with `vflows.py record --action A
--platform P --result pass|fail|skipped --note "..."`. Use `skipped` when
the machine could not do the walk at all (no Apple signing team, no
`/dev/kvm` for an emulator, no Windows Hello on Windows Server): it is not
a failure of the app, and the pair is offered again on a machine that can.

Daily runs write `flows/ledger/macos.json`, `ubuntu.json` or
`windows.json` for the machine they run on. `status` and the next day's
pick merge those files with `flows/ledger.json`, so parallel OS PRs do
not edit the same ledger. `--ledger PATH` still pins one file.

`--root` picks the checkout whose builds the checks use. A fresh worktree
has no native libraries (`VultiHarness`, `target/debug`, `desktop/native`),
so point it at a built checkout or build first (apple/README.md,
android/README.md, desktop/README.md).

## Extending

- **A new action:** add `A(...)` in graph.py with its `checks`, then run
  `vflows.py check`. It fails if no persona can ever reach the action or
  if it names an unknown check.
- **A new check:** add it to `CHECKS` in platforms.py with the platforms
  it covers and at what level. For an extension case, add the function to
  `CASES` in drivers/extension.mjs and its name to the `ext.*` list.
- **A new persona:** add it to personas.py. `check` walks its journey and
  reports the first step that is not possible at that point.
