#!/usr/bin/env python3
"""Turns the site's help, privacy and terms pages into site/help.json.

The apps download that file from https://vulti.org/help.json when Docs,
Privacy or Terms is opened in Settings and draw it with their own views, so
the help always matches the site without shipping in each app. Run it after
editing site/docs.html, site/privacy.html or site/terms.html:

    python3 scripts/build-help.py

Format (v 1): {"v", "updated", "docs": {"title", "intro", "topics": [topic]},
"privacy": page, "terms": page}. topic: {"id", "group", "title", "desc",
"use": [block], "image": {"light", "dark", "alt"} | null, "tech": [block]}.
page: {"title", "intro": [text], "updated", "note", "body": [block]}.
block: {"h": text} | {"p": text} | {"ul": [text]} | {"ol": [text]} |
{"table": {"head": [text], "rows": [[text]]}}. text: plain, with **bold**,
`code` and [label](link); a link is "#topic" (another topic), "privacy",
"terms", or a full https address. Image paths are relative to the site.
"""
import html.parser
import json
import os
import re
import sys

SITE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "site")
BASE = "https://vulti.org/"
SUP = str.maketrans("0123456789", "⁰¹²³⁴⁵⁶⁷⁸⁹")


class Node:
    def __init__(self, tag, attrs, parent):
        self.tag, self.attrs, self.parent, self.kids = tag, dict(attrs), parent, []

    def cls(self):
        return (self.attrs.get("class") or "").split()

    def find_all(self, pred):
        out = []
        for k in self.kids:
            if isinstance(k, Node):
                if pred(k):
                    out.append(k)
                out.extend(k.find_all(pred))
        return out

    def find(self, pred):
        r = self.find_all(pred)
        return r[0] if r else None

    def elements(self):
        return [k for k in self.kids if isinstance(k, Node)]


VOID = {"img", "source", "meta", "link", "br", "hr", "input"}


class Tree(html.parser.HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.root = Node("root", [], None)
        self.cur = self.root

    def handle_starttag(self, tag, attrs):
        n = Node(tag, attrs, self.cur)
        self.cur.kids.append(n)
        if tag not in VOID:
            self.cur = n

    def handle_endtag(self, tag):
        n = self.cur
        while n is not self.root and n.tag != tag:
            n = n.parent
        if n is not self.root:
            self.cur = n.parent

    def handle_data(self, data):
        self.cur.kids.append(data)


def parse(name):
    t = Tree()
    with open(os.path.join(SITE, name), encoding="utf-8") as f:
        t.feed(f.read())
    return t.root


def link(href):
    if href.startswith("#"):
        return href
    if href.startswith("docs.html#"):
        return href[len("docs.html"):]
    if href in ("privacy.html", "terms.html"):
        return href[:-5]
    if href.startswith("http"):
        return href
    return BASE + href


def text(n):
    """Inline content as the small markdown the apps read."""
    out = []
    for k in n.kids:
        if isinstance(k, str):
            out.append(re.sub(r"\s+", " ", k).replace("*", "\\*").replace("`", "\\`").replace("[", "\\[").replace("]", "\\]"))
        elif k.tag in ("b", "strong"):
            out.append("**" + text(k).strip() + "**")
        elif k.tag == "code":
            out.append("`" + plain(k) + "`")
        elif k.tag == "a":
            out.append("[" + text(k).strip() + "](" + link(k.attrs.get("href", "")) + ")")
        elif k.tag == "sup":
            out.append(plain(k).translate(SUP))
        else:
            out.append(text(k))
    return "".join(out)


def plain(n):
    return "".join(k if isinstance(k, str) else plain(k) for k in n.kids)


def clean(s):
    return re.sub(r"\s+", " ", s).strip()


def blocks(container):
    out = []
    for n in container.elements():
        if n.tag in ("h2", "h3", "h4"):
            out.append({"h": clean(text(n))})
        elif n.tag == "p":
            out.append({"p": clean(text(n))})
        elif n.tag in ("ul", "ol"):
            out.append({n.tag: [clean(text(li)) for li in n.elements() if li.tag == "li"]})
        elif n.tag == "table" or "tablewrap" in n.cls():
            t = n if n.tag == "table" else n.find(lambda x: x.tag == "table")
            head = [clean(text(c)) for c in t.find_all(lambda x: x.tag == "th")]
            rows = [[clean(text(c)) for c in tr.elements() if c.tag == "td"]
                    for tr in t.find_all(lambda x: x.tag == "tr")]
            out.append({"table": {"head": head, "rows": [r for r in rows if r]}})
        elif n.tag == "div":
            out.extend(blocks(n))
        else:
            raise SystemExit(f"build-help: no block for <{n.tag}>; add one here and in the apps")
    return out


def docs():
    root = parse("docs.html")
    main = root.find(lambda n: n.tag == "main")
    title = main.find(lambda n: "title" in n.cls())
    topics = []
    for s in main.find_all(lambda n: n.tag == "section" and "feature" in n.cls()):
        body = s.find(lambda n: "body" in n.cls())
        use_div = next(d for d in body.elements() if "iphone" not in d.cls())
        use = blocks(use_div)
        if use and "h" in use[0]:
            use = use[1:]  # "How to use": the apps title it themselves
        image = None
        pic = body.find(lambda n: "iphone" in n.cls())
        if pic:
            img = pic.find(lambda n: n.tag == "img")
            src = pic.find(lambda n: n.tag == "source")
            image = {"light": img.attrs["src"], "dark": src.attrs["srcset"] if src else img.attrs["src"],
                     "alt": img.attrs.get("alt", "")}
        tech = blocks(s.find(lambda n: "tech" in n.cls()))
        if tech and "h" in tech[0]:
            tech = tech[1:]  # "How it works"
        topics.append({
            "id": s.attrs["id"],
            "group": clean(plain(s.find(lambda n: "group" in n.cls()))),
            "title": clean(plain(s.find(lambda n: n.tag == "h2"))),
            "desc": clean(text(s.find(lambda n: "desc" in n.cls()))),
            "use": use, "image": image, "tech": tech,
        })
    return {"title": clean(plain(title.find(lambda n: n.tag == "h1"))),
            "intro": clean(text(title.find(lambda n: n.tag == "p"))), "topics": topics}


def page(name):
    root = parse(name)
    main = root.find(lambda n: n.tag == "main")
    title = main.find(lambda n: "title" in n.cls())
    ps = [p for p in title.elements() if p.tag == "p"]
    note = main.find(lambda n: "note" in n.cls())
    return {
        "title": clean(plain(title.find(lambda n: n.tag == "h1"))),
        "intro": [clean(text(p)) for p in ps if "muted" not in p.cls()],
        "updated": next((clean(plain(p)) for p in ps if "muted" in p.cls()), ""),
        "note": clean(text(note)) if note else None,
        "body": blocks(main.find(lambda n: "prose" in n.cls())),
    }


def main():
    out = {"v": 1, "docs": docs(), "privacy": page("privacy.html"), "terms": page("terms.html")}
    out["updated"] = out["privacy"]["updated"].replace("Last updated ", "").rstrip(".")
    path = os.path.join(SITE, "help.json")
    with open(path, "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=1)
        f.write("\n")
    print(f"{path}: {len(out['docs']['topics'])} topics, {os.path.getsize(path)} bytes", file=sys.stderr)


if __name__ == "__main__":
    main()
