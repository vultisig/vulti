#!/usr/bin/env python3
"""Turns docs/AUDIT.md into site/audit.html, in the site's page style.

Run it after editing docs/AUDIT.md:

    python3 scripts/build-audit.py

Understands what that file uses: #, ## and ### headings, paragraphs, - and
1. lists, tables, **bold**, `code` and [label](https://link).
"""
import html
import os
import re

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")


def inline(t):
    t = html.escape(t, quote=False)
    t = re.sub(r"`([^`]+)`", r"<code>\1</code>", t)
    t = re.sub(r"\*\*([^*]+)\*\*", r"<b>\1</b>", t)
    return re.sub(r"\[([^\]]+)\]\((https://[^)]+)\)", r'<a href="\2">\1</a>', t)


def cells(line):
    return [c.strip() for c in re.split(r"(?<!\\)\|", line.strip().strip("|"))]


def body(lines):
    out, i = [], 0
    while i < len(lines):
        l = lines[i]
        if not l.strip():
            i += 1
        elif l.startswith("#"):
            n = len(l) - len(l.lstrip("#"))
            text = l[n:].strip()
            slug = re.sub(r"[^a-z0-9]+", "-", text.lower()).strip("-")
            out.append(f'<h{n} id="{slug}">{inline(text)}</h{n}>')
            i += 1
        elif l.startswith("|"):
            rows = []
            while i < len(lines) and lines[i].startswith("|"):
                rows.append(cells(lines[i]))
                i += 1
            head, rest = rows[0], rows[2:]
            th = "".join(f"<th>{inline(c)}</th>" for c in head)
            trs = "".join("<tr>" + "".join(f"<td>{inline(c)}</td>" for c in r) + "</tr>" for r in rest)
            out.append(f'<div class="tablewrap"><table><thead><tr>{th}</tr></thead><tbody>{trs}</tbody></table></div>')
        elif re.match(r"(- |\d+\. )", l):
            tag = "ul" if l.startswith("- ") else "ol"
            items = []
            while i < len(lines) and re.match(r"(- |\d+\. )", lines[i]):
                items.append(re.sub(r"^(- |\d+\. )", "", lines[i]))
                i += 1
            out.append(f"<{tag}>" + "".join(f"<li>{inline(x)}</li>" for x in items) + f"</{tag}>")
        else:
            para = []
            while i < len(lines) and lines[i].strip() and not re.match(r"(#|\||- |\d+\. )", lines[i]):
                para.append(inline(lines[i]))
                i += 1
            out.append("<p>" + "<br>".join(para) + "</p>")
    return "\n    ".join(out)


def main():
    lines = open(os.path.join(ROOT, "docs", "AUDIT.md"), encoding="utf-8").read().splitlines()
    title = lines[0].lstrip("# ").strip()
    intro = next(l for l in lines[1:] if l.strip())
    rest = lines[lines.index(intro) + 1:]
    desc = "An AI-assisted check of what Vulti says about its security against its code: what holds, what holds with limits, and what is open. Not an independent audit."
    page = f"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Claims audit · Vulti</title>
<meta name="description" content="{desc}">
<meta name="color-scheme" content="light dark">
<link rel="icon" type="image/png" href="logo.png">
<meta property="og:type" content="website">
<meta property="og:site_name" content="Vulti">
<meta property="og:title" content="{html.escape(title, quote=True)}">
<meta property="og:description" content="{desc}">
<meta property="og:url" content="https://vulti.org/audit.html">
<meta property="og:image" content="https://vulti.org/og.png">
<link rel="canonical" href="https://vulti.org/audit.html">
<link rel="stylesheet" href="pages.css">
<style>
.audit {{ max-width: none; overflow-wrap: anywhere; }}
.audit > p, .audit > ul, .audit > ol {{ max-width: 720px; }}
.audit h3 {{ font-size: 17px; margin: 28px 0 8px; }}
.audit ol {{ padding-left: 22px; }}
.audit p + .tablewrap, .audit .tablewrap + p, .audit ol + p, .audit p + ol {{ margin-top: 12px; }}
.audit td:first-child {{ white-space: nowrap; }}
</style>
</head>
<body>
<header>
  <div class="wrap">
    <a class="brand" href="/"><img src="logo.png" alt="">Vulti</a>
    <nav>
      <a class="opt" href="/#features">Features</a>
      <a href="docs.html">Docs</a>
      <a href="/#get">Download</a>
    </nav>
  </div>
</header>
<main class="wrap">
  <div class="title">
    <h1>{inline(title)}</h1>
    <p>{inline(intro)}</p>
  </div>
  <div class="prose audit">
    {body(rest)}
  </div>
</main>
<footer><div class="wrap"><span>© 2026 Vulti Holdings Limited. Built by the <a href="https://vultisig.com">Vultisig</a> team.</span><nav><a href="docs.html">Docs</a><a href="docs.html#changelog">Changelog</a><a href="audit.html">Audit</a><a href="privacy.html">Privacy</a><a href="terms.html">Terms</a><a href="https://github.com/vultisig/vulti">GitHub</a></nav></div></footer>
</body>
</html>
"""
    open(os.path.join(ROOT, "site", "audit.html"), "w", encoding="utf-8").write(page)


if __name__ == "__main__":
    main()
