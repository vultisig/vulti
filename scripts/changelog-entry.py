#!/usr/bin/env python3
"""Print the changelog entry for a version from site/docs.html as Markdown.

Usage: scripts/changelog-entry.py v0.1.6
Exits 1 when the docs' Changelog (docs.html#changelog) has no <h3 id="v0.1.6">,
so a release can't go out without one. Rename the "Next release" heading to
the version (and give it its id and date) before tagging.
"""
import html
import re
import sys
from pathlib import Path

tag = sys.argv[1]
ver = tag.lstrip("v")
docs = (Path(__file__).resolve().parent.parent / "site" / "docs.html").read_text()
m = re.search(r'<h3 id="v%s">.*?</h3>(<ul>.*?</ul>)' % re.escape(ver), docs, re.S)
if not m:
    sys.exit(f"No changelog entry for {tag}: add <h3 id=\"v{ver}\"> to the Changelog in site/docs.html")


def md(s):
    s = re.sub(r"<a href=\"([^\"]+)\">(.*?)</a>", r"[\2](\1)", s)
    s = re.sub(r"</?b>", "**", s)
    s = re.sub(r"</?code>", "`", s)
    return html.unescape(re.sub(r"<[^>]+>", "", s)).strip()


for li in re.findall(r"<li>(.*?)</li>", m.group(1), re.S):
    print("- " + md(li))
print("\nFull changelog: https://vulti.org/docs.html#changelog")
