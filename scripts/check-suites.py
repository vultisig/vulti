#!/usr/bin/env python3
"""Checks that the test suites run whole: no test is written and never run, and
none is left out, skipped or cut short without anyone noticing.

    scripts/check-suites.py                    every test is run by something, and the coverage list names real ones
    scripts/check-suites.py ran rust LOG...    a run's output: all of it ran (rust: cargo test, android: LoopbackTest)
    scripts/check-suites.py ran desktop DIR    the same, from Gradle's test results (android-app: the Android app's unit tests)

LEAST is how many checks each had when it was last raised. Fewer fails: take a
test away and lower it in the same change, where a reviewer sees it.
"""
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LEAST = {"rust": 386, "desktop": 383, "android": 2167, "android-app": 54}

# Not run by the whole suite, and why.
ALONE = {
    "apple": {
        "InteropTest": "scripts/interop-inbox.sh, with the Kotlin engine",
        "InteropCoupleTest": "with the Kotlin engine, in a process of its own (interop-couple)",
        "BenchTest": "times an unlock, checks nothing",
    },
    "android": {
        "interopTest": "scripts/interop-inbox.sh, with the Swift engine",
        "interopCoupleTest": "with the Swift engine, in a process of its own (--interop-couple)",
        "tailcatTest": "needs the internet", "irohTest": "needs the internet",
        "benchTest": "times an unlock, checks nothing",
    },
    "rust": {
        "measure": "a tool: needs a folder of photos", "gallery_dump": "a tool: writes the gallery's pictures",
        "gallery_refusals": "a tool: counts refused keys",
        "devices_converge_without_duplicates_over_many_seeds": "a minute long: CI runs it by itself",
        "every_gallery_picture_holds_a_key": "many minutes long: run before a release (docs/RELEASE-CHECK.md)",
    },
}
wrong = []


def bodies(files, start, end):
    """name -> source, for each top-level declaration."""
    out = {}
    for f in files:
        text = f.read_text(encoding="utf-8")
        for m in re.finditer(start, text, re.M):
            stop = text.find(end, m.end())
            out[m[1]] = text[m.start():stop if stop > 0 else None]
    return out


def reached(text, names, call):
    """The names used in [text], and in what those use."""
    seen, todo = set(), [text]
    while todo:
        t = todo.pop()
        for n in set(re.findall(call, t)):
            if n in names and n not in seen:
                seen.add(n)
                todo.append(names[n])
    return seen


def blocks(text):
    """Each `if … {` of the file: to the end of its line, or to the brace under it."""
    for m in re.finditer(r"^( *)if [^\n]*(?:\n +\|\|[^\n]*)*", text, re.M):
        end = text.find(f"\n{m[1]}}}", m.end()) if m[0].endswith("{") else m.end()
        yield text[m.start():end]


def apple():
    tests = bodies(sorted((ROOT / "apple/Harness").glob("*.swift")), r"^enum (\w+Test) ", "\n}")
    main = (ROOT / "apple/Harness/main.swift").read_text(encoding="utf-8")
    whole = main[main.index("\ntry await SetupTest.run()"):]
    for flag in re.search(r'^alone="(.*)"', (ROOT / "scripts/test-apple.sh").read_text(), re.M)[1].split():
        used = [b for b in blocks(main) if f'"{flag}"' in b.split("\n", 1)[0] and b.count("arguments.contains(") <= 3]
        if not used:
            wrong.append(f"scripts/test-apple.sh: the harness has no {flag}")
        whole += "\n".join(used)
    seen = reached(whole, tests, r"\b(\w+Test)\.")
    all_run = whole + "".join(tests[t] for t in seen)
    for t in sorted(seen):
        if "static func run(" in tests[t] and f"{t}.run(" not in all_run:
            wrong.append(f"apple/Harness: {t}.run is in neither the whole run nor scripts/test-apple.sh")
    for t in sorted(set(tests) - seen - set(ALONE["apple"])):
        wrong.append(f"apple/Harness: {t} is in neither the whole run nor scripts/test-apple.sh")


def android():
    funs = bodies(sorted((ROOT / "android/engine-test").glob("*.kt")), r"^(?:internal |private )?fun (?:<[^>]*> )?(?:\w+\.)?(\w+)\(", "\n}")
    main = funs["main"]
    whole = "listTests() rawFrameTests()" + main[main.rindex("else {"):]
    ci = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
    for mode in re.search(r"for part in (.*?); do", ci)[1].replace('""', "").split():
        m = re.search(rf'firstOrNull\(\) == "{mode}"\)([^\n]*)', main)
        if not m:
            wrong.append(f"desktop.yml: the engine test has no `{mode}`")
        else:
            whole += m[1]
    seen = reached(whole, funs, r"\b(\w+)\(")
    for f in sorted(n for n in funs if re.search(r"Tests?$", n)):
        if f not in seen and f not in ALONE["android"]:
            wrong.append(f"android/engine-test: {f} is not run in CI")


def left_out():
    for f in sorted((ROOT / "crates").rglob("*.rs")):
        for name in re.findall(r"#\[(?:ignore\b|cfg_attr\([^\]]*\bignore\b)[^\]]*\](?:\s*#\[[^\]]*\])*\s*(?:async )?fn (\w+)", f.read_text(encoding="utf-8")):
            if name not in ALONE["rust"]:
                wrong.append(f"{f.relative_to(ROOT)}: {name} is ignored: run it, or say why in scripts/check-suites.py")
    for f in sorted((ROOT / "desktop/src/test").rglob("*.kt")):
        for what in re.findall(r"^\s*@(?:Ignore|Disabled\w*)\b|\bassume(?:True|False|That)\(", f.read_text(encoding="utf-8"), re.M):
            wrong.append(f"{f.relative_to(ROOT)}: a test can be skipped ({what.strip()})")


def coverage():
    """Each check on the coverage list, and in the ledger, is a test that exists."""
    sys.path.insert(0, str(ROOT / "flows"))
    import daily
    from platforms import CHECKS
    main = (ROOT / "apple/Harness/main.swift").read_text(encoding="utf-8")
    loop = (ROOT / "android/engine-test/LoopbackTest.kt").read_text(encoding="utf-8")
    classes = {c for f in (ROOT / "desktop/src/test").rglob("*.kt")
               for c in re.findall(r"^(?:internal )?class (\w+)", f.read_text(encoding="utf-8"), re.M)}
    for c, k in CHECKS.items():
        for a in filter(None, k["args"][:1]):
            there = {"apple": f'"{a}"' in main, "android": f'== "{a}")' in loop, "desktop": a in classes}.get(k["driver"], True)
            if not there:
                wrong.append(f"flows/platforms.py: {c} names {a}, which is not there")
    for c in daily.load_merged()["checks"]:
        if c not in CHECKS:
            wrong.append(f"flows ledger: {c} is not a check any more")


def ran(suite, paths):
    if suite in ("desktop", "android-app"):
        cases = [t for p in paths for f in Path(p).glob("*.xml") for t in ET.parse(f).iter("testcase")]
        skipped = [f"{t.get('classname')}.{t.get('name')}" for t in cases if t.find("skipped") is not None]
        n = len(cases) - len(skipped)
        wrong.extend(f"skipped: {s}" for s in skipped)
    else:
        text = "\n".join(Path(p).read_text(encoding="utf-8", errors="replace") for p in paths)
        if suite == "rust":
            n = sum(int(x) for x in re.findall(r"^test result: ok\. (\d+) passed", text, re.M))
        else:
            n = sum(int(x) for x in re.findall(r"^all (\d+) checks passed$", text, re.M))
            for p in paths:
                last = Path(p).read_text(encoding="utf-8", errors="replace").rstrip().rsplit("\n", 1)[-1]
                if not re.fullmatch(r"all \d+ checks passed", last):
                    wrong.append(f"{p} stopped early, after: {last}")
        wrong.extend(re.findall(r"^skip\b.*", text, re.M))
    if n < LEAST[suite]:
        wrong.append(f"{suite}: only {n} checks ran, and there were {LEAST[suite]}")
    return f"{suite}: {n} checks ran" + (f". Raise LEAST from {LEAST[suite]}" if n > LEAST[suite] else "")


args = sys.argv[1:]
if len(args) > 2 and args[0] == "ran" and args[1] in LEAST:
    done = ran(args[1], args[2:])
elif not args:
    apple()
    android()
    left_out()
    coverage()
    done = "every test is run by something"
else:
    sys.exit(__doc__)
for w in wrong:
    print("✗ " + w)
if wrong:
    sys.exit(1)
print(done)
