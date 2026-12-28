#!/usr/bin/env python3
"""Which screenshots no longer show the app. scripts/shots/pictures.json says
what each picture shows: the code that draws it, and words that can be read in
it. A picture is stale when that code changed after it was taken, or when a
word in it is no longer in the app.

    scripts/pictures.py                   what is stale, and how to retake it (exits 1 if any is)
    scripts/pictures.py lint              only that the list is whole: every picture on it, all code found
    scripts/pictures.py taken NAME...     record pictures just retaken, or `all`
    scripts/pictures.py same NAME "why"   the code changed but the picture still shows it: looked at, not retaken
"""
import hashlib
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LIST = ROOT / "scripts/shots/pictures.json"
# Every picture under these is on the list, or in its `not_screens`.
FOLDERS = ("site", "docs/store/assets")
KINDS = {".png", ".jpg", ".jpeg", ".webp", ".gif", ".mp4", ".mov"}


def block(text, name):
    """The source of one type or function: its first line to the brace that closes it."""
    m = re.search(rf"^[ \t]*(?:@\w+(?:\([^)\n]*\))?[ \t]+)*(?:(?:private|fileprivate|internal|public|final|static)[ \t]+)*"
                  rf"(?:(?:enum|data|sealed)[ \t]+class|struct|class|enum|object|func|fun|function|val|var|let|const)[ \t]+{re.escape(name)}\b", text, re.M)
    if not m:
        return None
    line_end = text.find("\n", m.start())
    depth, i, opened = 0, m.start(), False
    while i < len(text):
        c = text[i]
        if text.startswith("//", i):
            i = text.find("\n", i)
            if i < 0:
                break
            continue
        if c == '"':  # over a string, with its escapes and what is put into it
            i += 1
            inside = 0
            while i < len(text) and (text[i] != '"' or inside):
                if text[i] == "\\" and text[i + 1:i + 2] != "(":
                    i += 1
                elif text[i] == "(" and (inside or text[i - 1] == "\\"):
                    inside += 1
                elif text[i] == ")" and inside:
                    inside -= 1
                elif text[i] == "\n":
                    break
                i += 1
        elif c in "({[":
            depth += 1
            opened = opened or (c == "{" and depth == 1)
        elif c in ")}]":
            depth -= 1
            if depth == 0 and opened:
                return text[m.start():i + 1]
        elif c == "\n" and depth == 0 and not opened and i >= line_end and not re.match(r"\s*[{:=]", text[i:]):
            return text[m.start():i]
        i += 1
    return text[m.start():]


def code(source):
    """What a `path` or `path::Name` is now, without comments and spacing, or None."""
    path, _, name = source.partition("::")
    file = ROOT / path
    if not file.is_file():
        return None
    if not name and file.suffix not in (".swift", ".kt", ".js", ".html", ".sh", ".css"):
        return hashlib.sha256(file.read_bytes()).hexdigest()
    text = file.read_text(encoding="utf-8")
    if name:
        text = block(text, name)
        if text is None:
            return None
    text = re.sub(r"/\*.*?\*/|<!--.*?-->|(?<![:\"\w])//[^\n]*", "", text, flags=re.S)
    return re.sub(r"\s+", " ", text).strip()


def digest(parts):
    return hashlib.sha256("\0".join(parts).encode()).hexdigest()[:16]


def files_of(p):
    return sorted(f for pattern in p["files"] for f in ROOT.glob(pattern))


def sources(p, data):
    return p["code"] + data["looks"].get(p.get("look"), [])


def stamp(p, data):
    return {"code": digest([code(s) or "" for s in sources(p, data)]),
            "files": digest([hashlib.sha256(f.read_bytes()).hexdigest() for f in files_of(p)])}


def app_text(data, look):
    if look not in app_text.seen:
        app_text.seen[look] = "\n".join(f.read_text(encoding="utf-8") for folder in data["words_in"].get(look, [])
                                        for f in sorted((ROOT / folder).rglob("*")) if f.suffix in (".swift", ".kt", ".js", ".html"))
    return app_text.seen[look]


app_text.seen = {}


def lint(data):
    wrong, listed = [], set()
    for name, p in data["pictures"].items():
        if not files_of(p):
            wrong.append(f"{name}: no such picture: {', '.join(p['files'])}")
        listed.update(files_of(p))
        wrong += [f"{name}: {s} is not there any more: say in pictures.json what draws it now"
                  for s in sources(p, data) if code(s) is None]
        if "taken" not in p:
            wrong.append(f"{name}: never recorded: scripts/pictures.py taken {name}")
    for pattern in data["not_screens"]:
        listed.update(ROOT.glob(pattern))
    for copy in sorted((ROOT / "site/img").glob("*.webp")):  # the home page's copies (scripts/site-webp.py)
        png = copy.with_suffix(".png")
        listed.add(copy)
        if not png.exists() or hashlib.sha256(png.read_bytes()).hexdigest().encode() not in copy.read_bytes():
            wrong.append(f"{copy.relative_to(ROOT)} is not a copy of its PNG: run scripts/site-webp.py")
    for folder in FOLDERS:
        wrong += [f"{f.relative_to(ROOT)} is not in scripts/shots/pictures.json"
                  for f in sorted((ROOT / folder).rglob("*")) if f.suffix.lower() in KINDS and f not in listed]
    return wrong


def stale(data):
    out = []
    for name, p in data["pictures"].items():
        why = []
        if p.get("stale"):
            why.append(p["stale"])
        if "taken" in p and p["taken"]["code"] != stamp(p, data)["code"]:
            why.append("its screen changed since it was taken")
        text = app_text(data, p.get("look"))
        gone = [w for w in p.get("words", []) if w not in text]
        if gone:
            why.append("the app no longer says " + ", ".join(f'"{w}"' for w in gone))
        if why:
            out.append((name, p, "; ".join(why)))
    return out


def main():
    data = json.loads(LIST.read_text(encoding="utf-8"))
    args = sys.argv[1:]
    pictures = data["pictures"]
    if args and args[0] in ("taken", "same"):
        names = list(pictures) if args[1:] == ["all"] else args[1:2] if args[0] == "same" else args[1:]
        if not names or [n for n in names if n not in pictures] or (args[0] == "same" and len(args) != 3):
            sys.exit(__doc__)
        for n in names:
            p, now = pictures[n], stamp(pictures[n], data)
            if args[0] == "taken" and p.get("taken", {}).get("files") == now["files"] and p["taken"]["code"] != now["code"]:
                sys.exit(f"{n}: the files are the ones already recorded. Retake them, or: scripts/pictures.py same {n} \"why\"")
            p["taken"] = now
            p.pop("stale", None)
            p.pop("same", None)
            if args[0] == "same":
                p["same"] = args[2]
        LIST.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        return
    if args not in ([], ["lint"]):
        sys.exit(__doc__)
    wrong = lint(data)
    for w in wrong:
        print("✗ " + w)
    old = [] if args else stale(data)
    for name, p, why in old:
        print(f"✗ {name} ({p['shows']}): {why}. Retake: {p['retake']}")
    if wrong or old:
        sys.exit(1)
    print(f"{len(pictures)} pictures: " + ("all on the list" if args else "none stale"))


if __name__ == "__main__":
    main()
