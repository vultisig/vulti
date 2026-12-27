#!/usr/bin/env python3
"""Takes the raw Android captures for the Play listing (docs/store/assets/play/raw)
from the real app, a debug build, on an emulator it starts and stops itself.
panels/render.mjs then makes the listing pictures from them.

    python3 scripts/shots/android-shots.py && node scripts/shots/panels/render.mjs   (from the repo root)

It sets up a one-device demo vault ("atlas", alex@morgan.example) by pressing
what a person would, with the logins of patch.py, so both sets show the same
made-up vault. The emulator (AVD $VULTI_SHOTS_AVD, default vulti-store: a Pixel 9,
1080 x 2424) runs read-only, so nothing it does is kept. Only that emulator is
ever used, by its serial: a real phone may be plugged in.

Build first: scripts/build-android.sh, scripts/build-vulti-net.sh android, then
./gradlew :vault:assembleDebug in android/. When a screen's words change, a step
stops with what it looked for and what is on the screen.
"""
import html
import os
import re
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
RAW = ROOT / "docs/store/assets/play/raw"
APK = ROOT / "android/vault/build/outputs/apk/debug/vault-debug.apk"
SDK = Path(os.environ.get("ANDROID_HOME", "/opt/homebrew/share/android-commandlinetools"))
AVD = os.environ.get("VULTI_SHOTS_AVD", "vulti-store")
PORT = 5590
ADB = [str(SDK / "platform-tools/adb"), "-s", f"emulator-{PORT}"]
APP = "org.vulti.app"
PIN = "1234"  # the emulator's own screen lock
PASS = "maple-harbor-lantern"
FILES = {"lease.pdf": 240_000, "passport-scan.pdf": 240_000, "recovery-codes.txt": 4_200,
         "tax-return-2025.pdf": 96_000, "travel-insurance.pdf": 480_000}


def adb(*a, **k):
    return subprocess.run(ADB + list(a), capture_output=True, **k).stdout


def sh(cmd):
    return adb("shell", cmd).decode(errors="replace")


def nodes():
    """What is on the screen, from its accessibility tree."""
    x = ""
    for _ in range(5):
        sh("uiautomator dump /sdcard/shots-ui.xml >/dev/null 2>&1")
        x = sh("cat /sdcard/shots-ui.xml")
        if "<hierarchy" in x:
            break
    out = []
    for m in re.finditer(r"<node ([^>]*?)/?>", x):
        a = {k: html.unescape(v) for k, v in re.findall(r'([\w-]+)="([^"]*)"', m[1])}
        box = [int(n) for n in re.findall(r"\d+", a["bounds"])]
        out.append((a.get("text", ""), a.get("content-desc", ""), box))
    return out


def find(want, start=False, nth=0, wait=30):
    end = time.time() + wait
    while True:
        seen = nodes()
        hit = [b for t, d, b in seen if any((v.startswith(want) if start else v == want) for v in (t, d))]
        if len(hit) > nth:
            return hit[nth]
        # A slow computer: Android asks whether to wait for one of its own parts.
        stuck = [b for t, _, b in seen if t == "Wait"]
        if stuck and any("isn't responding" in t for t, _, _ in seen):
            sh(f"input tap {(stuck[0][0] + stuck[0][2]) // 2} {(stuck[0][1] + stuck[0][3]) // 2}")
            time.sleep(2)
        if time.time() > end:
            words = [t or d for t, d, _ in seen if t or d]
            sys.exit(f"no {want!r} on the screen, which shows: {words}")


def tap(want, **k):
    x1, y1, x2, y2 = find(want, **k)
    sh(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")


def tap_if(want, wait=3):
    if any(want in (t, d) for t, d, _ in nodes()) or wait > 0 and (time.sleep(1) or tap_if(want, wait - 1)):
        tap(want)
        return True
    return False


def photos(count):
    """Waits until the photo picker's list holds exactly these many."""
    end = time.time() + 60
    while (n := sh("content query --uri content://media/external/images/media --projection _id").count("_id=")) != count:
        if time.time() > end:
            sys.exit(f"{n} photos on the emulator, not {count}")
        time.sleep(1)


def type_in(field, text):
    tap(field)
    time.sleep(0.5)
    sh(f"input text {text}")


def hide_keyboard():
    """Back closes the keyboard, or the app when there is none."""
    time.sleep(0.7)
    if "mInputShown=true" in sh("dumpsys input_method"):
        sh("input keyevent 4")


def approve():
    """The app's own check, answered with the emulator's PIN."""
    find("PIN area")
    sh(f"input text {PIN}; input keyevent 66")
    time.sleep(1.5)


def turned(dark):
    """Whether the screen has finished turning light or dark: its background, at the left edge."""
    raw = adb("exec-out", "screencap")
    at = 16 + 4 * (1200 * int.from_bytes(raw[:4], "little") + 6)
    lum = sum(raw[at:at + 3]) / 3
    return lum < 30 if dark else lum > 245


def snap(name):
    for mode, night in (("light", "no"), ("dark", "yes")):
        sh(f"cmd uimode night {night}")
        time.sleep(2.5)
        end = time.time() + 30
        while not turned(mode == "dark"):
            if time.time() > end:
                sys.exit(f"the screen did not turn {mode} for {name}")
            time.sleep(1)
        png = adb("exec-out", "screencap", "-p")
        if not png.startswith(b"\x89PNG"):
            sys.exit(f"no picture of {name}")
        (RAW / f"{name}-{mode}.png").write_bytes(png)
    sh("cmd uimode night no")
    time.sleep(2)
    print("shot", name, flush=True)


def demo_csv():
    """patch.py's logins, as the CSV Apple Passwords exports."""
    src = (ROOT / "scripts/shots/patch.py").read_text()
    rows = ["Title,URL,Username,Password,Notes,OTPAuth"]
    for site, user, pw, rest in re.findall(r'EntryList\.new\(site: "(.*?)", username: "(.*?)", password: "(.*?)"(.*)', src):
        t = re.search(r'totp\("(.*?)"\)', rest)
        issuer = t and t[1].replace(" ", "%20")
        rows.append(f"{site},https://{site}/,{user},{pw},," + (f"otpauth://totp/{issuer}:alex?secret=JBSWY3DPEHPK3PXP&issuer={issuer}" if t else ""))
    if len(rows) < 10:
        sys.exit("patch.py's demo logins are not where this script looks")
    return "\r\n".join(rows) + "\r\n", len(rows) - 1


def boot():
    if f"emulator-{PORT}" in subprocess.run([ADB[0], "devices"], capture_output=True, text=True).stdout:
        sys.exit(f"emulator-{PORT} is already running: close it first")
    p = subprocess.Popen([str(SDK / "emulator/emulator"), "-avd", AVD, "-port", str(PORT), "-read-only", "-no-snapshot",
                          "-no-window", "-no-audio", "-no-boot-anim"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    end = time.time() + 120
    while sh("getprop sys.boot_completed").strip() != "1":
        if time.time() > end or p.poll() is not None:
            p.terminate()
            sys.exit(f"the emulator {AVD} did not start")
        time.sleep(1)
    return p


def prepare(tmp):
    sh(f"locksettings clear --old {PIN}; locksettings set-pin {PIN}; svc power stayon true; input keyevent 82")
    end = time.time() + 60
    # Its files are there once unlocked, a moment before the lock screen goes.
    while "Download" not in sh("ls /sdcard 2>/dev/null") or "isKeyguardShowing=true" in sh("dumpsys window"):
        if time.time() > end:
            sys.exit("the emulator did not unlock")
        if any("PIN area" in (t, d) for t, d, _ in nodes()):
            sh(f"input text {PIN}; input keyevent 66")
        else:
            sh("input keyevent 82")
        time.sleep(2)
    sh("rm -rf /sdcard/Download/* /sdcard/Pictures/*")
    csv, count = demo_csv()
    (tmp / "logins.csv").write_text(csv, newline="")
    for name, size in FILES.items():
        # The text file shows a preview, so it holds text.
        pdf = name.endswith("pdf")
        (tmp / name).write_bytes(b"%PDF-1.4 sample".ljust(size, b"\0") if pdf else (b"sample code\n" * size)[:size])
    for f in tmp.iterdir():
        adb("push", str(f), "/sdcard/Download/")
    sh("content call --method scan_volume --uri content://media --arg external_primary")
    photos(0)
    sh(f"pm uninstall {APP}")
    if b"Success" not in adb("install", str(APK)):
        sys.exit("the app did not install")
    for c in ("enter", "clock -e hhmm 0941", "battery -e level 100 -e plugged false", "network -e wifi show -e level 4 -e fully true",
              "network -e mobile hide", "notifications -e visible false"):
        sh("settings put global sysui_demo_allowed 1")
        sh(f"am broadcast -a com.android.systemui.demo -e command {c}")
    return count


def help_read():
    """Marks every help sheet as read, so no (?) is left on the screens."""
    src = (ROOT / "android/vault/src/main/java/com/vulti/app/ui/Help.kt").read_text()
    topics = re.findall(r"^    (\w+)\(shown\(", src, re.M)
    if not topics:
        sys.exit("Help.kt's topics are not where this script looks")
    xml = "".join(f'<boolean name="{k}.{t}" value="true" />' for t in topics for k in ("done", "seen"))
    adb("shell", f"run-as {APP} sh -c 'mkdir -p shared_prefs && cat > shared_prefs/help.xml'", input=f"<map>{xml}</map>".encode())
    if "done." not in sh(f"run-as {APP} cat shared_prefs/help.xml"):
        sys.exit("the help sheets were not marked as read")


def setup():
    help_read()
    sh(f"am start -n {APP}/com.vulti.app.MainActivity")
    tap("Unlock")
    type_in("Vault name", "atlas")
    sh("input keyevent 66")
    approve()
    tap("This device, a picture key", start=True)
    type_in("Vault name again", "atlas")
    hide_keyboard()
    tap("Create vault")
    approve()
    type_in("Passphrase", PASS)
    hide_keyboard()
    type_in("Repeat passphrase", PASS)
    hide_keyboard()
    tap("Make code")
    tap("Save image")
    time.sleep(1.5)
    tap("Next")
    find("Or pick one")
    snap("keypick")
    tap("Mountain lake picture 1")
    tap("Save image", wait=90)  # hiding the key takes a while
    time.sleep(2.5)
    tap("Check both")
    # The newest photo is the picture key, the one before it the code.
    photos(2)
    tap("Choose image")
    tap("Photo taken", start=True, nth=1)
    type_in("Passphrase", PASS)
    hide_keyboard()
    tap("Check")
    find("Check your picture key")
    tap("Choose image")
    tap("Photo taken", start=True, nth=0)
    find("Back up your vault", wait=90)
    tap("Not now")
    find("Add a second device")
    tap("Not now")


def fill(count):
    tap("Add")
    tap("Import Passwords…")
    tap("logins.csv")
    find(f"{count} logins")
    tap("Import")
    approve()
    find(f"Imported {count} logins")
    tap("Done")
    tap("Not now")  # the backup reminder
    tap("Files")
    for name in FILES:
        tap("Add")
        tap("File")
        tap(name)
        tap("Save")
        # The app may check it is you before it keeps the file, then opens it.
        end = time.time() + 40
        while not any(t == "Edit" for t, _, _ in nodes()):
            if any("PIN area" in (t, d) for t, d, _ in nodes()):
                approve()
            if time.time() > end:
                sys.exit(f"{name} was not kept; on the screen: {[t or d for t, d, _ in nodes() if t or d]}")
            time.sleep(0.5)
        tap("Back")


def main():
    if not APK.exists():
        sys.exit(f"no {APK.relative_to(ROOT)}: build it first (this file's header)")
    RAW.mkdir(parents=True, exist_ok=True)
    emulator = boot()
    try:
        with tempfile.TemporaryDirectory() as t:
            count = prepare(Path(t))
        setup()
        fill(count)
        snap("files")
        tap("Passwords")
        tap("Password health")
        find("Reused (2)")
        snap("health")
        tap("Back")
        type_in("Search", "github")
        tap("alexmorgan")
        find("One-time code")
        snap("detail")
        tap("Back")
        if tap_if("Clear search"):
            hide_keyboard()
        find("airbnb.com")
        snap("list")
        tap("Lock")
        type_in("Site, App or File", "amazon")
        tap("Get")
        approve()
        find("family@morgan.example")
        hide_keyboard()
        snap("get")
    finally:
        adb("emu", "kill")
        emulator.wait(30)
    print("done:", RAW.relative_to(ROOT))


if __name__ == "__main__":
    main()
