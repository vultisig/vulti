#!/usr/bin/env python3
"""Checks of an installed Vulti on a throwaway computer: an update from an
earlier version with a vault in it, and an AI agent's password change in real
browsers. It makes a vault in the account's own Vulti folder, and stops if
one is there.

  check.py make   --app OLD --driver old/driver.jar --work DIR
      (then install the new version over the old one)
  check.py update --app NEW --driver new/driver.jar --old-app COPY --old-driver old/driver.jar --work DIR [--launcher PATH]
  check.py clean  --work DIR
  check.py agent  --app NEW --driver new/driver.jar --work DIR --browser PATH [--browser PATH ...] [--headless]

--app is the folder with the installed app's jars (/opt/vulti/lib/app,
%LOCALAPPDATA%/ProgramsVulti/app). --old-app is a copy of the old one, taken
before the update: the vault's second device stays on the old version, its
third is on the new one, as when a person updates one device at a time.

`make` leaves a vault of three devices with logins, a code, a card and a file;
one login that no other device has; and one saved while locked, still waiting.
`update` starts the new version on it and checks all of that, both ways of
sync, and a login fetched by the installed vulti-relay as a browser does. Then
again from the old data each time: with the move into homes/0 cut after each
name, cut inside `slots`, killed for real while it runs, and (Windows) with a
file held open so that the move fails; and once through the app itself. From
26.7 on the old version has moved already, so only the update and the app
itself are tried.

`clean` removes the vault that `make` made. `agent` makes one of its own, then agent.mjs changes a login's password through the
installed relay and Vulti's own extension, in each browser.
"""
import argparse
import json
import os
import shutil
import struct
import subprocess
import sys
import tempfile
import threading
import time
import traceback
from pathlib import Path

WINDOWS = sys.platform == "win32"
VAULT = "update-check"
TOTP = "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP"
# HomeNames.PER_HOME (Homes.kt), in the order the app moves them.
PER_HOME = ["slots", "no-vault", "blobs", "main.vault", "quick.bin", "quick-decoy.bin", "quick-memo.bin", "inbox", "inbox-done.txt",
            "inbox.log", "activity.bin", "activity-peers.json", "uses.bin", "locked-recent.bin", "main.roster", "main.log", "peers.json",
            "owner-keys.json", "device.bin", "member", "member.json", "passkeys.json", "app-links.bin"]


def data_dir():
    if WINDOWS:
        return Path(os.environ["LOCALAPPDATA"], "Vulti")
    return Path(os.environ.get("XDG_DATA_HOME") or Path.home() / ".local/share", "vulti")


class Failed(Exception):
    pass


def check(ok, what):
    if not ok:
        raise Failed(what)


def wait(what, get, seconds=40):
    """The first true answer of get()."""
    end = time.time() + seconds
    while True:
        got = get()
        if got:
            return got
        if time.time() > end:
            raise Failed(f"timed out: {what}")
        time.sleep(0.05)


class Device:
    """A running Vulti (src/Device.kt)."""

    def __init__(self, app, driver, kind, data, name, net, *more):
        self.name = name
        cp = os.pathsep.join([str(driver), str(Path(app, "*"))])
        # Its errors go to our own log: they hold no secret, by the app's own rule.
        self.p = subprocess.Popen(
            ["java", f"-Dcompose.application.resources.dir={Path(app, 'resources')}", "-Djava.awt.headless=true", "-Duser.language=en",
             # Java 17 on Windows would speak the console's code page.
             "-Dfile.encoding=UTF-8", "-Dsun.stdout.encoding=UTF-8",
             "-cp", cp, "DeviceKt", kind, str(data), name, str(net), *more],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, encoding="utf-8")

    def __call__(self, do, **args):
        try:
            self.p.stdin.write(json.dumps({"do": do, **args}) + "\n")
            self.p.stdin.flush()
            for line in self.p.stdout:
                if line.startswith("="):
                    a = json.loads(line[1:])
                    check(a["ok"], f"{self.name}: {do}: {a.get('error')}")
                    return a.get("value")
        except OSError:
            pass
        raise Failed(f"{self.name}: stopped at {do} (exit {self.p.wait(10)})")

    def until(self, what, ok, seconds=40):
        def look():
            s = self("state")
            return s if ok(s) else None
        try:
            return wait(what, look, seconds)
        except Failed as e:
            s = {k: v for k, v in self("state").items() if k != "qr"}
            raise Failed(f"{self.name}: {e}; it shows {s}") from None

    def home(self):
        return self.until("the locked home", lambda s: s["screen"] == "Home")

    def list(self):
        return self.until("the vault's list", lambda s: s["unlocked"] and s["ready"] and s["screen"] in ("VaultList", "Detail"))

    def entries(self):
        return {e["id"]: e for e in self("entries")}

    def site(self, host):
        return next((e for e in self("entries") if e["host"] == host and not e["deleted"]), None)

    def save(self, site, password, **more):
        self("save", site=site, username="me", password=password, **more)
        wait(f"{site} saved", lambda: self.site(site))

    def quit(self):
        try:
            self("quit")
            self.p.wait(20)
        finally:
            self.kill()

    def kill(self):
        self.p.kill()
        self.p.wait()


class Bench:
    """The devices of one run, all stopped at its end."""

    def __init__(self, work):
        self.net = Path(tempfile.mkdtemp(dir=work, prefix="net-"))
        self.devices = []

    def start(self, app, driver, kind, data, name, *more):
        d = Device(app, driver, kind, data, name, self.net, *more)
        self.devices.append(d)
        return d

    def __enter__(self):
        return self

    def __exit__(self, *_):
        for d in self.devices:
            d.kill()
        shutil.rmtree(self.net, ignore_errors=True)


def scan(d, qr):
    d("startScan")
    d.until("the scanner", lambda s: s["screen"] == "Scan")
    d("scanned", qr=qr)


def code(d, last=None):
    return d.until("a code", lambda s: s["qr"] and s["qr"] != last)["qr"]


def unlock(host, guest):
    """`host` shows the code and `guest` scans it. Both end unlocked and linked."""
    host("startUnlock")
    host.until("the vault name", lambda s: s["screen"] == "VaultName")
    host("unlock", name=VAULT)
    scan(guest, code(host))
    for d in (host, guest):
        d.list()
        d.until("the link", lambda s: s["linkedTo"])


def new_vault(b, o, *more):
    """A vault of three devices: this computer's, unlocked, and two more, which the software platform keeps in the work folder."""
    data = data_dir()
    check(not data.exists(), f"{data} is there already. This check is for a throwaway computer; nothing was changed.")
    data.mkdir(parents=True)
    main = b.start(o.app, o.driver, "real", data, "Main", *more)
    two = b.start(o.app, o.driver, "dev", o.work / "second", "Second")
    three = b.start(o.app, o.driver, "dev", o.work / "third", "Third")
    for d in b.devices:
        print(f"{d.name}: keys in {d.home()['keys']}")
    main("startUnlock")
    main("unlock", name=VAULT)
    main.until("no vault yet", lambda s: s["screen"] == "NoVault")
    main("create", name=VAULT)
    first = code(main)
    scan(two, first)
    scan(three, code(main, first))
    for d in b.devices:
        d.list()
    return main, two, three


def lock(*devices):
    for d in devices:
        d("lock")
    for d in devices:
        d.home()


def same(a, b):
    """The entries, by id, without what a sync or a Get may add."""
    drop = ("updatedAt",)
    return {i: {k: v for k, v in e.items() if k not in drop} for i, e in a.items()} == \
        {i: {k: v for k, v in e.items() if k not in drop} for i, e in b.items()}


def browser_socket():
    run = None if WINDOWS else os.environ.get("XDG_RUNTIME_DIR")
    return (Path(run, "vulti") if run else data_dir()) / "browser.sock"


def relay_query(app, host):
    """What a browser gets from the installed relay: the first login for `host`."""
    # The locked home shows a moment before the app listens, and a relay that finds no app starts one.
    wait("the app listens for browsers", lambda: os.path.lexists(browser_socket()), 10)
    exe = Path(app, "resources", "vulti-relay.exe" if WINDOWS else "vulti-relay")
    p = subprocess.Popen([str(exe)], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    timer = threading.Timer(40, p.kill)
    timer.start()
    try:
        body = json.dumps({"type": "query", "host": host}).encode()
        p.stdin.write(struct.pack("=I", len(body)) + body)
        p.stdin.flush()
        head = p.stdout.read(4)
        check(len(head) == 4, "the relay closed without an answer")
        a = json.loads(p.stdout.read(struct.unpack("=I", head)[0]))
    finally:
        timer.cancel()
        p.kill()
        p.wait()
    check(a.get("ok") and a.get("credentials"), f"the relay found no login: {a.get('error')}")
    return a["credentials"][0]


# ------------------------------------------------------------------ the old version makes the vault

def make(o):
    data = data_dir()
    o.work.mkdir(parents=True, exist_ok=True)
    with Bench(o.work) as b:
        main, two, three = new_vault(b, o)
        lock(three)

        main.save("bank-check.test", "bank-pass-1", notes="two\nlines", totp=TOTP)
        main.save("mail-check.test", "mail-pass-1")
        main("item", kind="card", title="Test card", fields={"cardholder": "A Tester", "number": "4242424242424242", "expiry": "12/30", "cvv": "123"}, notes="")
        wait("the card saved", lambda: any(e["item"] for e in main("entries")))
        picture = o.work / "file.bin"
        picture.write_bytes(bytes(i * 7 % 256 for i in range(200_000)))
        main("pick", file=str(picture))
        main.until("the file form", lambda s: s["screen"] == "AddFile")
        main("saveFile", label="Test file")
        wait("the file saved", lambda: any(e["file"] for e in main("entries")))
        main("setInDecoy", id=main.site("mail-check.test")["id"])
        lock(main, two)

        # Every device gets all of it.
        for other in (two, three):
            unlock(main, other)
            blob = next(e["file"]["blob"] for e in main("entries") if e["file"])
            wait(f"{other.name} has it all", lambda: same(other.entries(), main.entries()) and blob in other("state")["held"])
            lock(main, other)

        # Only this computer has this one: a sync could not put it back.
        unlock(main, two)
        lock(two)
        main.until("the link gone", lambda s: not s["linkedTo"])
        main.save("only-here-check.test", "only-here-1")
        entries = main.entries()
        lock(main)
        # (Not through its relay: 26.6 for Linux packs that without its execute bit.)
        main("get", site="bank-check.test")
        main.until("a locked Get", lambda s: s["found"] and s["found"][0]["password"] == "bank-pass-1")
        main("home")
        main("openAddLocked", site="waiting-check.test")
        main.until("the locked Add", lambda s: s["screen"] == "AddLocked")
        main("saveLocked", site="waiting-check.test", username="me", password="waiting-1")
        main.home()
        for d in b.devices:
            d.quit()

    store = data / "store"
    # From 26.7 on the storage is in homes/0 already, and the update moves nothing.
    homes = (store / "homes").exists()
    kept = store / "homes" / "0" if homes else store
    names = [n for n in PER_HOME if (kept / n).exists()]
    unknown = [p.name for p in kept.iterdir() if p.name not in PER_HOME and p.name != "tailcat.json"]
    print(f"the old version left {names}, and {unknown or 'nothing else'}")
    shutil.copytree(data, o.work / "main", ignore=shutil.ignore_patterns("*.sock"))
    (o.work / "made.json").write_text(json.dumps({"entries": entries, "names": names, "homes": homes}))
    print("made")


# ------------------------------------------------------------------ the new version opens it

class Update:
    def __init__(self, o):
        self.o = o
        self.made = json.loads((o.work / "made.json").read_text())
        self.data = data_dir()
        self.store = self.data / "store"
        self.home = self.store / "homes" / "0"
        self.run = None

    def restore(self):
        """The three devices as the old version left them."""
        self.run = Path(tempfile.mkdtemp(dir=self.o.work, prefix="run-"))
        for n in ("second", "third"):
            shutil.copytree(self.o.work / n, self.run / n)
        remove(self.data)
        browser_socket().unlink(missing_ok=True)
        shutil.copytree(self.o.work / "main", self.data)

    def start(self, b):
        return b.start(self.o.app, self.o.driver, "real", self.data, "Main")

    def moved(self):
        check((self.store / "homes" / "moved").exists(), "the move is not marked as done")
        left = [n for n in PER_HOME if (self.store / n).exists()]
        check(not left, f"left at the root: {left}")
        gone = [n for n in self.made["names"] if not (self.home / n).exists()]
        check(not gone, f"not in homes/0: {gone}")

    def whole(self, sync=False):
        """Starts the new version and checks that everything the old one had is there."""
        with Bench(self.o.work) as b:
            main = self.start(b)
            check(main.home()["hasMain"], "the new version says there is no vault")
            self.moved()
            # Before any other device can help: the locked home, through the installed relay.
            # (Its code needs two devices, SPEC.md 6.23: the answer says so.)
            got = relay_query(self.o.app, "bank-check.test")
            check(got["username"] == "me" and got["password"] == "bank-pass-1" and got.get("codeElsewhere"), "a locked Get gave another login")
            check(relay_query(self.o.app, "waiting-check.test")["password"] == "waiting-1", "the login saved while locked is not found")
            main("home")

            two = b.start(self.o.old_app, self.o.old_driver, "dev", self.run / "second", "Second")
            two.home()
            unlock(main, two)
            wait("the login saved while locked joins the vault", lambda: main.site("waiting-check.test"))
            after = main.entries()
            for i, e in self.made["entries"].items():
                check(i in after, f"lost: {e['host'] or 'an item'}")
                check(same({i: e}, {i: after[i]}), f"changed: {e['host'] or 'an item'}: {[k for k in e if e[k] != after[i].get(k)]}")
            f = next(e for e in after.values() if e["file"])
            out = self.run / "out.bin"
            main("exportFile", id=f["id"], file=str(out))
            want = (self.o.work / "file.bin").read_bytes()
            wait("the file comes out as it went in", lambda: out.exists() and out.read_bytes() == want)
            if sync:
                self.sync(b, main, two)
                for d in b.devices:
                    d.quit()

    def sync(self, b, main, two):
        """The old version's device, then the new version's, both ways."""
        for other, n in ((two, "second"), (None, "third")):
            if other is None:
                lock(main, two)
                other = b.start(self.o.app, self.o.driver, "dev", self.run / "third", "Third")
                other.home()
                # The other way round: the updated computer scans.
                unlock(other, main)
            wait(f"{n} has this computer's logins", lambda: other.site("only-here-check.test") and other.site("waiting-check.test"))
            main.save(f"to-{n}-check.test", "to-1")
            other.save(f"from-{n}-check.test", "from-1")
            wait(f"{n} gets a new login", lambda: other.site(f"to-{n}-check.test"))
            wait(f"a new login comes from {n}", lambda: main.site(f"from-{n}-check.test"))
            check(relay_query(self.o.app, f"from-{n}-check.test")["password"] == "from-1", "a synced login does not fill")
        lock(main, other)

    # -------- a move that did not run to its end

    def cut(self, k):
        """As if the computer stopped after the first k names had moved. Every rename is whole, so these are all the places between names."""
        self.home.mkdir(parents=True)
        for n in self.made["names"][:k]:
            os.rename(self.store / n, self.home / n)

    def cut_inside(self, name):
        """The state of a folder merged child by child: some there, some here."""
        (self.home / name).mkdir(parents=True)
        for f in sorted((self.store / name).iterdir())[::2]:
            os.rename(f, self.home / name / f.name)

    def killed(self, at):
        """The new version, killed as soon as it has moved `at` names. Returns how many it had moved by then."""
        begun = self.home / self.made["names"][at - 1] if at else self.home
        with Bench(self.o.work) as b:
            main = self.start(b)
            end = time.time() + 40
            while not begun.exists() and time.time() < end:
                pass
            main.kill()
        check(self.home.exists(), "the new version did not begin the move")
        done = (self.store / "homes" / "moved").exists()
        return len(self.made["names"]) if done else sum((self.home / n).exists() for n in self.made["names"])

    def held(self):
        """Windows: a file of the old store held open by another program, so its folder cannot move."""
        file = next(p for p in (self.store / "slots").iterdir())
        with open(file, "rb"), Bench(self.o.work) as b:
            main = self.start(b)
            s = main.home()
            check(not (self.store / "homes" / "moved").exists(), "a move that failed is marked as done")
            check(file.exists(), "the held file is gone")
            # It must not offer to start over on top of the vault.
            main("startUnlock")
            main("unlock", name=VAULT)
            time.sleep(2)
            check(main("state")["screen"] != "NoVault", "it offers to create a vault while the old one is unread")
            print(f"    (while it is held the app shows {s['screen']})")
            main.kill()

    def launched(self):
        """The app itself, as a person starts it."""
        p = subprocess.Popen([str(self.o.launcher)])
        try:
            wait("the app moves the storage", lambda: (self.store / "homes" / "moved").exists(), 60)
            time.sleep(5)
            check(p.poll() is None, f"the app stopped (exit {p.returncode})")
        finally:
            if WINDOWS:
                # The launcher starts a child of its own: both go, found by the pid started here.
                subprocess.run(["taskkill", "/F", "/T", "/PID", str(p.pid)], stdout=subprocess.DEVNULL)
            else:
                p.kill()
            p.wait()


def remove(path):
    """Deletes a folder. Windows keeps a stopped program's files for a moment, so more than one try."""
    def gone():
        shutil.rmtree(path, ignore_errors=True)
        return not path.exists()
    wait(f"{path} removed", gone, 20)


def clean(o):
    check((o.work / "made.json").exists(), f"nothing in {o.work} says that this check made the vault here; nothing was removed")
    remove(data_dir())


def update(o):
    u = Update(o)
    n = len(u.made["names"])
    cases = [("the update", None, True)]
    moves = not u.made["homes"]
    if moves:
        cases += [(f"the move cut after {k} of {n} names", lambda k=k: u.cut(k), False) for k in range(n + 1)]
        cases += [(f"the move cut inside {d}", lambda d=d: u.cut_inside(d), False) for d in ("slots", "inbox") if d in u.made["names"]]
        cases += [(f"the new version killed once {k} names moved", lambda k=k: print(f"    (killed after {u.killed(k)} of {n} names)"), False)
                  for k in range(0, n, 2)]
    if WINDOWS and moves:
        cases += [("a file held open", u.held, False)]
    if o.launcher:
        cases += [("the app itself", u.launched, False)]
    cases = [c for c in cases if not o.only or any(t in c[0] for t in o.only)]
    failed = 0
    for name, before, sync in cases:
        t = time.time()
        try:
            u.restore()
            if before:
                before()
            u.whole(sync)
            print(f"ok    {name} ({time.time() - t:.0f} s)")
        except Exception as e:
            failed += 1
            print(f"FAIL  {name}: {e}")
            if not isinstance(e, Failed):
                traceback.print_exc(file=sys.stdout)
        sys.stdout.flush()
    print(f"{len(cases) - failed} of {len(cases)} passed")
    return failed


# ------------------------------------------------------------------ an agent changes a password in real browsers

def agent(o):
    o.work.mkdir(parents=True, exist_ok=True)
    if not WINDOWS:
        # On Linux the app registers with the browsers whose settings folder is there.
        for n in ("google-chrome", "chromium", "BraveSoftware/Brave-Browser"):
            Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config", n).mkdir(parents=True, exist_ok=True)
    with Bench(o.work) as b:
        main, _, _ = new_vault(b, o, "browsers")
        # The fake site's account (flows/sites/catalog.mjs), as agent.mjs says it.
        run = subprocess.Popen(
            ["node", str(Path(__file__).with_name("agent.mjs")), str(Path(o.app, "resources", "vulti-relay.exe" if WINDOWS else "vulti-relay")),
             *(["--headless"] if o.headless else []), *map(str, o.browser)], stdin=subprocess.PIPE, stdout=subprocess.PIPE, encoding="utf-8")
        timer = threading.Timer(300, run.kill)
        timer.start()
        passwords, done = [], 0
        try:
            for line in run.stdout:
                word, _, rest = line.strip().partition(" ")
                if word == "LOGIN":
                    login = json.loads(rest)
                    main("save", site=login["site"], username=login["username"], password=login["password"], notes="", totp="")
                    wait("the login saved", lambda: main.site(login["site"]))
                    passwords.append(login["password"])
                    run.stdin.write("saved\n")
                    run.stdin.flush()
                elif word == "ASKED":
                    ask = main.until("the access sheet", lambda s: s["agentAsk"])["agentAsk"]
                    main("answerAgent", ids=[x["id"] for x in ask])
                elif word == "CHANGED":
                    # The site took this password (agent.mjs read it from the site, not from Vulti).
                    now = json.loads(rest)["password"]
                    e = wait("Vulti keeps the new password", lambda: next((x for x in main("entries") if x["host"] == login["site"] and x["password"] == now), None), 10)
                    check(now not in passwords, "the password did not change")
                    check(passwords[-1] in [h["password"] for h in e["passwordHistory"]], "the old password is not in the login's history")
                    passwords.append(now)
                    done += 1
                    run.stdin.write("checked\n")
                    run.stdin.flush()
                else:
                    print(line, end="", flush=True)
            check(run.wait() == 0 and done == len(o.browser), f"{done} of {len(o.browser)} browsers changed the password")
        finally:
            timer.cancel()
            run.kill()
            run.wait()
    print(f"{done} of {len(o.browser)} browsers changed the password")


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("what", choices=["make", "update", "clean", "agent"])
    p.add_argument("--app", type=Path)
    p.add_argument("--driver", type=Path)
    p.add_argument("--work", type=Path, required=True)
    p.add_argument("--old-app", type=Path)
    p.add_argument("--old-driver", type=Path)
    p.add_argument("--launcher", type=Path)
    p.add_argument("--only", action="append", default=[], help="update: only the cases with this in their name (more than one may be given)")
    p.add_argument("--browser", type=Path, action="append", default=[])
    p.add_argument("--headless", action="store_true")
    o = p.parse_args()
    for k in ("app", "driver", "work", "old_app", "old_driver"):
        if getattr(o, k):
            setattr(o, k, getattr(o, k).resolve())
    if o.what != "clean" and not (o.app and o.driver):
        p.error(f"{o.what} needs --app and --driver")
    if o.what != "update":
        try:
            {"make": make, "clean": clean, "agent": agent}[o.what](o)
        except Failed as e:
            sys.exit(f"FAIL  {e}")
    else:
        if not (o.old_app and o.old_driver):
            p.error("update needs --old-app and --old-driver")
        sys.exit(1 if update(o) else 0)


main()
