# Platform testing on real Windows and Linux machines

The OS layer (`src/main/kotlin/com/vulti/desktop/platform/windows` and
`.../linux`) was written on a Mac. Its pure parts (encodings, templates,
manifests, SDDL, policy file) have unit tests that run anywhere
(`./gradlew test`); **none of the native calls have run yet**. This is the
checklist for running them on real hardware. Do every step in order and
note any result that differs from the expected one.

## The diagnostic

Besides the app itself, the steps use `PlatformCheck`, which exercises the
platform the way the app does and prints one line per check (it prints
fingerprints, never keys or secrets):

```text
# from a build tree (any OS; JDK 17):
./gradlew -q compileKotlin
java -cp "build/classes/kotlin/main;<runtime classpath>" com.vulti.desktop.platform.PlatformCheck [--shared] [--browser <relay path>] [--watch]
# from an installed app:
#   Windows: "<install dir>\runtime\bin\java.exe" -cp "<install dir>\app\*" com.vulti.desktop.platform.PlatformCheck
#   Linux:   /opt/vulti/lib/runtime/bin/java -cp '/opt/vulti/lib/app/*' com.vulti.desktop.platform.PlatformCheck
```

It uses the account's real device and identity keys (creating them if
needed). To start over on a machine: Windows, delete
`%LOCALAPPDATA%\Vulti\secrets` and run `certutil -csp "Microsoft Platform Crypto Provider" -key -user`
to list / `certutil -csp "Microsoft Platform Crypto Provider" -delkey -user "Vulti device key v1"`
(same for `Vulti identity key v1`, and with `-csp "Microsoft Software Key Storage Provider"`);
Linux, delete `~/.local/share/vulti` and the "Vulti" items in the keyring
(Seahorse / KWalletManager, or `secret-tool clear app vulti`).

Expected lines common to every run:

| Line | Expected |
|---|---|
| `secrets round trip` | `ok` |
| `identity key` | `<8 hex> signature verifies` |
| `ecdh before approval` | `refused (expected)` |
| `authorize without check` | `refused (expected)` |
| `userCheck.verify` (approve the dialog) | `true; ecdh matches software; refused after revoke` |
| `userCheck.verify (cancel)` (cancel the dialog) | `false (expected false)` |
| `owner of a new file` | the same number as `account uid=` |

---

## Windows 11 (and once on Windows 10 22H2), x64

### W1. Machine with a TPM 2.0 and Windows Hello (PIN) set up

1. `tpm.msc` shows "The TPM is ready for use", specification version 2.0.
2. Run `PlatformCheck`.
   - `dataDir` = `C:\Users\<you>\AppData\Local\Vulti`; `sharedDir` = `C:\Users\Public\Vulti`; `browserSocket` = `...\Vulti\browser.sock`.
   - `device key` = `<8 hex> protection=TPM`.
   - `userCheck.available` = `true`.
   - At `userCheck.verify` the Windows Hello dialog appears **in front of the
     console window** (or the Vulti window, in the app) and shows the text
     "Vulti platform check". Approve with PIN / face / finger: line as in the table.
   - Second dialog: press Cancel: `false (expected false)`.
3. Run `PlatformCheck` again: the `device key` and `identity key` fingerprints are the same as in step 2 (the keys persist).
4. `certutil -csp "Microsoft Platform Crypto Provider" -key -user` lists `Vulti device key v1` and `Vulti identity key v1`.
5. Try to export: `certutil -csp "Microsoft Platform Crypto Provider" -user -exportPFX ...` or any tool; the keys must not be exportable.
6. In the app: Settings shows "TPM". Get a login from the browser: one Hello prompt per Get; the dialog names the site.
7. Copy a password in the app, then press Win+V: the copied password does **not** appear in clipboard history (and is not synced, if cloud clipboard is on). Copying a username (not secret) does appear.

### W2. The software fallback (no usable TPM)

Either a VM without a vTPM, or set `VULTI_NO_TPM=1` in the environment on a fresh account / after deleting `%LOCALAPPDATA%\Vulti\secrets`.

1. `PlatformCheck`: `device key` = `<8 hex> protection=Software (system keyring)`; every other line as in the table.
2. `certutil -csp "Microsoft Software Key Storage Provider" -key -user` lists both Vulti keys.
3. After the software key exists, remove `VULTI_NO_TPM`: the next run **keeps** the software key (same fingerprint, still "Software"): a key is never replaced by one from another provider while it opens.

### W3. Windows Hello not set up

On an account with only a password (Settings > Accounts > Sign-in options: no PIN, no face, no fingerprint):

1. `userCheck.available` = `false`.
2. `userCheck.verify` returns `false (not verified)` at once or after a Windows message "Windows Hello isn't set up"; no crash.
3. In the app: the UI tells the user to set up a Windows Hello PIN (app side; check it does).
4. Set up a PIN; within 10 s `available` turns `true` (the result is cached for 10 s).
5. Cloud-agent Windows Server VMs have no Hello. Launch the build-tree app with `VULTI_DEV=1` (exact value): PlatformFactory picks DevPlatform, unlock answers yes, data in `%LOCALAPPDATA%\Vulti-Desktop-dev`. Without that flag, and in every release build, Hello is still required.

### W4. Session lock

1. Run `PlatformCheck --watch`.
2. Win+L: one `lock event` line (WTS_SESSION_LOCK). Unlock: nothing.
3. Switch user (Start > account picture > another account) and come back: a `lock event` (WTS_CONSOLE_DISCONNECT).
4. Sleep (Start > Power > Sleep) and wake: a `lock event` (PBT_APMSUSPEND) before the machine sleeps. On a Modern Standby laptop, closing the lid also gives one.
5. Remote Desktop into the account and disconnect: a `lock event`.
6. Sign out with the app running: a `lock event` before it exits.
7. In the app: after each of these, the vault is locked and a Get asks for Hello again.

### W5. Shared folder (two local accounts, A and B, both standard users)

1. As A: `PlatformCheck --shared`: `wrote C:\Users\Public\Vulti\check-<ridA>\card.json owner=<ridA>`.
2. `icacls C:\Users\Public\Vulti` shows a protected DACL: SYSTEM (F), Administrators (F), A (F), CREATOR OWNER (OI)(CI)(IO)(F), BUILTIN\Users with (RD,WD,AD,REA,X,RA) or equivalent ("special") on the folder only, and BUILTIN\Users (OI)(CI)(IO)(R). **No** (DC) / (D) / (F) / (M) for Users.
3. `icacls C:\Users\Public\Vulti\check-<ridA>\card.json`: SYSTEM (F), Administrators (F), A (F), Users (R). Inheritance disabled.
4. As B: `type C:\Users\Public\Vulti\check-<ridA>\card.json` works; `del` it, `ren` it, `echo x > card.json` (overwrite), and replacing it with `move /y` all fail with "Access is denied".
5. As B: `PlatformCheck --shared` succeeds (B can create its own folder in the root).
6. As B: `mklink C:\Users\Public\Vulti\link.json C:\Users\Public\Vulti\check-<ridA>\card.json` (needs Developer Mode) then, in the app or a debugger, `ownerOf(link.json)` is B's RID, not A's (the link itself, not its target).
7. Delete rights follow the protocol (A = the vault owner, B = a member). Create the folders as the app does (or with `PlatformCheck --shared` plus the app's sharing flow):
   - As A: create `inbox\<mark>` and `shares\<ridB>` (A is their creator). As B: write `inbox\<mark>\save1.bin` and `shares\<ridB>\<mark>.seen`.
   - As A: `del inbox\<mark>\save1.bin` and `del shares\<ridB>\<mark>.seen` succeed; then `rmdir shares\<ridB>` (after removing A's own package) succeeds.
   - As B: deleting A's package `shares\<ridB>\<mark>.bin` fails (Access is denied); B can delete its own `save1.bin` / `.seen`.
   - `people\`: whichever account created it (say A) **cannot** `del people\<ridB>.json` (B's card); B can delete its own card. Same for B's folders directly in the root, `shares\` and `inbox\`: A cannot remove them.
   - `icacls inbox\<mark>` shows A with (F); `icacls people` shows its creator with special rights (no (DC), no (F)).
   - Known limit: if a second owner account C shares with B, `shares\<ridB>\` was created by A, so C cannot delete B's `.seen` for C's vault (C still deletes its own package and writes `.removed`).
8. `account name=` shows the account's full name if one is set (Computer Management > Users), else the account name.
9. Domain-joined PC only: a domain account and a local account see each other's files as untrusted (`ownerOf` null). This is the documented limitation.

### W6. Browser registration

1. `PlatformCheck --browser "C:\path\to\vulti-relay.exe"`: lists `Chrome=..., Edge=..., Brave=..., Chromium=...` with `installed` matching what is installed (a browser counts once it has been started, which creates its User Data folder).
2. `%LOCALAPPDATA%\Vulti\com.vulti.host.json` exists, is valid JSON, `path` is the relay path (backslashes escaped), `allowed_origins` is exactly `["chrome-extension://lpoabbcehnneneflmhfkmfahdhieedgm/", "chrome-extension://cdjidhmjomifpbpcpkfaafcplpjeffge/"]`.
3. `reg query "HKCU\Software\Google\Chrome\NativeMessagingHosts\com.vulti.host" /ve` (and the Edge, Brave, Chromium keys) gives that manifest path.
4. With the extension installed in Chrome and Edge: the popup reaches the app (status ok).
5. Firefox (started once, so `%APPDATA%\Mozilla\Firefox` exists): listed as `Firefox=installed`. `%LOCALAPPDATA%\Vulti\com.vulti.host.firefox.json` has `allowed_extensions` exactly `["vulti@vulti.app"]` and no `allowed_origins`; `reg query "HKCU\Software\Mozilla\NativeMessagingHosts\com.vulti.host" /ve` gives that file's path.
6. Firefox: `scripts/build-extension.sh`, then about:debugging > This Firefox > Load Temporary Add-on > `target/extension/firefox/manifest.json`. The popup reaches the app; Fill and Save work; after the popup closes, the app keeps running (the relay breaks away from Firefox's job object). Firefox from the Microsoft Store (MSIX): record whether it finds the HKCU key.

### W7. Data directory and install directory

`perUserInstall = true` makes the MSI install to `%LOCALAPPDATA%\Vulti` too (check where it actually installs). If the program and the data share that folder: upgrade the app (install a newer MSI), then uninstall it, and check that `secrets\`, `com.vulti.host.json` and the keys survive the upgrade, and what the uninstall leaves behind.

### W8. open()

1. In the app, open a site link: the default browser opens it.
2. An attachment saved as `x.pdf`: opens in the PDF viewer. One saved as `x.exe`, `x.bat`, `x.lnk` or `x.url`: nothing happens (refused).

### W9. Camera (Media Foundation, `MfCamera.kt`)

Once with a built-in webcam and once with a USB (UVC) webcam; once on a machine with none.

1. `PlatformCheck --camera-qr --camera-snapshot C:\Temp\vulti-frame.png` (the camera steps run by default; `--no-camera` skips them):
   - `camera open`: `<camera name> 640x480 in <ms> ms` (another size is fine if the camera has no 640x480; under about 3 s).
   - `camera frames (3 s)`: 30 to 90 frames, the size above, `mean luma` well above 0 in a lit room (0 means black frames).
   - `camera QR (30 s)`: hold any QR code (a phone showing one) up to it: `read <n> characters`.
   - `C:\Temp\vulti-frame.png` shows the room the right way up, not mirrored vertically, with natural colours (red is red: a swapped B/R order would show blue). Delete it afterwards.
   - `camera close from another thread`: `closed in <ms> ms; reader returned` (under about 500 ms).
   - `camera reopen`: `ok, a frame ...`. The camera light goes off when the check ends.
2. Settings > Privacy & security > Camera > "Let desktop apps access your camera" off: `camera open` says `none (access denied (Settings > Privacy ...))`. In the app, Scan shows only "Open picture…" and "Paste". Switch it back on.
3. The camera in use by another app (the Camera app recording): `none (the camera is in use by another app)` or it opens (some drivers share); either way nothing hangs.
4. No camera (or disabled in Device Manager): `none (no camera)`.
5. In the app: Scan shows the live preview within a second or two (a spinner first is fine); holding up a phone's unlock code reads it, the preview disappears and the camera light goes off at once. Cancel on Scan also turns the light off. Unplug a USB camera while on Scan: the screen falls back to "Open picture…" / "Paste", no error dialog.
6. Windows N without the Media Feature Pack (if one is at hand): `none (Media Foundation is missing ...)`.

### W10. Automatic sync and the daily reminder

With a phone of the vault (or a member's phone) on the same Wi-Fi, the Vulti app open on it.

1. Unlock on the PC, then lock the phone and add a login there while locked. Within a few seconds the login is in the PC's list and the phone's Get finds logins added on the PC since. No prompt, no sound, no notification on either. Windows Defender Firewall: the first time, Windows may ask to allow Vulti on private networks; allowed, it works; on a public network profile it does not (report what you see).
2. Settings, the phone's row says "Synced just now". A member's phone: Settings > Shared with shows "Up to date · Last connected just now", and the phone shows "Updated <time>".
3. Lock the PC, unlock the phone: a login saved while locked on the PC reaches the phone; Get on the PC finds the phone's new login (one Windows Hello prompt, the Get's own).
4. Reminder: with a locked save on the PC waiting (PC locked, no phone around), set the clock to the next day at 09:59 (or wait), then 10:00: within a minute a notification "1 password saved on this computer hasn't synced yet. ..." appears (a tray icon's toast, attributed to Vulti or Java). Clicking it brings the window to the front. Unlocking with a phone removes the tray icon. Settings, "Remind me about unsynced passwords" off: nothing at 10:00. Quit Vulti before 10:00 and start it after: the reminder comes at start (once that day).

### W11. Vault flows with a phone

With an iPhone or Android phone on the same Wi-Fi.

1. Two-device setup hosted on the PC (Unlock, a new name, "Create vault", Two devices): the phone scans, then the PC shows "Save your emergency key". Make a Picture key, Save image to a folder, then Check key with Choose image (and once by dropping the PNG on the window): "Emergency key checked". The phone unlocks with the PC afterwards.
2. Setup hosted on the phone: Scan on the PC's locked home reads the phone's code with the camera (and once with "Open picture…" from a screenshot of it), asks "Add vault <name>?" with one Hello prompt, and ends on the locked home.
3. Rename vault on the PC in a three-device vault: both other devices scan; the new name unlocks on all three.

---

## Linux: Ubuntu 24.04 (GNOME, Wayland) and Fedora 41 (GNOME) and Fedora KDE / Kubuntu (Plasma 6), x86_64; once on aarch64 (e.g. a Raspberry Pi 5 or an ARM VM, glibc >= 2.28)

Install the .deb / .rpm first. Check postinst:

### L0. Package

1. `ls -ld /var/lib/vulti/shared`: `drwxrwxrwt root root`.
2. `/usr/share/polkit-1/actions/org.vulti.desktop.policy` exists; `pkaction --action-id org.vulti.desktop.verify --verbose` shows `implicit active: auth_self`, `implicit any: no`, `implicit inactive: no`.
3. `/usr/share/applications/vulti.desktop` exists; `xdg-mime query default x-scheme-handler/otpauth` gives `vulti.desktop` (if no other app claimed it); `/usr/share/icons/hicolor/512x512/apps/vulti.png` exists and the app menu shows the icon.
4. `xdg-open 'otpauth://totp/Test:ann?secret=JBSWY3DPEHPK3PXP&issuer=Test'` starts Vulti with the setup link (the app must handle the `%u` argument).
5. `apt remove` / `dnf remove`: the policy, desktop entry and icon are gone; `/var/lib/vulti/shared` stays. `apt purge` removes it.

If the policy file is missing, postinst says so: the build must ship `packaging/linux/*` inside the app image (see postinst's comment).

### L1. TPM accessible

1. `ls -l /dev/tpmrm0`: usually `crw-rw---- tss tss`. Add the account: `sudo usermod -aG tss $USER`, log out and in, `id` shows `tss`.
2. `ldconfig -p | grep -E 'libtss2-(esys|tctildr|mu)\.so\.0'` shows all three (Ubuntu: `libtss2-esys-3.0.2-0t64`, `libtss2-tctildr0t64`, `libtss2-mu-4.0.1-0t64`; Fedora: `tpm2-tss`).
3. `PlatformCheck`:
   - `dataDir` = `~/.local/share/vulti` (mode `drwx------`); `sharedDir` = `/var/lib/vulti/shared`; `browserSocket` = `/run/user/<uid>/vulti/browser.sock` (folder `drwx------`).
   - `device key` = `<8 hex> protection=TPM`. This line also proves the TPM self-tests passed (one ZGen compared with java.security, one signature verified); if they failed it would say Software or unavailable.
   - other lines as in the table.
4. Run again: same fingerprints (the child keys load from their stored blobs under the recreated primary).
5. `tpm2_getcap handles-transient` (tpm2-tools) after the check exits: no handles left over.
6. Copy the blobs to another machine (the SecretStore item `tpm.device.v1`): unusable there (expected; not easily testable, skip unless you have two TPMs).

### L2. No TPM access, keyring present

Remove the account from `tss` (or use a VM without a vTPM), on a fresh account / after deleting `~/.local/share/vulti` and the keyring items:

1. `PlatformCheck`: `device key` = `<8 hex> protection=Software (system keyring)`.
2. Seahorse (GNOME, "Passwords and Keys") or KWalletManager (KDE) shows items labelled "Vulti" with attributes `app=vulti` and `name=<32 hex>` (no readable names).
3. `~/.local/share/vulti/secrets.backend` contains `secret-service`; `~/.local/share/vulti/secrets/` is empty or absent (secrets are in the keyring).
4. Give TPM access back: the next run **keeps** the keyring keys (same fingerprints; `keys.kind` is recorded).
5. Lock the keyring (Seahorse: right-click Login > Lock), run again: GNOME asks for the keyring password; after unlocking, the check passes.
6. KDE Plasma 6: same, with KWallet's Secret Service enabled (System Settings > KWallet; on Plasma < 5.97 the Secret Service API is missing and this falls to L3).

### L3. Neither TPM nor keyring

E.g. a minimal window manager session with no gnome-keyring / KWallet, account not in `tss`:

1. `PlatformCheck`: `device key` = `unavailable: Vulti needs a TPM or a system keyring (GNOME Keyring, KWallet)`; `identity key` fails with the same message; `secrets round trip` = `ok` (files 0600 under `~/.local/share/vulti/secrets`, `secrets.backend` = `files`).
2. The app shows that sentence and does not crash.
3. With `VULTI_DEV=1` the app runs on DevPlatform instead (PlatformFactory); LinuxPlatform's own `SOFTWARE_FILE` branch is only reached when it is constructed directly with `VULTI_DEV=1`.
4. Start gnome-keyring later (`gnome-keyring-daemon --start --components=secrets`): since `secrets.backend` = `files`, secrets stay in files (no silent switch); the device key now uses the keyring (`keys.kind` was never recorded).

### L4. User check (polkit)

1. GNOME and KDE: `userCheck.available` = `true`. The dialog at `userCheck.verify` is the desktop's polkit dialog asking for **your own** password (not an administrator's, even if you are in `sudo`/`wheel`), with the text "Vulti needs to confirm it is you. The Vulti window shows what you are approving." (polkit does not let the app put the reason in the dialog.) With a fingerprint reader enrolled (fprintd), it offers the fingerprint.
2. Approve: line as in the table. A second check right after asks again (no retained authorization).
3. Cancel: `false (expected false)`. A wrong password three times: `false`.
4. Over SSH (`ssh localhost`, same account) run `PlatformCheck`: `userCheck.available` = `false`, `verify` = `false` at once (allow_any = no; no agent for that session).
5. A session without an agent (e.g. plain Openbox / sway with none started): `available` = `false`; `verify` returns `false` within a second (pkcheck exit 2), no hang. Start an agent (`/usr/libexec/polkit-gnome-authentication-agent-1 &` or `lxpolkit &`): `available` = `true`, verify works.
6. Policy not installed (run from a build tree without the package): `available` = `false`, `verify` = `false`.
7. **Launched from the GNOME app menu** (not a terminal): GNOME starts apps in a systemd user scope outside the login session, and polkit must then map the process to the user's graphical session to apply `allow_active`. Check the dialog still appears and approving works. If it is refused at once instead (`verify` false with no dialog), polkit on that distribution does not do this mapping and the subject must change (Polkit.kt); report the polkit version (`pkcheck --version`).

### L4b. Clipboard

1. Copy a password in the app and paste it in a text editor: the text is right. `wl-paste --list-types` (Wayland) or `xclip -selection clipboard -o -t TARGETS` (X11) lists `x-kde-passwordManagerHint`.
2. KDE: the password does not show in Klipper's history. After 60 s, and when Vulti quits sooner, the clipboard no longer holds it.

### L5. Session lock

1. `PlatformCheck --watch`.
2. GNOME: Super+L: a `lock event` (LockedHint -> true and org.gnome.ScreenSaver ActiveChanged; several lines are fine). `loginctl lock-session`: a `lock event` (Session.Lock).
3. KDE: Meta+L: a `lock event` (LockedHint / org.freedesktop.ScreenSaver ActiveChanged).
4. `systemctl suspend`: a `lock event` before suspend (PrepareForSleep(true)), nothing on resume.
5. Switch user (GDM / SDDM "Switch User"), come back: a `lock event` (Active -> false).
6. Launched from the app menu under GNOME (where apps run outside the login session's scope, `XDG_SESSION_ID` unset): the events above still arrive (session found through logind's `auto` session).
7. In the app: after each, the vault is locked.

### L6. Shared folder (two accounts A and B)

1. As A: `PlatformCheck --shared`: `/var/lib/vulti/shared/check-<uidA>` is `drwxrwxrwx A`, `card.json` is `-rw-r--r-- A`.
2. As B: can read `card.json`; cannot write it (`echo x > card.json`: Permission denied). B **can** delete or rename it (0777 folder, as the protocol specifies, same as the Mac); the protocol relies on ownership, so a replaced file owned by B is ignored by A's app.
3. As B: `ln -s /etc/passwd /var/lib/vulti/shared/check-<uidA>/x.json`: `ownerOf` gives B's uid (the link, not the target).
4. `account name=`: the GECOS full name if set (`chfn -f "Ann Smith"`), else the login name; also for an LDAP / systemd-homed account (getpwuid_r through NSS).

### L7. Browser registration

1. Start Chrome, Chromium, Brave and Edge once each (so their config folders exist).
2. `PlatformCheck --browser /opt/vulti/lib/app/vulti-relay` (or wherever the relay is): `Chrome=installed, Chromium=installed, Brave=installed, Edge=installed`; uninstalled ones `absent`, and no manifest folder is created for them.
3. `~/.config/google-chrome/NativeMessagingHosts/com.vulti.host.json` (and the others) as in W6 step 2 (`path` is the relay).
4. Flatpak Chrome (`flatpak install flathub com.google.Chrome`, started once): reported as `Chrome (Flatpak)=installed`; `~/.var/app/com.google.Chrome/config/google-chrome/NativeMessagingHosts/com.vulti.host.json` points at `~/.var/app/com.google.Chrome/data/vulti/vulti-relay` (mode 0700, a `flatpak-spawn --host` wrapper). Without `flatpak override --user --talk-name=org.freedesktop.Flatpak com.google.Chrome` the extension reports the host as failing; with it, it works. (That override lets the browser run any host command; it is the user's choice, document it in the user help.)
5. Snap Chromium (Ubuntu): not registered (expected; strict confinement cannot run host programs).
6. With the extension in native Chrome: the popup reaches the app.
7. Firefox from the distribution or mozilla.org, started once (`~/.mozilla/firefox` exists): `Firefox=installed`; `~/.mozilla/native-messaging-hosts/com.vulti.host.json` has `allowed_extensions` `["vulti@vulti.app"]` and `path` the relay. Load `target/extension/firefox` as a temporary add-on (about:debugging): the popup reaches the app, Fill and Save work.
8. Firefox 147+ with a new profile in the XDG layout (`~/.config/mozilla/firefox`, no `~/.mozilla`): `Firefox` shows "Not supported" in Settings and `~/.mozilla` is not created (creating it would make Firefox use a new profile there).
9. Snap Firefox (Ubuntu default, `~/snap/firefox` exists) and Flatpak Firefox (`~/.var/app/org.mozilla.firefox`): listed as `Firefox (Snap)` / `Firefox (Flatpak)`, "Not supported" in Settings, nothing written for them. Optional: record whether the Snap reaches the app through the WebExtensions portal when native Firefox's manifest is present.

### L8. open()

As W8, with `xdg-open`: links and PDFs open; `.sh`, `.desktop`, `.AppImage` files are refused.

### L9. Camera (V4L2, `V4l2Camera.kt`)

On x86_64 with a built-in or USB (UVC) webcam, and once on aarch64 (a USB webcam on a Raspberry Pi 5 or ARM machine: this checks the struct layouts on that architecture). `v4l2-ctl --list-devices` and `v4l2-ctl -d /dev/video0 --list-formats-ext` (package `v4l-utils`) show what the camera offers.

1. `PlatformCheck --camera-qr --camera-snapshot /tmp/vulti-frame.png`: the same lines as W9 step 1, with `camera open` reading `V4L2 /dev/videoN "<card>" 640x480 YUYV` (or `MJPG`). Look at the PNG (right way up, natural colours: a YUV mix-up shows green or purple casts), then delete it.
2. A camera that offers only MJPEG at 640x480 (many USB cameras offer YUYV only at low frame rates and MJPEG above): force it by testing one that lists no YUYV, or note which format was chosen. MJPEG frames must decode (frames counted, not all empty).
3. The account not in the `video` group, on a distribution where that matters (`ls -l /dev/video0` shows `crw-rw---- root video`; most desktops grant access through logind ACLs instead): `none (permission denied on /dev/video0 (is the account in the video group?))`.
4. The camera busy (`ffplay /dev/video0` or Cheese running): `none (/dev/video0 is in use by another app)`; nothing hangs.
5. No camera: `none (no camera (/dev/video*))`.
6. A laptop with an IR camera as well (Windows Hello type): the colour camera is chosen, not the IR one (GREY only, skipped).
7. In the app: as W9 step 5. Also inside the Flatpak/sandbox if one is built (a sandbox without `--device=all` sees no /dev/video*: `none (no camera ...)`).

### L10. Automatic sync and the daily reminder

1. As W10 steps 1 to 3. With firewalld or ufw on, mDNS (5353/udp) and Vulti's ports must be open on the home zone; report what was needed.
2. `systemctl --user list-timers vulti-remind.timer` (after a new login following the install): next run at 10:00.
3. As W10 step 4, the notification from GNOME Shell / Plasma (D-Bus), named Vulti with its icon; clicking it opens Vulti. Unlocking removes it.
4. Vulti not running at 10:00: the timer starts `Vulti --remind`, the notification appears; clicking it starts Vulti; `pgrep -f -- --remind` shows it gone after the click or a dismiss. With Vulti running, `/opt/vulti/bin/Vulti --remind` shows no window and no second Vulti.

### L11. Vault flows with a phone

As W11, with polkit instead of Windows Hello.

---

## What to report back

For each step: pass / fail, and for a failure the exact `PlatformCheck` line (it contains only a call name and a status code, e.g. `NCryptImportKey(peer) failed: 0x80090029`). The most likely first failures, in order:

1. Windows: the PCP refusing `NCryptImportKey` of the peer public key or `BCRYPT_KDF_RAW_SECRET` (then `device key` says Software on a TPM machine). The fallback keeps the app working; the fix would be in `WindowsKeys.kt`.
2. Windows: the Hello dialog not appearing in front of the window (HWND route).
3. Linux: a tpm2-tss struct larger than assumed or an ESAPI signature mismatch (`TpmKeys.kt`); shows as `protection=Software (system keyring)` on a TPM machine with `tss` access.
4. Linux: dbus-java signal classes not matching (no `lock event` lines on GNOME / KDE).
5. The reminder: D-Bus `Notify` signature mismatches (no notification on Linux, the tray tried instead), or the tray toast not shown on Windows 11 (`LinuxNotifications.kt`, `TrayReminder.kt`).
