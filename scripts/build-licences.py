#!/usr/bin/env python3
"""Writes site/licences.txt: the copyright notices and licences of the
open-source code in every Vulti app, which its licences ask to go with it.

    python3 scripts/build-licences.py

Run it after Cargo.lock, crates/vulti-net/Cargo.lock, tailcat's version or a
library in docs/DEPENDENCIES.md changes (scripts/release-check.py notices).
Needs cargo, Go, and the network: each text comes from the package itself.
"""
import hashlib
import io
import json
import re
import subprocess
import sys
import tempfile
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "site" / "licences.txt"
SOURCES = ["Cargo.lock", "crates/vulti-net/Cargo.lock", "scripts/build-tailcat.sh", "docs/DEPENDENCIES.md"]
LICENCE = re.compile(r"(licen[cs]e|copying|copyright|notice|unlicense|al2\.0)", re.I)

# Libraries whose jar has no licence text inside, and what is built from source.
RAW = "https://raw.githubusercontent.com/"
TEXTS = {
    "dbus-java 5.2.2 (Linux)": RAW + "hypfvieh/dbus-java/dbus-java-parent-5.2.2/LICENSE",
    "slf4j-api 2.0.17": RAW + "qos-ch/slf4j/v_2.0.17/LICENSE.txt",
    "Skia, inside Skiko (Windows, Linux)": RAW + "google/skia/main/LICENSE",
    "ONNX Runtime 1.32.0 (Android)": RAW + "microsoft/onnxruntime/v1.32.0/LICENSE",
    "What ONNX Runtime includes (Android)": RAW + "microsoft/onnxruntime/v1.32.0/ThirdPartyNotices.txt",
    "PaddleOCR's models (Android)": RAW + "PaddlePaddle/PaddleOCR/main/LICENSE",
}

# Apache-2.0 jars with a NOTICE, which has to go with them. Read from Google's
# mirror of Maven Central, which turns busy addresses away.
NOTICES = ["org.apache.pdfbox:pdfbox", "org.apache.pdfbox:fontbox", "org.apache.pdfbox:pdfbox-io", "commons-logging:commons-logging"]


def stamp():
    h = hashlib.sha256()
    for f in SOURCES:
        text = (ROOT / f).read_text(encoding="utf-8")
        if f.endswith("DEPENDENCIES.md"):  # the lists, not the prose
            text = "\n".join(re.findall(r"^\| `.*", text, re.M))
        if f.endswith("build-tailcat.sh"):
            text = "\n".join(re.findall(r"^(?:version|commit)=.*", text, re.M))
        h.update(text.encode())
    return h.hexdigest()[:16]


def get(url):
    with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "vulti-licences"}), timeout=60) as r:
        return r.read()


def out(*cmd, cwd=ROOT):
    return subprocess.run(cmd, cwd=cwd, check=True, capture_output=True, text=True).stdout


def texts_in(folder, one_of=False):
    """The licence files of a package. With a choice of licences, the MIT one and any notice."""
    files = [f for f in sorted(Path(folder).iterdir()) if f.is_file() and LICENCE.match(f.name)]
    mit = [f for f in files if "mit" in f.name.lower()]
    if one_of and mit:
        files = mit + [f for f in files if f.name.lower().startswith(("notice", "copyright"))]
    return [f.read_text(encoding="utf-8", errors="replace") for f in files]


found = {}  # text -> the packages it covers
standard = {}  # a licence's own text, for packages that ship none


def add(name, texts):
    for t in texts:
        t = "\n".join(l.rstrip() for l in t.replace("\r\n", "\n").replace("\f", "\n").strip().split("\n"))
        found.setdefault(t, set()).add(name)


def rust(folder):
    linked = {tuple(l.split()[:2]) for l in out("cargo", "tree", "-e", "normal", "--target", "all", "--prefix", "none", "--workspace", cwd=ROOT / folder).splitlines() if l}
    bare = []
    for p in json.loads(out("cargo", "metadata", "--format-version", "1", "--locked", cwd=ROOT / folder))["packages"]:
        if not p["source"] or (p["name"], "v" + p["version"]) not in linked:
            continue
        name, licence = f"{p['name']} {p['version']}", p["license"] or ""
        texts = texts_in(Path(p["manifest_path"]).parent, " OR " in licence or "/" in licence)
        if texts:
            add(name, texts)
        else:
            bare.append((name, licence, ", ".join(re.sub(r"\s*<[^>]*>", "", a) for a in p["authors"]) or f"the {p['name']} authors", p["repository"]))
    return bare


def go():
    script = (ROOT / "scripts/build-tailcat.sh").read_text()
    version = re.search(r"^version=(.*)", script, re.M)[1]
    listed = set(re.findall(r"^\| `([\w.-]+\.\w+/[^`]+)` \| (v\S+) \|", (ROOT / "docs/DEPENDENCIES.md").read_text(), re.M))
    with tempfile.TemporaryDirectory() as d:
        out("git", "clone", "-q", "--depth", "1", "--branch", version, "https://github.com/tailscale/tailcat", d)
        add(f"tailcat {version}", texts_in(d))
        for line in out("go", "list", "-m", "-f", "{{.Path}} {{.Version}}", "all", cwd=d).splitlines():
            path, _, v = line.partition(" ")
            if (path, v) in listed:
                folder = json.loads(out("go", "mod", "download", "-json", f"{path}@{v}", cwd=d))["Dir"]
                add(f"{path} {v}", texts_in(folder) or sys.exit(f"{path} has no licence file"))
        root = Path(out("go", "env", "GOROOT", cwd=d).strip())
        add("Go's standard library and runtime", [(root / "LICENSE").read_text()])


def main():
    bare = rust(".") + rust("crates/vulti-net")
    go()
    for name, url in TEXTS.items():
        add(name, [get(url).decode("utf-8", "replace")])
    standard["Apache-2.0"] = get(RAW + "apache/.github/main/LICENSE").decode()
    standard["MPL-2.0"] = get(RAW + "mozilla/uniffi-rs/v0.33.0/LICENSE").decode()
    jvm = sorted(set(re.findall(r"^\| `([\w.-]+:[\w.-]+)` \| ([\w.-]+) \|", (ROOT / "docs/DEPENDENCIES.md").read_text(), re.M)))
    for name, v in jvm:
        if name in NOTICES:
            group, artifact = name.split(":")
            jar = get(f"https://maven-central.storage-download.googleapis.com/maven2/{group.replace('.', '/')}/{artifact}/{v}/{artifact}-{v}.jar")
            with zipfile.ZipFile(io.BytesIO(jar)) as z:
                add(f"{artifact} {v}", [z.read(f).decode() for f in z.namelist() if re.fullmatch(r"META-INF/NOTICE(\.\w+)?", f)])
    apache = sorted(f"{n} {v}" for n, v in jvm if not re.match(r"com\.github\.hypfvieh|org\.slf4j", n))
    add("the Java and Kotlin libraries listed at the end", [standard["Apache-2.0"]])
    lines = []
    for name, licence, authors, repo in sorted(set(bare)):
        options = re.split(r" OR |/", licence)
        pick = next((o for o in ("Apache-2.0", "MPL-2.0") if o in options), None)
        if pick:
            add(name, [standard[pick]])
            lines.append(f"{name}: © {authors}. {pick}. {repo}")
        elif "MIT" in options:
            add(name, [MIT % authors])
        elif licence == "Unlicense":
            lines.append(f"{name}: public domain (Unlicense). {repo}")
        else:
            sys.exit(f"{name}: no licence text for {licence}")
    rule = "\n\n" + "=" * 78 + "\n\n"
    parts = [f"""Open-source licences in Vulti
Made by scripts/build-licences.py from {stamp()}

Vulti itself is under the Apache License 2.0. It includes the code below, each
part under its own licence. Not every app has every part: docs/DEPENDENCIES.md
in the source says which has what. The Java runtime that comes with the Windows
and Linux apps and vulti-agent has its notices in its own legal folder.

The parts under the Mozilla Public License 2.0 are unchanged. Their source:
UniFFI, https://github.com/mozilla/uniffi-rs, and the Public Suffix List,
https://github.com/publicsuffix/list."""]
    if lines:
        parts.append("Packages that name their licence but carry no text\n\n" + "\n".join(lines))
    for text, names in sorted(found.items(), key=lambda kv: sorted(kv[1], key=str.lower)[0].lower()):
        parts.append(", ".join(sorted(names, key=str.lower)) + "\n\n" + text)
    parts.append("Java and Kotlin libraries, under the Apache License 2.0 (JNA by choice)\n\n" + "\n".join(apache))
    OUT.write_text(rule.join(parts) + "\n", encoding="utf-8")
    print(f"{OUT}: {len(found)} texts, {OUT.stat().st_size} bytes", file=sys.stderr)


MIT = """MIT License

Copyright (c) %s

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE."""

if __name__ == "__main__":
    if sys.argv[1:] == ["--stamp"]:
        print(stamp())
    else:
        main()
