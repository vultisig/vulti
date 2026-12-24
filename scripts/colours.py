#!/usr/bin/env python3
"""The vault colours, checked in CI: `python3 scripts/colours.py`.

A device may hold two vaults, each in its own colour (docs/APP-UI.md "Homes").
Two things go wrong without a check, and both show one vault in another's
colour: a value written into a screen, which stays gold in a violet vault, and
the same colour drifting apart between the apps. So:

1. the eight colours have the same numbers on Android and desktop (HomeTones),
   on Apple (Palette, HomeMark) and in the extension's popup;
2. a colour is written as a number, or as a system orange, yellow, brown, blue
   or accent, only in the files listed here. Everything else asks the theme.

`write` puts the engine's numbers into extension/popup.html.
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ENGINE = "android/vault/src/main/java/com/vulti/engine/Homes.kt"
PALETTE = "apple/Shared/UI/Common.swift"
MARK = "apple/Shared/Core/HomeMark.swift"
POPUP = "extension/popup.html"
ROLES = ["primary", "onPrimary", "primaryContainer", "onPrimaryContainer", "surface", "onSurface",
         "onSurfaceVariant", "outlineVariant", "surfaceContainer", "surfaceContainerHigh"]
START, END = "      /* vault colours: scripts/colours.py write */\n", "      /* end of vault colours */\n"

# file -> why it may name colours itself
ALLOWED = {
    ENGINE: "the table", PALETTE: "the palette", MARK: "the palette outside the app",
    "android/vault/src/main/java/com/vulti/app/ui/Theme.kt": "the theme",
    "desktop/src/main/kotlin/com/vulti/desktop/ui/Theme.kt": "the theme",
    "android/vault/src/main/java/com/vulti/app/ui/QrArt.kt": "a code's ink, on white",
    "desktop/src/main/kotlin/com/vulti/desktop/ui/QrArt.kt": "a code's ink, on white",
    "android/vault/src/main/java/com/vulti/app/ui/Help.kt": "the drawn green dot",
    "desktop/src/main/kotlin/com/vulti/desktop/ui/Help.kt": "the drawn green dot",
    "apple/Watch/WatchHome.swift": "the watch serves every vault and is told no colour",
    "android/watch/src/main/java/com/vulti/watch/WatchActivity.kt": "the same",
    POPUP: "the extension's palette",
}
RAW = {
    ".swift": re.compile(r"Color\(\s*(?:red|light|hue|hex)\s*:|(?:NS|UI)Color\((?:srgbRed|red|hue|calibratedRed)\s*:"
                         r"|(?<![\w\"])\.(?:orange|yellow|brown|blue|accentColor)\b(?![\":])|controlAccentColor"),
    ".kt": re.compile(r"\bColor\(0x|\bColor\.(?:Yellow|Blue|Magenta|Cyan|Red|Green)\b|parseColor\("),
    ".js": re.compile(r"[\"'`]#[0-9a-fA-F]{6}[\"'`]"),
    ".html": re.compile(r"#[0-9a-fA-F]{6}\b"),
}
WHERE = ["apple/Shared", "apple/Mac", "apple/Phone", "apple/PhoneWatch", "apple/Watch", "apple/AutoFill", "apple/MacAutoFill",
         "apple/ShareAction", "android/vault/src/main", "android/watch/src/main", "desktop/src/main", "extension"]


def read(p):
    return (ROOT / p).read_text(encoding="utf-8")


def engine():
    out = {}
    for name, row in re.findall(r'"(\w+)" to HomeTones\((.*?)\)\),?\n', read(ENGINE)):
        v = re.findall(r"T\(0x(\w{6}), 0x(\w{6})", row)
        if len(v) != len(ROLES):
            sys.exit(f"{ENGINE}: {name} has {len(v)} colours, not {len(ROLES)}")
        out[name] = {r: (a.lower(), b.lower()) for r, (a, b) in zip(ROLES, v)}
    if len(out) != 8:
        sys.exit(f"{ENGINE}: {len(out)} vault colours read, not 8")
    return out


def mix(a, b, t):
    return "".join("%02x" % int(int(a[i:i + 2], 16) + (int(b[i:i + 2], 16) - int(a[i:i + 2], 16)) * t) for i in (0, 2, 4))


def css(tones):
    """Gold's paper stays the popup's own (`:root`); each other colour tints its own."""
    def block(d, ind):
        out = []
        for n, t in tones.items():
            v = {r: c[d] for r, c in t.items()}
            sel = "" if n == "gold" else f'="{n}"'
            out.append(f"{ind}[data-vault{sel}] {{ --vault: #{v['primary']}; --on-vault: #{v['onPrimary']}; }}")
            if n != "gold":
                line = mix(v["surfaceContainerHigh"], v["outlineVariant"], 0.12 if d else 0.25)
                field = mix(v["surface"], v["surfaceContainer"], 0.5) if d else "ffffff"
                out.append(f"{ind}body[data-vault{sel}] {{ --bg: #{v['surface']}; --fg: #{v['onSurface']}; "
                           f"--muted: #{v['onSurfaceVariant']}; --card: #{v['surfaceContainer']}; --line: #{line}; --field: #{field}; }}")
        return "\n".join(out) + "\n"
    return START + block(0, "      ") + "      @media (prefers-color-scheme: dark) {\n" + block(1, "        ") + "      }\n" + END


def main():
    tones, bad = engine(), []
    popup = read(POPUP)
    if START not in popup or END not in popup:
        sys.exit(f"{POPUP}: the vault colours' marks are gone")
    i, j = popup.index(START), popup.index(END) + len(END)
    if sys.argv[1:] == ["write"]:
        (ROOT / POPUP).write_text(popup[:i] + css(tones) + popup[j:], encoding="utf-8")
        popup = read(POPUP)
    elif popup[i:j] != css(tones):
        bad.append(f"{POPUP}: the vault colours are not the engine's: python3 scripts/colours.py write")
    palette, mark = read(PALETTE), read(MARK)
    for n, t in tones.items():
        row = re.search(rf"\.{n}: Tones\((.*)\)", palette)
        for r in ROLES:
            m = row and re.search(rf"\b{r}: \(0x(\w{{6}}), 0x(\w{{6}})\)", row[1])
            if not m or (m[1].lower(), m[2].lower()) != t[r]:
                bad.append(f"{PALETTE}: {n} {r} is not the engine's")
        m = re.search(rf"case \.{n}: return \(\(0x(\w{{6}}), 0x(\w{{6}})\), \(0x(\w{{6}}), 0x(\w{{6}})\)\)", mark)
        if not m or tuple(x.lower() for x in m.groups()) != t["primary"] + t["onPrimary"]:
            bad.append(f"{MARK}: {n} is not the engine's")
    badge = dict(re.findall(r'(\w+): "#(\w{6})"', next((x for x in read("extension/background.js").splitlines() if "const BADGE" in x), "")))
    if badge != {n: t["primary"][0] for n, t in tones.items()}:
        bad.append("extension/background.js: BADGE is not the engine's accents")
    for d in WHERE:
        if not (ROOT / d).is_dir():
            sys.exit(f"{d} is gone: update WHERE")
        for f in sorted((ROOT / d).rglob("*")):
            p, rule = str(f.relative_to(ROOT)), RAW.get(f.suffix)
            if not rule or p in ALLOWED or not f.is_file():
                continue
            for n, line in enumerate(f.read_text(encoding="utf-8").splitlines(), 1):
                code = re.sub(r"(^|\s)//.*", "", line)
                if rule.search(code) and "colours: ok" not in line:
                    bad.append(f"{p}:{n}: a fixed colour: {line.strip()[:110]}")
    if bad:
        print("\n".join(bad))
        print("\nUse the theme's roles (Palette, MaterialTheme, var(--gold)) or its caution colour; a colour that must\n"
              "not follow the vault gets `colours: ok` and why on its line.")
        return 1
    print("vault colours: the same in every app, and none written into a screen")
    return 0


if __name__ == "__main__":
    sys.exit(main())
