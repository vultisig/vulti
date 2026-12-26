#!/usr/bin/env python3
"""Checks that everything a release touches agrees with it. docs/RELEASE-CHECK.md
has the whole check; this is the part a script can do.

    scripts/release-check.py before v26.7    the source, before tagging (CI runs it on the tag)
    scripts/release-check.py after v26.7     what is live, once the release and the site are out

Prints only what is wrong (✗) or could not be reached (?), one line each, and
exits 1 if anything is wrong.
"""
import json
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from html.parser import HTMLParser
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
REPO = "vultisig/vulti"
SITE = "https://vulti.org/"
APP_ID = "org.vulti.app"
ASSETS = [f"vulti-agent-{t}.tar.gz" for t in ("linux-x64", "linux-arm64", "macos-arm64", "macos-x64", "windows-x64")] + \
    [f"vulti-linux-{a}.{k}" for a in ("x64", "arm64") for k in ("deb", "rpm")] + ["vulti-windows-x64.msi", "vulti-windows-x64.exe"]

# What the apps ask the system for, and the words both copies of the privacy
# policy explain it with. One that is not here fails, so a new permission
# cannot ship before the policy says why.
PERMISSIONS = {
    "INTERNET": None, "ACCESS_NETWORK_STATE": None,  # not asked of the user; "What leaves your device" covers them
    "CAMERA": "camera", "USE_BIOMETRIC": "fingerprint", "POST_NOTIFICATIONS": "notifications",
    "RECEIVE_BOOT_COMPLETED": "start at boot",
    "BLUETOOTH_ADVERTISE": "bluetooth", "BLUETOOTH_CONNECT": "bluetooth", "BLUETOOTH_SCAN": "bluetooth",
    "NSCameraUsageDescription": "camera", "NSFaceIDUsageDescription": "face id",
    "NSLocalNetworkUsageDescription": "local network", "NSPhotoLibraryAddUsageDescription": "photos",
    "NSBluetoothAlwaysUsageDescription": "bluetooth", "NSNearbyInteractionUsageDescription": "nearby",
}

problems, unseen = [], []


def bad(what):
    problems.append(what)


def read(path):
    return (ROOT / path).read_text(encoding="utf-8")


def expect(path, pattern, want, what):
    found = re.findall(pattern, read(path), re.M)
    if not found:
        bad(f"{path}: no {what} found")
    for f in found:
        if f != want:
            bad(f"{path}: {what} is {f}, not {want}")


def run(*cmd):
    p = subprocess.run(cmd, cwd=ROOT, capture_output=True, text=True)
    return p.returncode, (p.stdout + p.stderr).strip()


def versions(ver):
    m = re.fullmatch(r"\d\d\.(\d+)", ver)
    if not m:
        return bad(f"{ver} is not a year and a build, like 26.7")
    build = m[1]
    expect("apple/project.yml", r'^    MARKETING_VERSION: "(.*)"', ver, "version")
    expect("apple/project.yml", r'^    CURRENT_PROJECT_VERSION: "(.*)"', build, "build")
    for app in ("vault", "watch"):
        gradle = f"android/{app}/build.gradle.kts"
        expect(gradle, r'versionName = "(.*)"', ver, "version")
        expect(gradle, r"versionCode = (?:1_000_000_000 \+ )?(\d+)$", build, "build")
        expect(gradle, r'applicationId = "(.*)"', APP_ID, "app ID")
    expect("extension/manifest.json", r'"version": "(.*)"', ver, "version")
    code, out = run(sys.executable, "scripts/changelog-entry.py", "v" + ver)
    if code:
        bad(out)
    if "Next release" in read("site/docs.html"):
        bad("site/docs.html: the Changelog still has a Next release heading")


def policy():
    copies = {f: re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", read(f))).lower()
              for f in ("site/privacy.html", "docs/store/privacy-policy.md")}
    asked = {}
    for f in ("android/vault/src/main/AndroidManifest.xml", "android/watch/src/main/AndroidManifest.xml"):
        for p in re.findall(r'<uses-permission[^>]*android:name="android\.permission\.(\w+)"', read(f)):
            asked[p] = f
    for p in re.findall(r"\bNS\w+UsageDescription\b", read("apple/project.yml")):
        asked[p] = "apple/project.yml"
    for p, f in asked.items():
        if p not in PERMISSIONS:
            bad(f"{f}: {p} is new. Say why in both privacy policies, then add it to PERMISSIONS here")
        elif PERMISSIONS[p]:
            for copy, text in copies.items():
                start = text.find("permissions the apps ask for")
                section = text[start:text.find("the browser extension", start)]
                if PERMISSIONS[p] not in section:
                    bad(f"{copy}: does not say why the apps ask for {p}")
    dates = {f: re.search(r"(?:last updated|effective:) (\d+ \w+ \d{4})", t) for f, t in copies.items()}
    if len({d and d[1] for d in dates.values()}) != 1:
        bad("the two privacy policies have different dates: " + ", ".join(f"{f} {d and d[1]}" for f, d in dates.items()))


def built_pages():
    for script, page in (("build-help.py", "site/help.json"), ("build-audit.py", "site/audit.html")):
        was = (ROOT / page).read_bytes()
        code, out = run(sys.executable, f"scripts/{script}")
        now = (ROOT / page).read_bytes()
        (ROOT / page).write_bytes(was)
        if code or was != now:
            bad(f"{page} is out of date: run scripts/{script}")
    made = re.search(r"build-licences\.py from (\w+)", read("site/licences.txt"))
    if not made or made[1] != run(sys.executable, "scripts/build-licences.py", "--stamp")[1]:
        bad("site/licences.txt is older than the libraries: run scripts/build-licences.py")
    for cmd in (("scripts/i18n.py", "check"), ("flows/vflows.py", "check"), ("scripts/check-personal.py",)):
        if (ROOT / cmd[0]).exists():
            code, out = run(sys.executable, *cmd)
            if code:
                bad(f"{cmd[0]}: {out.splitlines()[-1] if out else 'failed'}")


def lists():
    """Pictures of the app as it is, claims the code backs, and no test left out."""
    for script in ("pictures.py", "claims.py", "check-suites.py"):
        code, out = run(sys.executable, f"scripts/{script}")
        if code:
            found = [line.removeprefix("✗ ") for line in out.splitlines() if line.startswith("✗ ")]
            for line in found or [out.splitlines()[-1] if out else "failed"]:
                bad(f"{script}: {line}")


def store_copy():
    """Each `text` [limit] of the store listings fits."""
    for limit, text in re.findall(r"\*\* \[(\d+)\]:\s*`([^`]+)`", read("docs/store/store-listing.md")):
        if len(text) > int(limit):
            bad(f"docs/store/store-listing.md: {len(text)} characters, over {limit}: {text[:40]}")


class Page(HTMLParser):
    def __init__(self, text):
        super().__init__()
        self.ids, self.links = set(), set()
        self.feed(text)

    def handle_starttag(self, tag, attrs):
        a = dict(attrs)
        self.ids.update(v for v in (a.get("id"), a.get("name")) if v)
        self.links.update(v for v in (a.get("href"), a.get("src")) if v)


def local_links():
    """Every link inside the site, and between the Markdown docs, leads somewhere."""
    pages = {p.name: Page(p.read_text(encoding="utf-8")) for p in (ROOT / "site").glob("*.html")}
    for name, page in pages.items():
        for link in page.links:
            if re.match(r"[a-z]+:", link):
                continue
            path, _, anchor = link.partition("#")
            target = {"": name, "/": "index.html"}.get(path, path.lstrip("/"))
            if not (ROOT / "site" / target).exists():
                bad(f"site/{name}: {link} leads nowhere")
            elif anchor and target in pages and anchor not in pages[target].ids:
                bad(f"site/{name}: {link} has no such place on the page")
    files = run("git", "ls-files", "*.md")[1].split("\n")
    for f in files:
        text = re.sub(r"```.*?```", "", read(f), flags=re.S)
        for link in re.findall(r"\]\((?![a-z]+:|#)([^)#\s]+)", text):
            if not ((ROOT / f).parent / link).exists():
                bad(f"{f}: {link} leads nowhere")


def advisories():
    """Published problems in what ships: each is fixed, or docs/DEPENDENCIES.md says what it means for Vulti."""
    deps = {("crates.io", n, v) for lock in ("Cargo.lock", "crates/vulti-net/Cargo.lock")
            for n, v in re.findall(r'name = "(.+)"\nversion = "(.+)"\nsource', read(lock))}
    doc = read("docs/DEPENDENCIES.md")
    for name, v in re.findall(r"^\| `([^` ]+)` \| (\S+) \|", doc, re.M):
        if ":" in name:
            deps.add(("Maven", name, v))
        elif re.match(r"[\w.-]+\.\w+/", name):
            deps.add(("Go", name, v.removeprefix("v")))
    deps = sorted(deps)
    for i in range(0, len(deps), 500):
        part = deps[i:i + 500]
        body = json.dumps({"queries": [{"package": {"ecosystem": e, "name": n}, "version": v} for e, n, v in part]}).encode()
        try:
            with urllib.request.urlopen(urllib.request.Request("https://api.osv.dev/v1/querybatch", body), timeout=60) as r:
                results = json.load(r)["results"]
        except OSError as e:
            unseen.append(f"advisories (api.osv.dev): {e}")
            return
        for (_, n, v), found in zip(part, results):
            for a in found.get("vulns", []):
                if a["id"] not in doc:
                    bad(f"{n} {v}: {a['id']} is new. Update it, or say in docs/DEPENDENCIES.md why it does not matter")


def fetch(url, start=False):
    """(status, body, final url). With [start], only that the file is there and not empty: GitHub's file host refuses HEAD."""
    req = urllib.request.Request(url, headers={"User-Agent": "release-check", **({"Range": "bytes=0-0"} if start else {})})
    for attempt in range(3):
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                return r.status, r.read(1) if start else r.read(), r.url
        except urllib.error.HTTPError as e:
            if e.code < 500:
                return e.code, b"", url
            status = e.code
        except OSError as e:
            status = str(e)
        time.sleep(2 * (attempt + 1))
    return status, b"", url


def sums(ver):
    """SHA256SUMS names every file, with the SHA-256 GitHub lists (from the release after 26.8 on)."""
    if tuple(map(int, ver.split("."))) <= (26, 8):
        return
    status, body, _ = fetch(f"https://github.com/{REPO}/releases/download/v{ver}/SHA256SUMS")
    if status != 200:
        return bad(f"SHA256SUMS {status}")
    said = {name: s for s, name in (l.split() for l in body.decode().splitlines() if l.strip())}
    status, body, _ = fetch(f"https://api.github.com/repos/{REPO}/releases/tags/v{ver}")
    if status != 200:
        return unseen.append(f"the release's own SHA-256 list: {status}")
    listed = {a["name"]: (a.get("digest") or "").removeprefix("sha256:") for a in json.loads(body)["assets"]}
    for a in ASSETS:
        if not said.get(a) or said[a] != listed.get(a):
            bad(f"SHA256SUMS says {said.get(a)} for {a}, GitHub {listed.get(a)}")


def live(ver):
    base = f"https://github.com/{REPO}/releases"
    status, _, url = fetch(f"{base}/latest", start=True)
    if not url.endswith(f"/v{ver}"):
        bad(f"the latest release is {url.rsplit('/', 1)[-1]}, not v{ver} ({status})")
    sums(ver)
    downloads = [f"{base}/{where}/{a}" for a in ASSETS for where in ("latest/download", f"download/v{ver}")]
    pages = sorted(p.relative_to(ROOT / "site").as_posix() for p in (ROOT / "site").rglob("*")
                   if p.is_file() and p.suffix in (".html", ".json", ".txt", ".xml", ".css", "") and p.name != ".DS_Store")
    linked = {l for p in (ROOT / "site").glob("*.html") for l in Page(p.read_text(encoding="utf-8")).links
              if l.startswith("https://") and "/releases/latest/download/" not in l and "/commit/" not in l and "/blob/" not in l}
    with ThreadPoolExecutor(8) as pool:
        for u, (status, got, _) in zip(downloads, pool.map(lambda u: fetch(u, start=True), downloads)):
            if status not in (200, 206) or not got:
                bad(f"download {status}: {u}")
        for p, (status, body, _) in zip(pages, pool.map(lambda p: fetch(SITE + p), pages)):
            here = (ROOT / "site" / p).read_bytes()
            if p == "index.html":  # the deploy writes the release into it
                here = re.sub(rb'(<span class="release">)[^<]*', rb"\g<1>v" + ver.encode(), here)
                if f'<span class="release">v{ver}<'.encode() not in body:
                    bad(f"{SITE} does not show v{ver}")
            if status != 200:
                bad(f"page {status}: {SITE}{p}")
            elif body != here:
                bad(f"{SITE}{p} is not the one in this checkout")
        for u, (status, _, _) in zip(sorted(linked), pool.map(lambda u: fetch(u), sorted(linked))):
            if status in (404, 410):
                bad(f"link {status}: {u}")
            elif isinstance(status, str):
                unseen.append(f"{u}: {status}")


def main():
    if len(sys.argv) != 3 or sys.argv[1] not in ("before", "after"):
        sys.exit(__doc__)
    ver = sys.argv[2].removeprefix("v")
    if sys.argv[1] == "before":
        versions(ver)
        policy()
        built_pages()
        lists()
        store_copy()
        local_links()
        advisories()
    else:
        live(ver)
    for u in unseen:
        print("? not checked: " + u)
    for p in problems:
        print("✗ " + p)
    if problems:
        sys.exit(1)
    print(f"v{ver}: nothing wrong ({sys.argv[1]})")


main()
