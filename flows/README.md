# User flows

A model of everything a Vulti user can do, happy and bad, on every
platform, with ten personas walking it. It ties each action to the checks
that exercise it, so you can see what is covered and run only what a
persona or platform needs.

```text
flows/
  graph.py          states, context and the 91 actions (57 happy, 34 bad)
  personas.py       the ten users and their journeys
  platforms.py      the 9 platforms and the check registry (which harness section covers what)
  vflows.py         the CLI: check, personas, tree, paths, coverage, plan, run, report
  drivers/extension.mjs   the browser extension's worker under a fake chrome.* and a fake app
  report.template.html    the report page (vflows.py report writes flows/out/report.html)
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
| chrome-ext | built | `flows/drivers/extension.mjs`; Mac relay via `VultiHarness --relay <native host>`; `BrowserBridgeTest` | logic, engine |
| safari-ext-mac | built, never run in Safari | the same worker cases (it is the same `background.js`) | logic |
| safari-ext-iphone | **not built** | nothing | gap |
| android-browser | Chrome on Android has no extensions: the route is the Android autofill service | nothing automated | manual |

Device-level checks are listed as `manual.*`, never run. They are the
Windows and Linux checklists in desktop/PLATFORM-TESTING.md, driving the
real app UI (the iOS Simulator, computer use on the Mac, an emulator or
the Pixel), Safari, and Chrome on Android.

Coverage maps actions to harness *sections*, so a green cell means "a
check for this feature exists on this platform", not "this exact action
is asserted". Tighten a mapping by pointing the action at a narrower check
when one is written.

## Running

```bash
python3 flows/vflows.py check                 # the model is consistent: journeys legal, no dead actions, checks known
python3 flows/vflows.py tree -p P07 -d 3      # what Ruth could do, three steps deep
python3 flows/vflows.py coverage -p P02       # Tom's actions x his platforms
python3 flows/vflows.py plan -p P05 --platform windows
python3 flows/vflows.py run  -p P10 --platform mac --root /Users/dev/vulti
python3 flows/vflows.py daily --platform windows  # one platform's least-recently-tested actions
python3 flows/vflows.py report                # flows/out/report.html (serve flows/out: it is ~7 MB)
node flows/drivers/extension.mjs              # the 22 extension cases alone
```

`run` takes `--scope journey` (default: the persona's journey) or
`--scope explore` (every action the persona can reach). It runs each
Apple or Android section once in its own process, all desktop classes in
one Gradle run, and all extension cases in one Node run. It never runs a
whole harness unless you pass `--allow-full`, and never needs the internet
unless you pass `--allow-net`. Results go to `flows/out/run-*.json`.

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
