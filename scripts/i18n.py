#!/usr/bin/env python3
"""The apps' languages: checks i18n/ and writes each platform's own files.

    python3 scripts/i18n.py            write the generated files
    python3 scripts/i18n.py check      fail on a missing, unused or broken
                                       translation, or an outdated generated file
    python3 scripts/i18n.py list ext   an area's English text, one JSON string a line

i18n/words/<language>.json maps the English text, as it stands in the code, to its
translation; one entry serves every app. {0}, {1} are values. Text with a count
({0} is the number) maps to its plural forms instead, and i18n/words/en.json holds
the English forms. See i18n/README.md.
"""
import html.parser
import json
import os
import plistlib
import re
import sys

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
# Language: the plural forms it needs for whole numbers (CLDR), Chrome's name.
LANGS = {
    "de": (("one", "other"), "de"),
    "es": (("one", "many", "other"), "es"),
    "fr": (("one", "many", "other"), "fr"),
    "it": (("one", "many", "other"), "it"),
    "ja": (("other",), "ja"),
    "ko": (("other",), "ko"),
    "nl": (("one", "other"), "nl"),
    "pl": (("one", "few", "many", "other"), "pl"),
    "pt-BR": (("one", "many", "other"), "pt_BR"),
    "zh-Hans": (("other",), "zh_CN"),
}
# "many" in these is for whole millions only: "other" serves when it is left out.
OPTIONAL = {"es": {"many"}, "fr": {"many"}, "it": {"many"}, "pt-BR": {"many"}, "pl": {"other"}}
SAME = {"Vulti", "−", "+"}  # never translated

STR = r'"((?:[^"\\\n]|\\.)*)"'


def read(path):
    with open(os.path.join(ROOT, path), encoding="utf-8") as f:
        return f.read()


def load(name):
    def pairs(items):
        seen = {}
        for k, v in items:
            if k in seen:
                raise SystemExit(f"i18n/words/{name}.json: twice: {k!r}")
            seen[k] = v
        return seen
    return json.loads(read(f"i18n/words/{name}.json"), object_pairs_hook=pairs)


def unescape(s):
    return json.loads('"' + s.replace("\\$", "$").replace("\\'", "'") + '"')


class Page(html.parser.HTMLParser):
    """popup.html's text and labels, as popup.js translatePage finds them."""

    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.out, self.skip, self.body = [], 0, False

    def handle_starttag(self, tag, attrs):
        if tag == "body":
            self.body = True
        if tag == "script":
            self.skip += 1
        if self.body:
            self.out += [v for a, v in attrs if a in ("aria-label", "title", "placeholder") and v]

    def handle_endtag(self, tag):
        if tag == "script":
            self.skip -= 1

    def handle_data(self, data):
        if self.body and not self.skip and data.strip():
            self.out.append(data.strip())


def extension():
    """(text, counted text, problems)"""
    text, counted, bad = set(), set(), []
    for f in ("extension/popup.js", "extension/background.js"):
        src = re.sub(r"(?m)^\s*//.*$", "", read(f))
        text |= {unescape(m) for m in re.findall(r"\b(?:tr|shown)\(" + STR, src)}
        counted |= {unescape(m) for m in re.findall(r"\btrn\([^\"`]*?, " + STR, src)}
        # Shown text that would slip past: an error, a notice or a status with bare English.
        for m in re.finditer(r'(?:error: |notice\(|show\(\$\("[^"]*"\), |textContent = |\? |: |\|\| )"[A-Z][a-z]+[^"]*[ .…][^"]*"', src):
            bad.append(f"{f}: not in tr(): {m.group(0)[:90]}")
    page = Page()
    page.feed(read("extension/popup.html"))
    text |= set(page.out)
    text |= set(MANIFEST.values())
    return text - SAME, counted, bad


# extension/manifest.json's text: message name, English.
MANIFEST = {
    "description": "Get and add logins with Vulti. One site per approval.",
    "command_fill": "Get the login for this site",
}

# The Kotlin apps, and the engine they share (engine/Words.kt).
KOTLIN = {
    "engine": ["android/vault/src/main/java/com/vulti/engine"],
    "android": ["android/vault/src/main/java/com/vulti/app", "android/vault/src/main/java/com/vulti/notes",
                "android/watch/src/main", "android/shared"],
    "desktop": ["desktop/src/main/kotlin"],
}


def kotlin(dirs):
    def scan():
        text, counted, bad = set(), set(), []
        for d in dirs:
            for at, _, names in sorted(os.walk(os.path.join(ROOT, d))):
                for name in sorted(names):
                    path = os.path.relpath(os.path.join(at, name), ROOT)
                    if not name.endswith(".kt") or name == "Words.kt":
                        continue
                    src = re.sub(r"(?m)^\s*(?://|\*|/\*).*$", "", read(path))
                    text.update(unescape(m) for m in re.findall(r"\b(?:tr|shown)\(\s*" + STR, src))
                    counted.update(unescape(m) for m in re.findall(r"\btrn\(\s*[^\"\n]*?,\s*" + STR, src))
                    # tr() of anything but text written out there, or text put together inside it.
                    for m in re.finditer(r"(?<!fun )\btr\((?!\s*\").{0,60}", src):
                        bad.append(f"{path}: tr() needs the text itself (or use say): {m.group(0)}")
                    for m in re.finditer(r"\b(?:tr|shown|trn)\([^\"\n]*\"(?:[^\"\\\n]|\\.)*(?<!\\)\$[\w{]", src):
                        bad.append(f"{path}: use {{0}}, not a template: {m.group(0)[:90]}")
        return text - SAME, counted, bad
    return scan


# The Apple apps: their Swift, and each Info.plist's permission lines, which
# the system reads from <language>.lproj/InfoPlist.strings beside it.
SWIFT = ["Shared", "Mac", "Phone", "PhoneWatch", "Watch", "AutoFill", "MacAutoFill", "ShareAction"]
PLISTS = ["Mac", "Phone", "Watch", "AutoFill", "ShareAction"]


def swift_text(s):
    return unescape(re.sub(r"\\u\{([0-9a-fA-F]+)\}", lambda m: chr(int(m.group(1), 16)), s))


def permissions(target):
    with open(os.path.join(ROOT, "apple", target, "Info.plist"), "rb") as f:
        plist = plistlib.load(f)
    return {k: v for k, v in sorted(plist.items()) if k.endswith("UsageDescription")}


def apple():
    text, counted, bad = set(), set(), []
    for d in SWIFT:
        for at, _, names in sorted(os.walk(os.path.join(ROOT, "apple", d))):
            for name in sorted(names):
                path = os.path.relpath(os.path.join(at, name), ROOT)
                if not name.endswith(".swift") or name == "Words.swift":
                    continue
                src = re.sub(r"(?m)^\s*//.*$", "", read(path))
                text.update(swift_text(m) for m in re.findall(r"\b(?:tr|shown)\(\s*" + STR, src))
                # A raw value that is shown through say(): marked, since shown() cannot stand there.
                text.update(swift_text(m) for m in re.findall(r"(?m)^\s*case \w+ = " + STR + r" // shown$", src))
                counted.update(swift_text(m) for m in re.findall(r"\btrn\(\s*[^\"\n]*?,\s*" + STR, src))
                for m in re.finditer(r"(?<!func )\btr\((?!\s*\").{0,60}", src):
                    bad.append(f"{path}: tr() needs the text itself (or use say): {m.group(0)}")
                for m in re.finditer(r"\b(?:tr|shown|trn)\([^\"\n]*\"(?:[^\"\\\n]|\\[^(])*\\\(", src):
                    bad.append(f"{path}: use {{0}}, not an interpolation: {m.group(0)[:90]}")
                # Shown text that would slip past: English straight in a view.
                for m in re.finditer(r'\b(?:Text|Button|Label|Toggle|Section|Picker|TextField|SecureField|Primary|Quiet|'
                                     r'navigationTitle|accessibilityLabel|help|alert)\("(?!Vulti")[A-Z][a-z]+[^"]*"', src):
                    bad.append(f"{path}: not in tr(): {m.group(0)[:90]}")
    for target in PLISTS:
        text |= set(permissions(target).values())
    return text - SAME, counted, bad


def core():
    """i18n/core.json: English lines the Rust core returns ready-made. Each must still be there."""
    lines = json.loads(read("i18n/core.json"))
    src = ""
    for d in ("crates/vulti-core/src", "crates/vulti-ffi/src"):
        for at, _, names in os.walk(os.path.join(ROOT, d)):
            src += "".join(read(os.path.relpath(os.path.join(at, n), ROOT)) for n in names if n.endswith(".rs"))
    bad = []
    for en in lines:
        # Its longest stretch without a value; "1 minute" and "{0} minutes" are put together there.
        part = max(re.split(r"\{\d\}|(?<=^1) |s$", en), key=len).strip(" ()")
        if part and part not in src:
            bad.append(f"i18n/core.json: no longer in the core: {en!r}")
    counted = {en for en, how in lines.items() if how == "count"}
    return set(lines) - counted, counted, bad


AREAS = {"ext": extension, "core": core, **{name: kotlin(dirs) for name, dirs in KOTLIN.items()},
         "apple": apple}


def key(en):
    """FNV-1a, as message() in extension/popup.js."""
    h = 0x811C9DC5
    for b in en.encode():
        h = (h ^ b) * 0x01000193 & 0xFFFFFFFF
    return f"m{h:08x}"


def chrome(lang, table, text, counted):
    out = {"lang": {"message": lang}}
    for name, en in MANIFEST.items():
        out[name] = {"message": table.get(en, en)}
    for en in sorted(text - set(MANIFEST.values())):
        if lang != "en":  # popup.js holds the English
            out[key(en)] = {"message": table[en].replace("$", "$$")}
    for en in sorted(counted):
        for form, t in table[en].items():
            out[key(en) + "_" + form] = {"message": t.replace("$", "$$")}
        out.setdefault(key(en), {"message": table[en].get("other") or table[en]["many"]})
    return json.dumps(out, ensure_ascii=False, indent=1) + "\n"


def problems(areas):
    out, used = [], set()
    counted = set().union(*(c for _, c, _ in areas.values()))
    text = set().union(*(t for t, _, _ in areas.values()))
    for _, _, bad in areas.values():
        out += bad
    for en in sorted(text & counted):
        out.append(f"both counted and not: {en!r}")
    keys = {}
    for en in text | counted:
        if keys.setdefault(key(en), en) != en:
            out.append(f"same key: {en!r}, {keys[key(en)]!r}")
    holes = lambda s: sorted(set(re.findall(r"\{\d\}", s)))
    english = load("en")
    for en in sorted(set(english) ^ counted):
        out.append(f"en: {'unused' if en in english else 'no plural forms for'} {en!r}")
    for lang, (forms, _) in LANGS.items():
        table = load(lang)
        for en in sorted((text | counted) - set(table)):
            out.append(f"{lang}: missing {en!r}")
        for en in sorted(set(table) - text - counted):
            out.append(f"{lang}: unused {en!r}")
        for en, t in table.items():
            if en in counted:
                if not isinstance(t, dict):
                    out.append(f"{lang}: needs plural forms: {en!r}")
                    continue
                need = set(forms) - OPTIONAL.get(lang, set())
                if need - set(t) or set(t) - set(forms):
                    out.append(f"{lang}: forms {sorted(t)}, not {sorted(need)}: {en!r}")
                values = [v for k, v in t.items() if k != "one"]
            elif isinstance(t, dict):
                out.append(f"{lang}: plural forms where the code has no count: {en!r}")
                continue
            else:
                values = [t]
            for v in values:
                if holes(v) != holes(en):
                    out.append(f"{lang}: {holes(en)} became {holes(v)}: {en!r}")
                if not v.strip() or v != v.strip():
                    out.append(f"{lang}: empty, or space around it: {en!r}")
    return out


def generated(areas):
    """Path: content, for every generated file."""
    text, counted, _ = areas["ext"]
    out = {"extension/_locales/en/messages.json": chrome("en", load("en"), text, counted)}
    for lang, (_, name) in LANGS.items():
        out[f"extension/_locales/{name}/messages.json"] = chrome(lang, load(lang), text, counted)
        for target in PLISTS:
            quoted = lambda t: json.dumps(t, ensure_ascii=False)
            out[f"apple/{target}/{lang}.lproj/InfoPlist.strings"] = "/* Written by scripts/i18n.py. */\n" + "".join(
                f"{k} = {quoted(load(lang).get(en, en))};\n" for k, en in permissions(target).items())
    return out


def main():
    what = sys.argv[1] if len(sys.argv) > 1 else "build"
    areas = {name: scan() for name, scan in AREAS.items()}
    if what == "list":
        text, counted, _ = areas[sys.argv[2]]
        for en in sorted(text):
            print(json.dumps(en, ensure_ascii=False))
        for en in sorted(counted):
            print("COUNT", json.dumps(en, ensure_ascii=False))
        return
    bad = problems(areas)
    if bad:
        sys.exit("\n".join(bad) + f"\ni18n: {len(bad)} problems")
    for path, content in generated(areas).items():
        full = os.path.join(ROOT, path)
        old = read(path) if os.path.exists(full) else None
        if old == content:
            continue
        if what == "check":
            sys.exit(f"i18n: {path} is outdated: run python3 scripts/i18n.py")
        os.makedirs(os.path.dirname(full), exist_ok=True)
        with open(full, "w", encoding="utf-8") as f:
            f.write(content)
    print(f"i18n: {len(LANGS)} languages complete")


if __name__ == "__main__":
    main()
