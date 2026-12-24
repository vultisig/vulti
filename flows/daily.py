"""The daily explorer: a different handful of user actions each day, the
least recently tested first, until every action has been tested on every
platform that has it, and then round again.

The unit of coverage is a *pair*: one action on one platform (ext_fill_one
on chrome-ext). A pair is covered when one of its checks passed: a check
exercises every pair it is mapped to, so one Apple section run covers its
pairs on both the Mac and the iPhone.

Each day:
  1. rank the pairs: never covered, then failing, then the oldest pass,
     ties broken at random (seeded by the date, so a day can be replayed);
  2. take pairs in that order while the day's run budget lasts, choosing
     for each the check of it that ran longest ago;
  3. find each pair's route: a persona who has that platform, picked at
     random among those who can get there, and the shortest sequence of
     actions from "not installed" to a point where the action is possible;
  4. run the chosen checks once each and write the results to the ledger;
  5. write the day's sheet: what ran, what failed, and the manual pairs
     (device-level, or with no automated check) for an agent or a person
     to walk by their route, recording each with `vflows.py record`.

The ledger holds, per check, its last run and result and a short history;
per manual pair, the same; and one line per day.

Parallel daily runs on macOS, Ubuntu and Windows used to edit the single
`flows/ledger.json` and collide. Each machine now writes its own file under
`flows/ledger/` (`macos.json`, `ubuntu.json`, `windows.json`). Readers merge
every `flows/ledger/*.json` with any leftover `flows/ledger.json`, so
coverage is the union and no recorded result is dropped.
"""
import collections
import datetime
import json
import os
import random
import sys

import graph as G
from personas import PERSONAS
from platforms import CHECKS, PLATFORMS

HISTORY = 30  # results kept per check / manual pair

HERE = os.path.dirname(os.path.abspath(__file__))
LEGACY_LEDGER = os.path.join(HERE, "ledger.json")
LEDGER_DIR = os.path.join(HERE, "ledger")

# ------------------------------------------------------------------ ledger

def empty_ledger():
    return {"version": 1, "checks": {}, "manual": {}, "days": []}

def host_ledger_name(platform=None):
    """macos / ubuntu / windows: the file this machine's daily run writes."""
    p = platform if platform is not None else sys.platform
    if p == "darwin":
        return "macos"
    if p == "win32":
        return "windows"
    return "ubuntu"

def default_write_path(platform=None):
    os.makedirs(LEDGER_DIR, exist_ok=True)
    return os.path.join(LEDGER_DIR, host_ledger_name(platform) + ".json")

def ledger_paths(directory=None, legacy=None):
    """Every ledger file to merge: leftover ledger.json, then flows/ledger/*.json."""
    directory = LEDGER_DIR if directory is None else directory
    legacy = LEGACY_LEDGER if legacy is None else legacy
    paths = []
    if legacy and os.path.isfile(legacy):
        paths.append(legacy)
    if directory and os.path.isdir(directory):
        for name in sorted(os.listdir(directory)):
            if name.endswith(".json") and not name.endswith(".tmp"):
                paths.append(os.path.join(directory, name))
    return paths

def load(path):
    if path and os.path.exists(path):
        with open(path, encoding="utf-8") as f:
            data = json.load(f)
        data.setdefault("version", 1)
        data.setdefault("checks", {})
        data.setdefault("manual", {})
        data.setdefault("days", [])
        return data
    return empty_ledger()

def save(path, ledger):
    folder = os.path.dirname(path)
    if folder:
        os.makedirs(folder, exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(ledger, f, indent=1, sort_keys=True)
    os.replace(tmp, path)

def _later(a, b):
    """The entry whose `last` day is later. On the same day a failure wins
    (several machines run the same check: one machine's pass must not hide
    another's failure); otherwise b (the later file)."""
    if not a:
        return dict(b) if b else {}
    if not b:
        return dict(a)
    da, db = a.get("last") or "", b.get("last") or ""
    if da == db and (a.get("result") == "fail") != (b.get("result") == "fail"):
        return dict(a) if a.get("result") == "fail" else dict(b)
    return dict(b) if db >= da else dict(a)

def own_part(merged, before, own):
    """What this run changed in `merged` (read from every file, snapshot
    `before`), written onto this machine's own ledger `own`: other
    machines' results stay in their own files."""
    for k in ("checks", "manual"):
        for key, entry in merged[k].items():
            if before[k].get(key) != entry:
                own[k][key] = entry
    own["days"] = own["days"] + [d for d in merged["days"] if d not in before["days"] and d not in own["days"]]
    return own

def _merge_entry(a, b):
    if not a:
        return dict(b)
    if not b:
        return dict(a)
    out = _later(a, b)
    hist, seen = [], set()
    for src in (a, b):
        for row in src.get("history") or []:
            key = tuple(row) if isinstance(row, list) else row
            if key not in seen:
                seen.add(key)
                hist.append(row)
    hist.sort(key=lambda row: row[0] if row else "")
    out["history"] = hist[-HISTORY:]
    passes = [e.get("last_pass") for e in (a, b) if e.get("last_pass")]
    if passes:
        out["last_pass"] = max(passes)
    return out

def merge_ledgers(ledgers):
    """Union of several ledgers. Later `last` wins per check / manual pair."""
    out = empty_ledger()
    days, seen_days = [], set()
    for led in ledgers:
        if not led:
            continue
        for key, entry in (led.get("checks") or {}).items():
            out["checks"][key] = _merge_entry(out["checks"].get(key), entry)
        for key, entry in (led.get("manual") or {}).items():
            out["manual"][key] = _merge_entry(out["manual"].get(key), entry)
        for day in led.get("days") or []:
            stamp = json.dumps(day, sort_keys=True)
            if stamp not in seen_days:
                seen_days.add(stamp)
                days.append(day)
    days.sort(key=lambda d: d.get("date") or "")
    out["days"] = days[-365:]
    return out

def load_merged(directory=None, legacy=None):
    paths = ledger_paths(directory, legacy)
    if not paths:
        return empty_ledger()
    return merge_ledgers(load(p) for p in paths)

def _note(entry, day, result, **extra):
    entry["last"] = day
    entry["result"] = result
    if result == "pass":
        entry["last_pass"] = day
    entry.update(extra)
    entry["history"] = (entry.get("history", []) + [[day, result]])[-HISTORY:]

def record_check(ledger, check, day, result, **extra):
    _note(ledger["checks"].setdefault(check, {}), day, result, **extra)

def record_manual(ledger, action, plat, day, result, note=""):
    _note(ledger["manual"].setdefault(f"{action}|{plat}", {}), day, result, note=note)

# ------------------------------------------------------------------ pairs

def pairs():
    """Every (action, platform) some persona can reach. Not-built platforms are included, as blocked."""
    from vflows import reachable_edges
    global _pairs
    if _pairs is None:
        reach = collections.defaultdict(set)  # action -> platforms some persona reaches it on
        for p in PERSONAS:
            # Whether an action is possible depends on the platform only through `on`, so an
            # action this persona reaches is reached on each of their platforms that has it.
            for aid in {aid for _, aid in reachable_edges(p)[1]}:
                reach[aid] |= set(G.ACTION_BY_ID[aid]["on"]) & set(p["platforms"])
        _pairs = [(a["id"], plat) for a in G.ACTIONS for plat in a["on"] if plat in reach[a["id"]]]
    return _pairs

_pairs = None

def checks_of(action_id, plat):
    a = G.ACTION_BY_ID[action_id]
    on = [c for c in a["checks"] if plat in CHECKS[c]["covers"]]
    return ([c for c in on if CHECKS[c]["cost"] != "manual"], [c for c in on if CHECKS[c]["cost"] == "manual"])

def _days(a, b):
    return (datetime.date.fromisoformat(b) - datetime.date.fromisoformat(a)).days

def state_of(ledger, action_id, plat, today):
    """{'status': never|fail|pass|blocked, 'age': days since covered, 'device': ...} for one pair."""
    if PLATFORMS[plat]["status"] == "not-built":
        return {"status": "blocked", "age": None, "device": None}
    auto, manual = checks_of(action_id, plat)
    results = [ledger["checks"].get(c, {}) for c in auto]
    m = ledger["manual"].get(f"{action_id}|{plat}", {})
    if m:
        results.append(m)
    passes = [r["last_pass"] for r in results if r.get("last_pass")]
    if any(r.get("result") == "fail" for r in results):
        status = "fail"
    elif passes:
        status = "pass"
    else:
        status = "never"
    return {"status": status, "age": _days(max(passes), today) if passes else None,
            "device": m.get("last_pass") if manual else "n/a", "auto": bool(auto), "manual": bool(manual)}

# ------------------------------------------------------------------ routes

_bfs = {}

def _persona_bfs(persona):
    """BFS from "not installed": [(state, ctx, path of action ids)] in order of distance."""
    if persona["id"] not in _bfs:
        from vflows import choices, start_of
        s0, c0 = start_of(persona)
        seen, order = {G.key(s0, c0)}, []
        q = collections.deque([(s0, c0, [])])
        while q:
            s, c, path = q.popleft()
            order.append((s, c, path))
            for a in choices(s, c, persona["platforms"]):
                s2, c2 = G.apply(a, s, c)
                k = G.key(s2, c2)
                if k not in seen:
                    seen.add(k)
                    q.append((s2, c2, path + [a["id"]]))
        _bfs[persona["id"]] = order
    return _bfs[persona["id"]]

def route(action_id, plat, rng):
    """(persona, [action ids leading there], ) or (None, None) — the target action is not in the list."""
    a = G.ACTION_BY_ID[action_id]
    options = []
    for p in PERSONAS:
        if plat not in p["platforms"]:
            continue
        for s, c, path in _persona_bfs(p):
            if G.available(a, s, c, [plat]):
                options.append((p, path))
                break
    if not options:
        return None, None
    # Shorter routes are likelier, but any persona who gets there can be picked.
    weights = [1 / (1 + len(path)) for _, path in options]
    return rng.choices(options, weights)[0]

# ------------------------------------------------------------------ the day

def pick(ledger, today, rng, runnable, budget_runs, max_pairs, manual_n, platforms=None):
    """Choose the day's pairs. runnable(check) -> bool (driver ready, cost allowed).
    platforms: if given, only those surfaces (e.g. mac, iphone)."""
    rank = {"never": 0, "fail": 1, "pass": 2}
    auto_q, manual_q, blocked, stuck = [], [], [], []
    wanted = set(platforms) if platforms else None
    for action_id, plat in pairs():
        if wanted is not None and plat not in wanted:
            continue
        st = state_of(ledger, action_id, plat, today)
        if st["status"] == "blocked":
            blocked.append((action_id, plat))
            continue
        auto, manual = checks_of(action_id, plat)
        ok = [c for c in auto if runnable(c)]
        tie = rng.random()
        if ok:
            age = st["age"] if st["age"] is not None else 10 ** 6
            auto_q.append(((rank[st["status"]], -age, tie), action_id, plat, ok))
        if manual or not auto:
            # A device-level check, or no check at all on this platform (a gap: only a walk on the device covers it).
            # Never walked first (those nothing automated covers before them), then the oldest walk.
            d = st["device"] if manual else ledger["manual"].get(f"{action_id}|{plat}", {}).get("last_pass")
            uncovered = st["status"] != "pass"
            manual_q.append(((0 if not d else 1, 0 if uncovered else 1, _days(today, d) if d else 0, tie), action_id, plat))
        elif not ok and st["status"] != "pass":
            stuck.append((action_id, plat))  # automated only, and none of its checks can run on this machine today
    auto_q.sort()
    manual_q.sort()

    chosen_checks, picked = [], []

    def runs(checks):
        n = 0
        groups = set()
        for c in checks:
            d = CHECKS[c]["driver"]
            if d in ("desktop", "extension", "sites", "android-sites"):
                groups.add(d)
            else:
                n += 1
        return n + len(groups)

    for _, action_id, plat, ok in auto_q:
        if len(picked) >= max_pairs:
            break
        # Its check that ran longest ago (never first).
        best = min(ok, key=lambda c: (ledger["checks"].get(c, {}).get("last", ""), rng.random()))
        if best not in chosen_checks and runs(chosen_checks + [best]) > budget_runs:
            continue
        if best not in chosen_checks:
            chosen_checks.append(best)
        picked.append((action_id, plat, best))
    return picked, chosen_checks, [(a, p) for _, a, p in manual_q[:manual_n]], blocked, stuck

def summary(ledger, today):
    counts = collections.Counter()
    never_auto, never_manual, never_gap, failing, stale = [], [], [], [], []
    every = pairs()
    for action_id, plat in every:
        st = state_of(ledger, action_id, plat, today)
        counts[st["status"]] += 1
        if st["status"] == "never":
            if st["auto"]:
                never_auto.append(f"{action_id}@{plat}")
            elif st["manual"]:
                never_manual.append(f"{action_id}@{plat}")
            else:
                never_gap.append(f"{action_id}@{plat}")
        if st["status"] == "fail":
            failing.append(f"{action_id}@{plat}")
        if st["status"] == "pass" and st["age"] is not None and st["age"] > 7:
            stale.append(f"{action_id}@{plat}")
        if st.get("manual") and st.get("device") not in (None, "n/a"):
            counts["device"] += 1
        if st.get("manual"):
            counts["device_total"] += 1
    return {"pairs": len(every), "counts": dict(counts), "never_auto": never_auto,
            "never_manual": never_manual, "never_gap": never_gap, "failing": failing, "stale": stale}

# The device to walk a pair on when no check names one (a gap).
WALK_ON = {"mac": "manual.mac_ui", "iphone": "manual.iphone_sim", "android": "manual.android_ui",
           "windows": "manual.win", "linux": "manual.linux", "chrome-ext": "manual.mac_ui",
           "safari-ext-mac": "manual.safari_mac", "android-browser": "manual.android_autofill"}

def last_run_of_cost(ledger, cost):
    """The latest day any check of this cost ran (pass or fail), or None."""
    days = [v.get("last") for c, v in ledger["checks"].items() if c in CHECKS and CHECKS[c]["cost"] == cost and v.get("last")]
    return max(days) if days else None

def due(ledger, cost, every, today):
    """A full / net run is due when none has run for `every` days (0: never on its own)."""
    if every <= 0:
        return False
    last = last_run_of_cost(ledger, cost)
    return last is None or _days(last, today) >= every
