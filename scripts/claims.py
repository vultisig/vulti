#!/usr/bin/env python3
"""Checks what the site, docs and store texts promise against the code.
docs/claims.json pairs each claim with the lines that make it true, so
changing either alone fails here.

    scripts/claims.py

It proves the claims on that list, not that the list has every claim:
docs/RELEASE-CHECK.md says how the rest are read.
"""
import html
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LIST = json.loads((ROOT / "docs/claims.json").read_text(encoding="utf-8"))
wrong = []


def read(path):
    file = ROOT / path
    if not file.is_file():
        wrong.append(f"docs/claims.json: {path} is not there any more")
        return ""
    return file.read_text(encoding="utf-8")


def words(path):
    """A page's text with its spacing evened out, with and without its tags."""
    raw = html.unescape(read(path))
    return re.sub(r"\s+", " ", raw) + "\n" + re.sub(r"\s+", " ", re.sub(r"<[^>]+>", "", raw))


for c in LIST["claims"]:
    for page, text in c["says"].items():
        if text not in words(page):
            wrong.append(f'{page} no longer says "{text}" ({c["claim"]}). Update docs/claims.json with the new words')
    for path, pattern in c["because"].items():
        if not re.search(pattern, read(path)):
            wrong.append(f'{c["claim"]}: {path} changed. Is this still true: {"; ".join(f"{p}: {t}" for p, t in c["says"].items())}')

for page, folders in LIST["tools"].items():
    code = "\n".join(f.read_text(encoding="utf-8") for d in folders for f in sorted((ROOT / d).rglob("*")) if f.suffix in (".kt", ".swift"))
    current = read(page).split('id="v26.6"')[0]  # the changelog speaks of its own time
    for tool in sorted(set(re.findall(r"\bvulti_[a-z_]+\b", current))):
        if f'"{tool}"' not in code:
            wrong.append(f"{page}: there is no agent tool {tool}")

for path in LIST["never"]["files"]:
    text = read(path).lower()
    wrong += [f"{path} has {n}, and the pages say there is none" for n in LIST["never"]["names"] if re.search(rf"\b{re.escape(n)}\b", text)]

for w in wrong:
    print("✗ " + w)
if wrong:
    sys.exit(1)
print(f"{len(LIST['claims'])} claims hold")
