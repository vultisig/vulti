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
`otpauth://` handler), the icon, and the `postinst` / `postrm` the .deb runs.

## Build

```sh
. scripts/env.sh                 # from the repo root
scripts/build-desktop.sh         # core + relay: this Mac, Linux x64/arm64, Windows x64 (zig)
cd desktop
gradle test                      # 86 tests, on macOS with the dev platform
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

## Tests

`gradle test` runs:

- **Loopback tests.** The real desktop core against two in-process Android
  engine phones over loopback: setup with the decoy, unlock both ways, live
  sync with files, the inbox, Get and its rate limit, a wrong name opening the
  decoy, rename, Add device in all three roles, import, auto-lock, sharing
  with a phone and with another account through a folder with simulated
  owners, generate password, locked edit.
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

- Camera scanning. A desktop joins someone's sharing through the shared
  folder, or by a picture or the clipboard holding the code. A 2FA key is
  typed or pasted as an `otpauth://` link.
- The RPM's post-install script (the .deb has it): on RPM systems the polkit
  policy, `/var/lib/vulti/shared` and the menu entry need setting up by hand.
- A Windows `.ico` for the installer.
- Firefox (the extension is Chromium-only).
