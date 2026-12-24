# Vulti for Windows and Linux

The desktop app for Windows 10 1803+ / 11 (x64) and Linux (x64, arm64;
glibc 2.28+), in Kotlin with Compose Multiplatform Desktop (Material 3). It
shows the Mac's screens (docs/APP-UI.md) and is a full Vulti device: it
can host or join setup, an unlock and Add device, hosts a rename, is the
browser extension's host, and shares with other accounts on the same
computer (docs/APP-PROTOCOL.md, docs/SPEC.md 8.6). macOS runs it too, for
development only.

What it does not offer (docs/APP-UI.md "Where each feature exists"):
passkeys, a share sheet and credential exchange import, which Windows and
Linux have no system support for. Wi-Fi Join needs NetworkManager on
Linux. Agent password changes (SPEC.md 6.22) come in through
`vulti-relay mcp`.

## Layout

`src/main/kotlin/com/vulti/desktop/`:

- `Main.kt`: the window, the menu bar (File, Vault, Help) and its
  accelerators, the system theme, the single-instance raise.
- `core/`: everything that is not drawing: the state machine and the UI
  state (every screen as state, the actions, the UI strings), the store on
  disk, mDNS, the hosts of setup and rename (the engine does the rest), the
  emergency key after setup, the browser bridge, the folder shared between
  accounts, the agent's password changes, QR codes, the daily reminder.
- `agent/`: vulti-agent, the remote agent that runs without a window
  ([REMOTE-AGENT.md](../docs/REMOTE-AGENT.md)).
- `ui/`: the Compose screens, drawn from the UI state only, and the (?)
  help sheets.
- `platform/`: the operating system behind one interface: `windows/` (NCrypt
  TPM keys, Windows Hello, DPAPI, WTS lock, ACLs, registry, Media
  Foundation camera), `linux/` (TPM2 via tpm2-tss, Secret Service, polkit,
  logind, V4L2 camera), `dev/` (software keys, for macOS and the tests), and
  `PlatformCheck` (a diagnostic for real machines).

Compiled in place, not copied: the protocol engine, with the password and
code imports (`../android/vault/src/main/java/com/vulti/engine/`) and the UniFFI
bindings (`../bindings/kotlin`). The browser's native-messaging host is the
Rust `crates/vulti-relay`.

`packaging/linux/` holds the polkit policy, the `.desktop` entry (also the
`otpauth://` handler), the icon, the reminder's systemd user timer, and the
`postinst` / `postrm` that the .deb and the .rpm run (`repack.sh` adds them
to jpackage's packages; `test-packages.sh` installs and removes both in
CI). `packaging/windows/vulti.ico` is the Windows icon, made from the Linux
one by `make-ico.sh`.

## Build

```sh
. scripts/env.sh                 # from the repo root
scripts/build-desktop.sh         # core + relay: this Mac, Linux x64/arm64, Windows x64 (cargo-zigbuild)
cd desktop
VULTI_DEV=1 ./gradlew run           # the app on this Mac (data in ~/Library/Application Support/Vulti-Desktop)
# Windows / Linux cloud VMs: the same flag picks DevPlatform (software keys, unlock without Hello / polkit).
# Windows data: %LOCALAPPDATA%\Vulti-Desktop-dev. Never set VULTI_DEV on an installed release.
```

`scripts/build-desktop.sh --host-only` builds only this Mac's parts. The
library and `bindings/kotlin` must come from the same build of `vulti-ffi`;
after changing it, run `scripts/build-bindings.sh` first.

Installers are built on their own OS (jpackage does not cross-package):
`./gradlew packageMsi packageExe` on Windows, `./gradlew packageDeb packageRpm` on
Linux. `.github/workflows/desktop.yml` does this for Windows x64, Linux x64
and Linux arm64, after the Rust tests, the desktop tests and the Android
engine test.

### Building the remote agent

The [remote agent](../docs/REMOTE-AGENT.md) uses the native core in `native/`.
Build the native libraries for the target host first as in the `agent` job
in [desktop CI](../.github/workflows/desktop.yml). Use a full JDK 17 with
`jlink` and `jmods` on the build machine. From `desktop/` run

```sh
./gradlew agentDist
./gradlew agentTar
```

`build/vulti-agent/` contains the launchers in `bin/`, jars in `lib/`, and a
headless Java image with its notices in `runtime/`. The launchers use that
image by default. `JAVA` overrides the executable and `JAVA_OPTS` passes JVM
options. No Java installation is needed on the destination machine.

`agentTar` writes `build/dist/vulti-agent-<os>-<arch>.tar.gz` for the build
host. CI builds Linux and macOS on x64 and arm64, plus Windows x64. It
extracts each tarball and runs `packaging/agent/check-runtime.py` against the
unpacked `vulti-agent/` folder to test status and MCP startup without Java on
`PATH`. Check the module list in `agentImage` when adding JVM dependencies.

### Desktop installation paths

| | Windows | Linux |
|---|---|---|
| Installs to | `%LOCALAPPDATA%\Programs\Vulti` (per user) | `/opt/vulti` |
| Data | `%LOCALAPPDATA%\Vulti` | `$XDG_DATA_HOME/vulti` |
| Shared between accounts | `C:\Users\Public\Vulti` | `/var/lib/vulti/shared` |
| Browser socket | `%LOCALAPPDATA%\Vulti\browser.sock` | `$XDG_RUNTIME_DIR/vulti/browser.sock` |

## Test

```sh
cd desktop
./gradlew test                      # all tests, on macOS with the dev platform
```

- **Loopback tests**: the real desktop core against in-process Android
  engine devices: setup (two and three devices) with the decoy and the
  key check, unlock both ways, live sync with files, the
  inbox, Get and its rate limit, a wrong name opening the decoy, rename,
  Add device in every role, import, auto-lock, sharing with a phone and
  with another account through a folder with simulated owners, generate
  password, locked edit, automatic sync and the daily reminder; and
  `vulti-agent` joining with a share code, then Get, Add and Edit through
  its MCP tools, its saves reaching the owner (RemoteAgentTest).
- **Browser bridge**: over a real Unix socket, with the real relay (Chrome
  and Firefox arguments).
- **Store and platform**: atomic writes, modes and the automatic-sync files;
  QR codes and preferences; the OS-independent parts
  of the Windows and Linux layers; the camera pixel formats.
- **UI**: flows (search, the decoy pill, the masked name, Delete asking
  first, and others) and a screenshot test that renders every screen (the
  scanner with a camera frame included) light and dark to `build/screens/`.

CI runs these tests on Windows and Linux (x64, arm64) with the development
platform; the Windows and Linux layers are only constructed there. Their
native calls (TPM keys, Windows Hello, DPAPI, Secret Service, polkit,
logind, the cameras) are not covered by any automated test.
`PLATFORM-TESTING.md` is the step-by-step checklist for them on a real
Windows machine and real Linux machines.

## Platform notes

**Automatic sync and the reminder.** As on the Mac (docs/APP-PROTOCOL.md
"Automatic sync"): while its vault is unlocked the computer is an
automatic-sync host (`_vulti._tcp`, TXT `auto=1`), window shown or not;
while it has a main vault or a membership it is a guest. The daily reminder
(a locked save more than 12 hours old, at 10:00, once a day; a Settings
switch on this computer only) is checked at launch and every minute while
the app runs, and shown as a desktop notification: on Linux through
`org.freedesktop.Notifications` (else the tray), on Windows as a tray
message (a toast on Windows 10 and 11). On Linux the package also installs
a systemd user timer that runs `Vulti --remind` at 10:00 when the app is
not running; on Windows a reminder missed at 10:00 comes when the app next
starts that day.

**Camera.** Scan uses Media Foundation on Windows and V4L2 on Linux (YUYV
or MJPEG). With no usable camera it takes a picture or the clipboard. In
development `VULTI_DEV_CAMERA=<picture>` gives a stand-in camera showing
that picture.

**Browsers.** The host is registered for Chrome, Edge, Brave, Chromium and
Firefox. `scripts/build-extension.sh` writes the Chromium and Firefox builds
of `extension/` to `target/extension/` (Firefox add-on id
`vulti@vulti.app`). Not supported: Snap and Flatpak Firefox, and on Linux a
Firefox whose profile is only in `~/.config/mozilla` (registering needs
`~/.mozilla`, which would switch it to a new profile); Settings lists these
as "Not supported". Flatpak Chromium browsers need a `flatpak override` the
user runs (docs/SPEC.md 8.5).
