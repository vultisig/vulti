# Vulti for Windows and Linux

The Mac's role on a PC: device 1, setup host, always the host of an unlock,
the browser extension's host, and sharing with other accounts on the same
computer (`docs/SPEC.md` 8.6, `docs/APP-PROTOCOL.md`, `docs/APP-UI.md`).
Kotlin with Compose Multiplatform Desktop (Material 3). macOS runs it too,
for development only.

## Layout

`src/main/kotlin/com/vulti/desktop/`:

| Folder | What |
|---|---|
| `Main.kt` | The window, the menu bar (File, Vault, Help) with Ctrl+F/N/L/, as accelerators, Esc, the system theme, the single-instance raise |
| `core/` | Everything that is not drawing: `DesktopModel` (the state machine) with `UiState` (every screen as state, the actions, the UI strings), the store on disk, mDNS, the setup and rename hosts (the engine does the rest), the browser bridge, the shared folder between accounts, password import, QR codes, the single-instance guard |
| `ui/` | The Compose screens, drawn from `UiState` only, and the (?) help sheets with their drawings (ported from Android's `Help.kt`) |
| `platform/` | The OS behind `Platform.kt`: `windows/` (NCrypt TPM keys, Windows Hello, DPAPI, WTS lock, ACLs, registry), `linux/` (TPM2 via tpm2-tss, Secret Service, polkit, logind, uid owners), `dev/` (software keys, for macOS and the tests), `PlatformCheck.kt` (a diagnostic for real machines) |

Compiled in place, not copied: the protocol engine
(`../android/vault/src/main/java/com/vulti/engine/`) and the UniFFI bindings
(`../bindings/kotlin`). The browser's native-messaging host is the Rust
`crates/vulti-relay`.

`packaging/linux/` holds the polkit policy, the `.desktop` entry (also the
`otpauth://` handler), the icon, and the `postinst` / `postrm` that the .deb and the .rpm run
(`packaging/linux/repack.sh` adds them to jpackage's packages after the
build; `test-packages.sh` installs and removes both in CI).
`packaging/windows/vulti.ico` is the Windows icon (16 to 256), made from
`packaging/linux/vulti.png` by `packaging/windows/make-ico.sh`.

## Build

```sh
. scripts/env.sh                 # from the repo root
scripts/build-desktop.sh         # core + relay: this Mac, Linux x64/arm64, Windows x64 (zig)
cd desktop
gradle test                      # all tests, on macOS with the dev platform
VULTI_DEV=1 gradle run           # the app on this Mac (data in ~/Library/Application Support/Vulti-Desktop)
```

`scripts/build-desktop.sh --host-only` builds only this Mac's parts. The
library and `bindings/kotlin` must come from the same build of `vulti-ffi`;
after changing it, run `scripts/build-bindings.sh` first.

Installers are built on their own OS (jpackage does not cross-package):
`gradle packageMsi packageExe` on Windows, `gradle packageDeb packageRpm` on
Linux. `.github/workflows/desktop.yml` does this for Windows x64, Linux x64
and Linux arm64, and runs the tests there.

| | Windows | Linux |
|---|---|---|
| Installs to | `%LOCALAPPDATA%\Programs\Vulti` (per user) | `/opt/vulti` |
| Data | `%LOCALAPPDATA%\Vulti` | `$XDG_DATA_HOME/vulti` |
| Shared between accounts | `C:\Users\Public\Vulti` | `/var/lib/vulti/shared` |
| Browser socket | `%LOCALAPPDATA%\Vulti\browser.sock` | `$XDG_RUNTIME_DIR/vulti/browser.sock` |

## Automatic sync and the reminder

As the Mac (`docs/APP-PROTOCOL.md` "Automatic sync (no QR)"): while its vault
is unlocked the PC is an automatic-sync host (`_vulti._tcp`, TXT `auto=1`,
`core/Mdns.kt`), window shown or not; while it has a main vault or a
membership it is a guest. The engine's `AutoSync` does the protocol;
`DesktopModel` starts it with the app, pauses it during every QR session,
and shows its links like the unlock's.

The daily reminder (`core/Reminder.kt`: a locked save more than 12 hours old
at 10:00, once a day, gone when the inbox empties; Settings switch on this
computer only) is checked at launch and every minute while the app runs, and
shown through `Platform.showReminder`: Linux `org.freedesktop.Notifications`
over D-Bus (else the tray), Windows and the default an AWT tray icon's
message (a toast on Windows 10 and 11). On Linux the package also installs a
systemd user timer (`packaging/linux/vulti-remind.timer`, 10:00) that runs
`Vulti --remind` when the app is not running. Windows has no scheduler entry:
a reminder missed at 10:00 comes when the app next starts that day.

## Camera and browsers

Scan uses the camera: Media Foundation on Windows (`windows/MfCamera.kt`),
V4L2 on Linux (`linux/V4l2Camera.kt`, YUYV or MJPEG). With no usable camera
it offers a picture or the clipboard. In development
`VULTI_DEV_CAMERA=<picture>` gives a stand-in camera showing that picture.

The browser host is registered for Chrome, Edge, Brave, Chromium and
Firefox. `scripts/build-extension.sh` writes the Chromium and Firefox builds
of `extension/` to `target/extension/` (Firefox add-on id `vulti@vulti.app`).

## Tests

`gradle test` runs:

- **Loopback tests.** The real desktop core against two in-process Android
  engine phones over loopback: setup with the decoy, unlock both ways, live
  sync with files, the inbox, Get and its rate limit, a wrong name opening the
  decoy, rename, Add device in all three roles, import, auto-lock, sharing
  with a phone and with another account through a folder with simulated
  owners, generate password, locked edit, automatic sync (the PC as host
  for a locked phone and a member, as a locked guest, in its decoy vault,
  QR unlocks beside it) and the daily reminder.
- **Browser bridge tests.** Over a real Unix socket, with the real relay.
- **Store tests.** Atomic writes and modes.
- **Platform tests.** The OS-independent parts of the Windows and Linux layers.
- **UI tests.** Search, the decoy pill, the masked name, Delete asking first,
  and others, plus a screenshot test that renders every screen light and
  dark to `build/screens/`.

None of the Windows or Linux native code has run on those systems yet.
`PLATFORM-TESTING.md` is the step-by-step checklist for a real Windows 11
machine and a real Ubuntu or Fedora machine.

## Not built yet

- Snap and Flatpak Firefox, and on Linux a Firefox whose profile is only in
  `~/.config/mozilla` (registering needs `~/.mozilla`, which would switch it
  to a new profile). Settings lists these as "Not supported".
