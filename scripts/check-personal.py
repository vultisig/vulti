#!/usr/bin/env python3
"""Stops real personal data and secrets from being committed.

    python3 scripts/check-personal.py            every tracked file (CI runs this)
    python3 scripts/check-personal.py --staged   only what is about to be committed
    python3 scripts/check-personal.py --test     its own check

Finds Medicare and payment card numbers with a valid check digit, passport
lines, private keys, access tokens and home folder paths. Samples must be made
up and fail their check digit, or be in SAMPLES. It never prints what it found,
only the file, line and kind, so CI logs stay clean.

It cannot tell a real name, address, licence number or birth date from a made-up
one: never paste text scanned from a real card into code, comments or tests.
Words only you should see (your bank, your Wi-Fi) go one to a line in
.git/info/private-words, which git never commits; the check then finds those too.
"""
import os
import re
import subprocess
import sys

# Published test cards, and numbers made up for the tests.
SAMPLES = {
    "4111111111111111", "4242424242424242", "4000056655665556", "5555555555554444", "5105105105105100",
    "378282246310005", "371449635398431", "6011111111111117", "3530111333300000", "2223003122003222",
    "5500000000000004", "2221000000000009", "6011000000000004", "6200000000000005", "4000000000000002",
}
SAMPLE_MRZ = ("ERIKSSON<<ANNA", "L898902C", "D231458907", "UTO")  # ICAO 9303's own specimens
SKIP = re.compile(r"(\.lock|lock\.json|\.svg|\.pbxproj|gradlew|gradlew\.bat)$|^bindings/|^verification/|^scripts/check-personal\.py$")
TOKENS = re.compile(
    r"gh[pousr]_[A-Za-z0-9]{30,}|github_pat_\w{40,}|AKIA[0-9A-Z]{16}|AIza[\w-]{35}|xox[baprs]-[\w-]{20,}"
    r"|tskey-[\w-]{20,}|\bsk-[\w-]{24,}|PRIVATE KEY(?: BLOCK)?-----(?:\\n)?[A-Za-z0-9+/=]{60,}"
    r"|^\s*-----BEGIN [A-Z ]*PRIVATE KEY(?: BLOCK)?-----\s*$|^PuTTY-User-Key-File-"  # a key file, one line at a time
)
HOME = re.compile(r"/Users/(?!Shared\b|Public\b|you\b|me\b|name\b)[a-z][\w.-]*/|/private/tmp/claude"
                  r"|/home/(?!ann\b|you\b|user\b|me\b|name\b|runner\b)[a-z][\w.-]*/"
                  r"|(?i:[a-z]:\\{1,2}Users\\{1,2}(?!Public\b|ann\b|you\b|user\b|me\b|name\b|runneradmin\b)[a-z][\w.-]*\\)")
MEDICARE = re.compile(r"(?<![\w.])([2-6]\d{3}) (\d{5}) (\d)(?!\d)|(?<![\w.])([2-6]\d{3})-(\d{5})-(\d)(?!\d)")
CARD = re.compile(r"(?<![\w.])(?:\d{4}[ -]\d{4}[ -]\d{4}[ -]\d{4}|3\d{3}[ -]\d{6}[ -]\d{5}|[3-6]\d{14,15})(?!\w)")
MRZ = re.compile(r"[A-Z0-9<]{28,}")
PRIVATE = None  # the words in .git/info/private-words, if there are any


def medicare(d):
    return sum(int(a) * w for a, w in zip(d, (1, 3, 7, 9, 1, 3, 7, 9))) % 10 == int(d[8])


def luhn(d):
    s = [int(c) for c in reversed(d)]
    return (sum(s[::2]) + sum(sum(divmod(2 * c, 10)) for c in s[1::2])) % 10 == 0


def kinds(line):
    for m in MEDICARE.finditer(line):
        if medicare("".join(g for g in m.groups() if g)):
            yield "Medicare number"
    for m in CARD.finditer(line):
        d = re.sub(r"\D", "", m.group(0))
        if d not in SAMPLES and len(set(d)) > 2 and luhn(d):
            yield "payment card number"
    for m in MRZ.finditer(line):
        if "<<" in m.group(0) and re.search(r"[A-Z0-9]{4}", m.group(0)) and not any(s in m.group(0) for s in SAMPLE_MRZ):
            yield "passport or ID line"
    if TOKENS.search(line):
        yield "key or token"
    if HOME.search(line):
        yield "home folder path"
    if PRIVATE and PRIVATE.search(line):
        yield "private name"


def git(*a):
    return subprocess.run(["git", *a], check=True, capture_output=True).stdout


def private_words(text):
    words = [w.strip() for w in text.splitlines() if w.strip() and not w.startswith("#")]
    return re.compile(r"(?<![a-z0-9])(?:" + "|".join(map(re.escape, words)) + r")(?![a-z0-9])", re.I) if words else None


def lines(staged):
    if staged:
        f, n = None, 0
        for l in git("diff", "--cached", "-U0", "--no-color", "--no-ext-diff").decode(errors="replace").splitlines():
            if l.startswith("+++ "):
                f = l[6:]
            elif l.startswith("@@"):
                n = int(re.search(r"\+(\d+)", l).group(1)) - 1
            elif l.startswith("+"):
                n += 1
                yield f, n, l[1:]
        return
    names = [f for f in git("ls-files", "-z").decode().split("\0") if f and not SKIP.search(f)]
    ask = "".join(f":{f}\n" for f in names).encode()
    out = subprocess.run(["git", "cat-file", "--batch"], input=ask, check=True, capture_output=True).stdout
    at = 0
    for f in names:
        end = out.index(b"\n", at)
        size = int(out[at:end].split()[-1])
        data = out[end + 1:end + 1 + size]
        at = end + size + 2
        if b"\0" not in data[:8000]:
            for n, l in enumerate(data.decode(errors="replace").splitlines(), 1):
                yield f, n, l


def self_test():
    d = "20000000"  # made up; the check digit is worked out here, so no valid number is written down
    good = d + str(sum(int(a) * w for a, w in zip(d, (1, 3, 7, 9, 1, 3, 7, 9))) % 10) + "1"
    assert list(kinds(f"x {good[:4]} {good[4:9]} {good[9]}, IRN 1")) == ["Medicare number"]
    assert not list(kinds("1234 56789 0, IRN 1"))
    assert not list(kinds("4242 4242 4242 4242"))
    assert list(kinds("4929 0000 0000 000" + next(str(c) for c in range(10) if luhn("492900000000000" + str(c))))) == ["payment card number"]
    assert list(kinds("-----BEGIN OPENSSH " + "PRIVATE KEY-----")) == ["key or token"]
    assert not list(kinds('hint: "-----BEGIN OPENSSH PRIVATE KEY-----",'))
    assert list(kinds("/home/" + "sam/x")) == list(kinds("C:\\Users\\" + "Sam\\x")) == ["home folder path"]
    assert list(kinds("P<AUS" + "SAMPLE<<ALEX" + "<" * 20)) == ["passport or ID line"]
    global PRIVATE
    PRIVATE = private_words("# mine\nExample Bank\n\n")
    assert list(kinds("the example bank login")) == ["private name"] and not list(kinds("example banking"))
    assert private_words("# none\n") is None
    print("check-personal: ok")


if "--test" in sys.argv:
    self_test()
    sys.exit(0)
try:
    with open(os.path.join(git("rev-parse", "--git-common-dir").decode().strip(), "info", "private-words"), encoding="utf-8") as w:
        PRIVATE = private_words(w.read())
except FileNotFoundError:
    pass
bad = 0
for f, n, l in lines("--staged" in sys.argv):
    if f and not SKIP.search(f):
        for k in kinds(l):
            bad += 1
            print(f"{f}:{n}: looks like a real {k}")
if bad:
    sys.exit(f"{bad} found. Use made-up values, or add a published sample to SAMPLES in scripts/check-personal.py.")
