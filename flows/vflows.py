#!/usr/bin/env python3
"""Vulti user-flow harness: personas, the action graph, and the runner.

  python3 flows/vflows.py check                     the model is consistent (journeys legal, checks known, nothing dead)
  python3 flows/vflows.py personas                  the ten users and their journeys
  python3 flows/vflows.py tree [-p P03] [-d 3]      every action a user could take, as a tree (happy + bad)
  python3 flows/vflows.py paths [-p P03] -d 6       how many distinct action sequences exist up to a depth
  python3 flows/vflows.py coverage [-p P03]         action x platform: which level of check covers it, or GAP
  python3 flows/vflows.py plan -p P03 [--platform mac] [--scope journey|explore]
  python3 flows/vflows.py run  -p P03 [--platform mac] [--scope ...] [--allow-full] [--allow-net] [--dry-run]
  python3 flows/vflows.py report                    flows/out/report.html: tree, coverage, personas, graph
  python3 flows/vflows.py daily [--platform windows]  the day's least-recently-tested actions
  python3 flows/vflows.py status                    coverage from every ledger file
  python3 flows/vflows.py merge-ledger              write flows/out/ledger-merged.json
  python3 flows/vflows.py parity DIR [DIR ...]      visual parity across platform screenshots

Nothing runs a whole harness unless --allow-full; nothing needs the
internet unless --allow-net; manual checks are listed, never run.
"""
import argparse
import copy
import datetime
import html
import json
import os
import platform as pyplatform
import shutil
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import graph as G  # noqa: E402
from personas import PERSONAS, PERSONA_BY_ID  # noqa: E402
from platforms import ALL, CHECKS, PLATFORMS  # noqa: E402

ROOT = os.path.dirname(HERE)
OUT = os.path.join(HERE, "out")
LEVEL_RANK = {"device": 5, "ui": 4, "browser": 3, "engine": 2, "logic": 1}

# ------------------------------------------------------------------ exploration

def start_of(persona):
    return "start", dict(G.INITIAL_CONTEXT, devices=persona["devices"] if persona else 3)

def platforms_of(persona):
    return persona["platforms"] if persona else list(ALL)

def choices(state, ctx, plats):
    acts = [a for a in G.ACTIONS if G.available(a, state, ctx, plats)]
    return sorted(acts, key=lambda a: (a["kind"] != "happy", a["id"]))

def explore(persona=None, depth=None):
    """The tree of every action, each abstract node expanded once.

    Children of a node already expanded elsewhere are not repeated: the leaf
    says `seen` and names that node. So the tree is finite and still holds
    every (node, action) pair reachable for this user exactly once.
    """
    plats = platforms_of(persona)
    state, ctx = start_of(persona)
    expanded = {}
    counter = [0]

    def grow(state, ctx, d):
        k = G.key(state, ctx)
        counter[0] += 1
        node = {"n": counter[0], "state": state, "ctx": {k_: v for k_, v in ctx.items() if v}, "children": []}
        if k in expanded:
            node["seen"] = expanded[k]
            return node
        expanded[k] = node["n"]
        if depth is not None and d >= depth:
            node["more"] = True
            return node
        for a in choices(state, ctx, plats):
            s2, c2 = G.apply(a, state, ctx)
            child = grow(s2, c2, d + 1)
            child["action"] = a["id"]
            child["kind"] = a["kind"]
            node["children"].append(child)
        return node

    tree = grow(state, ctx, 0)
    return tree, expanded

def reachable_edges(persona=None):
    """Every (node key, action id) reachable for this user."""
    plats = platforms_of(persona)
    state, ctx = start_of(persona)
    seen, todo, edges = set(), [(state, ctx)], set()
    while todo:
        s, c = todo.pop()
        k = G.key(s, c)
        if k in seen:
            continue
        seen.add(k)
        for a in choices(s, c, plats):
            edges.add((k, a["id"]))
            todo.append(G.apply(a, s, c))
    return seen, edges

def situation_graph(persona):
    """Compact graph for the report: nodes [state index, "ctx"], out[i] = [action index, target node, ...]."""
    plats = platforms_of(persona)
    aidx = {a["id"]: i for i, a in enumerate(G.ACTIONS)}
    ids, nodes, out = {}, [], []

    def node(s, c):
        k = G.key(s, c)
        if k not in ids:
            ids[k] = len(nodes)
            nodes.append([G.STATES.index(s), " ".join(f"{k_}={v}" if v != 1 else k_ for k_, v in c.items()
                                                       if v and k_ != "devices")])
            out.append(None)
            todo.append((s, c))
        return ids[k]
    todo = []
    node(*start_of(persona))
    while todo:
        s, c = todo.pop()
        i = ids[G.key(s, c)]
        row = []
        for a in choices(s, c, plats):
            row += [aidx[a["id"]], node(*G.apply(a, s, c))]
        out[i] = row
    return {"nodes": nodes, "out": out}

def count_paths(persona, depth):
    plats = platforms_of(persona)
    memo = {}

    def n(s, c, d):
        if d == 0:
            return 1
        k = (G.key(s, c), d)
        if k not in memo:
            memo[k] = 1 + sum(n(*G.apply(a, s, c), d - 1) for a in choices(s, c, plats))
        return memo[k]
    return n(*start_of(persona), depth) - 1

def walk_journey(persona):
    state, ctx = start_of(persona)
    steps = []
    for aid in persona["journey"]:
        a = G.ACTION_BY_ID.get(aid)
        if a is None:
            return steps, f"unknown action {aid}"
        if not G.available(a, state, ctx, persona["platforms"]):
            return steps, f"{aid} is not possible in {state} with {G.key(state, ctx)}"
        state, ctx = G.apply(a, state, ctx)
        steps.append((a, state))
    return steps, None

# ------------------------------------------------------------------ coverage

def coverage_of(action, plat):
    """The strongest level of check covering this action on this platform."""
    levels = [CHECKS[c]["covers"][plat] for c in action["checks"] if plat in CHECKS[c]["covers"]]
    auto = [l for c in action["checks"] if plat in CHECKS[c]["covers"] and CHECKS[c]["cost"] != "manual"
            for l in [CHECKS[c]["covers"][plat]]]
    best_auto = max(auto, key=LEVEL_RANK.get) if auto else None
    manual = any(CHECKS[c]["cost"] == "manual" and plat in CHECKS[c]["covers"] for c in action["checks"])
    return best_auto, manual, levels

def coverage_rows(persona=None):
    plats = platforms_of(persona)
    rows = []
    for a in G.ACTIONS:
        if not any(p in plats for p in a["on"]):
            continue
        cells = {}
        for p in plats:
            if p not in a["on"]:
                cells[p] = "-"
                continue
            auto, manual, _ = coverage_of(a, p)
            if PLATFORMS[p]["status"] == "not-built":
                cells[p] = "NOT BUILT"
            elif auto:
                cells[p] = auto + ("+m" if manual else "")
            else:
                cells[p] = "manual" if manual else "GAP"
        rows.append((a, cells))
    return plats, rows

# ------------------------------------------------------------------ commands

def cmd_check(_):
    problems = []
    for a in G.ACTIONS:
        for c in a["checks"]:
            if c not in CHECKS:
                problems.append(f"{a['id']}: unknown check {c}")
        for p in a["on"]:
            if p not in PLATFORMS:
                problems.append(f"{a['id']}: unknown platform {p}")
        if not a["checks"]:
            problems.append(f"{a['id']}: no check at all")
    if len({a["id"] for a in G.ACTIONS}) != len(G.ACTIONS):
        problems.append("duplicate action ids")
    for p in PERSONAS:
        _, err = walk_journey(p)
        if err:
            problems.append(f"{p['id']} journey: {err}")
        for pl in p["platforms"]:
            if pl not in PLATFORMS:
                problems.append(f"{p['id']}: unknown platform {pl}")
    reached = set()
    for p in PERSONAS:
        reached |= {aid for _, aid in reachable_edges(p)[1]}
    for a in G.ACTIONS:
        if a["id"] not in reached:
            problems.append(f"{a['id']}: no persona can ever take it")
    for pl in PLATFORMS:
        if not any(pl in p["platforms"] for p in PERSONAS):
            problems.append(f"platform {pl}: no persona uses it")
    for line in problems:
        print("  PROBLEM  " + line)
    happy = sum(a["kind"] == "happy" for a in G.ACTIONS)
    print(f"{len(G.ACTIONS)} actions ({happy} happy, {len(G.ACTIONS) - happy} bad), "
          f"{len(PERSONAS)} personas, {len(PLATFORMS)} platforms, {len(CHECKS)} checks")
    print("model ok" if not problems else f"{len(problems)} problem(s)")
    return 1 if problems else 0

def cmd_personas(_):
    for p in PERSONAS:
        print(f"{p['id']} {p['name']} [{p['segment']}] devices={p['devices']} on {', '.join(p['platforms'])}")
        print(f"    {p['summary']}")
        steps, err = walk_journey(p)
        for a, st in steps:
            mark = "  " if a["kind"] == "happy" else "✗ "
            print(f"      {mark}{a['id']:<28} -> {st:<9} {a['label']}")
        if err:
            print("      !! " + err)
    return 0

def cmd_tree(args):
    persona = PERSONA_BY_ID[args.persona] if args.persona else None
    tree, expanded = explore(persona, args.depth)
    if args.json:
        print(json.dumps(tree, indent=1))
        return 0

    def show(node, indent):
        for ch in node["children"]:
            a = G.ACTION_BY_ID[ch["action"]]
            mark = "✓" if a["kind"] == "happy" else "✗"
            tail = f"  (seen: #{ch['seen']})" if "seen" in ch else ("  …" if ch.get("more") else "")
            print(f"{'  ' * indent}{mark} {a['id']} -> {ch['state']} #{ch['n']}{tail}")
            show(ch, indent + 1)
    who = f"{persona['id']} {persona['name']}" if persona else "every platform"
    print(f"# {who}: start #1")
    show(tree, 1)
    nodes, edges = reachable_edges(persona)
    print(f"# {len(nodes)} reachable nodes, {len(edges)} (node, action) edges in all")
    return 0

def cmd_paths(args):
    for p in ([PERSONA_BY_ID[args.persona]] if args.persona else PERSONAS):
        print(f"{p['id']} {p['name']:<12} {count_paths(p, args.depth):>14,} action sequences up to {args.depth} steps")
    return 0

def cmd_coverage(args):
    persona = PERSONA_BY_ID[args.persona] if args.persona else None
    plats, rows = coverage_rows(persona)
    w = 11
    print(f"{'action':<30}{'':2}" + "".join(f"{p[:w - 1]:<{w}}" for p in plats))
    gaps = {}
    for a, cells in rows:
        print(f"{a['id'][:29]:<30}{'✓ ' if a['kind'] == 'happy' else '✗ '}" + "".join(f"{cells[p]:<{w}}" for p in plats))
        for p, v in cells.items():
            if v in ("GAP", "manual", "NOT BUILT"):
                gaps.setdefault(p, []).append(a["id"])
    print()
    for p in plats:
        total = sum(1 for _, c in rows if c[p] != "-")
        auto = sum(1 for _, c in rows if c[p] not in ("-", "GAP", "manual", "NOT BUILT"))
        print(f"{p:<18} {auto:>3}/{total:<3} actions have an automated check"
              f"   ({len(gaps.get(p, []))} manual / gap / not built)")
    return 0

def scope_actions(persona, scope):
    if scope == "journey":
        return [G.ACTION_BY_ID[a] for a in dict.fromkeys(persona["journey"])]
    ids = sorted({aid for _, aid in reachable_edges(persona)[1]})
    return [G.ACTION_BY_ID[a] for a in ids]

def owns_apps_of(check, persona):
    """A check tied to an app (a Windows step for the Chromium extension) is only for users with that app."""
    apps = [p for p in CHECKS[check]["covers"] if PLATFORMS[p]["kind"] == "app"]
    return not apps or any(p in persona["platforms"] for p in apps)

def plan_for(persona, plat, scope):
    plats = [plat] if plat else persona["platforms"]
    wanted = {}
    for a in scope_actions(persona, scope):
        for c in a["checks"]:
            if not owns_apps_of(c, persona):
                continue
            covers = [p for p in plats if p in CHECKS[c]["covers"] and p in a["on"]]
            if covers:
                wanted.setdefault(c, {"actions": [], "platforms": set()})
                wanted[c]["actions"].append(a["id"])
                wanted[c]["platforms"].update(covers)
    return wanted

# ------------------------------------------------------------------ drivers

def _apple_binary(args):
    cands = [args.apple_harness, os.environ.get("VULTI_APPLE_HARNESS"),
             os.path.join(args.root, "apple/build/Build/Products/Debug/VultiHarness")]
    return next((c for c in cands if c and os.path.exists(c)), None)

def driver_ready(driver, args):
    """(ready, reason) for this machine."""
    if driver == "apple":
        if sys.platform != "darwin":
            return False, "the Apple harness runs on macOS"
        b = _apple_binary(args)
        return (True, b) if b else (False, "no VultiHarness build (apple/README.md; or --apple-harness PATH)")
    if driver == "android":
        missing = [t for t in ("kotlinc", "java") if not shutil.which(t)]
        lib_name = "libvulti_ffi.dylib" if sys.platform == "darwin" else (
            "vulti_ffi.dll" if sys.platform == "win32" else "libvulti_ffi.so")
        lib = os.path.join(args.root, "target/debug", lib_name)
        if missing:
            return False, "needs " + ", ".join(missing)
        if not os.path.exists(lib):
            return False, "needs the host core: cargo build -p vulti-ffi (and scripts/build-vulti-net.sh host)"
        return True, "android/engine-test/run.sh"
    if driver == "desktop":
        wrapper = "desktop/gradlew.bat" if sys.platform == "win32" else "desktop/gradlew"
        return (True, wrapper) if shutil.which("java") else (False, "needs a JDK 17")
    if driver == "extension":
        return (True, "node") if shutil.which("node") else (False, "needs node")
    if driver == "sites":
        if not shutil.which("node"):
            return False, "needs node"
        pf = os.environ.get("ProgramFiles", r"C:\Program Files")
        pf86 = os.environ.get("ProgramFiles(x86)", r"C:\Program Files (x86)")
        browsers = [os.environ.get("VULTI_BROWSER"), "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
                    "/Applications/Brave Browser.app/Contents/MacOS/Brave Browser", "/Applications/Chromium.app/Contents/MacOS/Chromium",
                    "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge", "/usr/bin/google-chrome", "/usr/bin/chromium",
                    os.path.join(pf, "Google", "Chrome", "Application", "chrome.exe"),
                    os.path.join(pf86, "Google", "Chrome", "Application", "chrome.exe"),
                    os.path.join(pf86, "Microsoft", "Edge", "Application", "msedge.exe"),
                    os.path.join(pf, "Microsoft", "Edge", "Application", "msedge.exe")]
        found = next((b for b in browsers if b and os.path.exists(b)), None)
        return (True, found) if found else (False, "needs a Chromium browser (Chrome, Brave, Chromium, Edge) or VULTI_BROWSER")
    if driver == "agent-mcp":
        if os.environ.get("VULTI_AGENT_LIVE") != "1":
            return False, "opt-in live agent checks (VULTI_AGENT_LIVE=1); issues #7-#9 are known gaps until those fixes land"
        binary = os.environ.get("VULTI_AGENT")
        if not binary:
            cands = [os.path.join(args.root, "desktop/build/vulti-agent/bin/vulti-agent"),
                     os.path.join(args.root, "desktop/build/install/vulti-agent/bin/vulti-agent")]
            binary = next((c for c in cands if os.path.exists(c)), None)
        return (True, binary) if binary else (False, "needs a vulti-agent build (cd desktop && ./gradlew agentDist)")
    if driver == "android-sites":
        if not (shutil.which("node") and shutil.which("adb")):
            return False, "needs node and adb"
        out = subprocess.run(["adb", "devices"], capture_output=True, text=True).stdout
        emus = [l.split()[0] for l in out.splitlines()[1:] if l.strip().endswith("device") and l.startswith("emulator-")]
        want = os.environ.get("VULTI_ANDROID_SERIAL")
        if not (want in emus if want else len(emus) == 1):
            return False, "needs one prepared Android emulator (or VULTI_ANDROID_SERIAL): flows/README.md \"Android Chrome\""
        return True, "adb " + (want or emus[0])
    return False, "manual"

def commands_for(wanted, args):
    """[(driver, [check ids], argv)] — one process per apple/android section, one each for desktop and extension."""
    by = {}
    for c in wanted:
        by.setdefault(CHECKS[c]["driver"], []).append(c)
    out = []
    for c in sorted(by.get("apple", [])):
        b = _apple_binary(args) or "apple/build/Build/Products/Debug/VultiHarness"
        argv = [b] + [a for a in CHECKS[c]["args"] if a]
        argv = [os.path.join(os.path.dirname(b), "Vulti.app/Contents/MacOS/vulti-native-host") if a == "@native-host" else a
                for a in argv]
        out.append(("apple", [c], argv))
    for c in sorted(by.get("android", [])):
        out.append(("android", [c], [os.path.join(args.root, "android/engine-test/run.sh")] + CHECKS[c]["args"]))
    if by.get("desktop"):
        desktop = os.path.join(args.root, "desktop")
        if sys.platform == "win32":
            argv = [os.path.join(desktop, "gradlew.bat"), "-p", desktop, "-q", "test"]
        else:
            argv = ["sh", "-c", '. scripts/env.sh && exec "$@"', "sh",
                    os.path.join(desktop, "gradlew"), "-p", desktop, "-q", "test"]
        for c in sorted(by["desktop"]):
            argv += ["--tests", "*." + CHECKS[c]["args"][0]]
        out.append(("desktop", sorted(by["desktop"]), argv))
    if by.get("extension"):
        out.append(("extension", sorted(by["extension"]),
                    ["node", os.path.join(HERE, "drivers/extension.mjs")] + sorted(CHECKS[c]["args"][0] for c in by["extension"])))
    if by.get("sites"):
        argv = ["node", os.path.join(HERE, "drivers/sites.mjs")]
        for c in sorted(by["sites"]):
            argv += ["--kind", CHECKS[c]["args"][0]]
        out.append(("sites", sorted(by["sites"]), argv))
    if by.get("android-sites"):
        argv = ["node", os.path.join(HERE, "drivers/android-sites.mjs")]
        for c in sorted(by["android-sites"]):
            argv += ["--kind", CHECKS[c]["args"][0]]
        out.append(("android-sites", sorted(by["android-sites"]), argv))
    if by.get("agent-mcp"):
        argv = [sys.executable, os.path.join(HERE, "agent_mcp.py"), "--live"]
        store = os.environ.get("VULTI_AGENT_DIR")
        if store:
            argv += ["--store", store]
        out.append(("agent-mcp", sorted(by["agent-mcp"]), argv))
    for c in sorted(by.get("manual", [])):
        out.append(("manual", [c], None))
    return out

def skip_reason(check_ids, args, argv=None):
    for a in argv or []:
        if a.endswith("vulti-native-host") and not os.path.exists(a):
            return "needs the Mac app's native host built beside the harness (apple/README.md)"
    costs = {CHECKS[c]["cost"] for c in check_ids}
    if "full" in costs and not args.allow_full:
        return "runs the whole harness (pass --allow-full)"
    if "net" in costs and not args.allow_net:
        return "needs the internet (pass --allow-net)"
    return None

def execute(driver, ids, argv, args, head, dry=False):
    """Run one automated command; its result dict, or None for a dry run."""
    ready, why = driver_ready(driver, args)
    skip = skip_reason(ids, args, argv) or (None if ready else why)
    shown = " ".join(argv)
    if skip:
        print(f"  SKIP    {head}\n          {skip}")
        return {"driver": driver, "checks": ids, "result": "skipped", "why": skip, "argv": argv}
    if dry:
        print(f"  WOULD   {head}\n          $ {shown}")
        return None
    print(f"  RUN     {head}\n          $ {shown}", flush=True)
    t0 = datetime.datetime.now()
    env = dict(os.environ, VULTI_EXTENSION_DIR=os.path.join(args.root, "extension"))
    try:
        p = subprocess.run(argv, cwd=args.root, capture_output=True, text=True, env=env,
                           encoding="utf-8", errors="replace",
                           timeout=getattr(args, "timeout", None) or None)
        ok, out = p.returncode == 0, p.stdout + p.stderr
    except subprocess.TimeoutExpired as e:
        ok, out = False, f"{(e.stdout or b'')!s}\ntimed out after {e.timeout}s"
    secs = (datetime.datetime.now() - t0).total_seconds()
    tail = out.strip().splitlines()[-8:]
    print(f"  {'PASS' if ok else 'FAIL'}    {secs:.1f}s")
    if not ok:
        for line in tail:
            print("          | " + line)
    return {"driver": driver, "checks": ids, "result": "pass" if ok else "fail",
            "seconds": round(secs, 1), "argv": argv, "tail": tail}

def cmd_plan(args, run=False):
    persona = PERSONA_BY_ID[args.persona]
    if args.platform and args.platform not in persona["platforms"]:
        print(f"{persona['id']} does not use {args.platform} (uses {', '.join(persona['platforms'])})")
        return 2
    wanted = plan_for(persona, args.platform, args.scope)
    cmds = commands_for(wanted, args)
    print(f"# {persona['id']} {persona['name']} — scope {args.scope}"
          f"{' on ' + args.platform if args.platform else ''}: {len(wanted)} checks in {len(cmds)} runs")
    results = []
    for driver, ids, argv in cmds:
        acts = sorted({a for c in ids for a in wanted[c]["actions"]})
        plats = sorted({p for c in ids for p in wanted[c]["platforms"]})
        head = f"[{driver}] {', '.join(ids)}  for {', '.join(plats)}  ({len(acts)} actions: {', '.join(acts[:6])}{'…' if len(acts) > 6 else ''})"
        if driver == "manual":
            print(f"  MANUAL  {head}\n          {CHECKS[ids[0]]['args'][0]} — on {CHECKS[ids[0]]['how']}")
            results.append({"driver": driver, "checks": ids, "result": "manual"})
            continue
        r = execute(driver, ids, argv, args, head, dry=not run or args.dry_run)
        if r:
            results.append(r)
    if run and not args.dry_run:
        os.makedirs(OUT, exist_ok=True)
        stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
        path = os.path.join(OUT, f"run-{persona['id']}-{stamp}.json")
        with open(path, "w", encoding="utf-8") as f:
            json.dump({"persona": persona["id"], "platform": args.platform, "scope": args.scope,
                       "host": pyplatform.platform(), "results": results}, f, indent=1)
        n = {k: sum(r["result"] == k for r in results) for k in ("pass", "fail", "skipped", "manual")}
        print(f"# {n['pass']} passed, {n['fail']} failed, {n['skipped']} skipped, {n['manual']} manual — {path}")
        return 1 if n["fail"] else 0
    return 0

# ------------------------------------------------------------------ daily explorer (daily.py)

def _ledger_write_path(args):
    """Where this run records: --ledger, else this machine's file under flows/ledger/."""
    import daily as D
    return args.ledger or D.default_write_path()

def _ledger_load(args):
    """Merged coverage, unless --ledger names one file."""
    import daily as D
    if args.ledger:
        return D.load(args.ledger)
    return D.load_merged()

def _ledger_save(args, path, ledger, before):
    """--ledger: that file, whole. Else only this run's changes, into this machine's file."""
    import daily as D
    if args.ledger:
        D.save(path, ledger)
    else:
        D.save(path, D.own_part(ledger, before, D.load(path)))

def _today(args):
    return args.date or datetime.date.today().isoformat()

def _route_lines(action_id, plat, rng):
    import daily as D
    persona, path = D.route(action_id, plat, rng)
    if persona is None:
        return None, ["(no persona can get there on this platform)"]
    lines, state, ctx = [], *start_of(persona)
    for i, aid in enumerate(path, 1):
        a = G.ACTION_BY_ID[aid]
        state, ctx = G.apply(a, state, ctx)
        lines.append(f"{i}. {a['label']} → {state}{'  (bad on purpose)' if a['kind'] == 'bad' else ''}")
    return persona, lines

def cmd_daily(args):
    import random
    import daily as D
    today = _today(args)
    rng = random.Random(args.seed or today)
    path = _ledger_write_path(args)
    ledger = _ledger_load(args)
    before = copy.deepcopy(ledger)

    # A whole-harness run and the internet checks join the day on their own once a week (--full-every, --net-every).
    full_ok = args.allow_full or D.due(ledger, "full", args.full_every, today)
    net_ok = args.allow_net or D.due(ledger, "net", args.net_every, today)
    args.allow_full, args.allow_net = full_ok, net_ok

    def runnable(c):
        spec = CHECKS[c]
        if spec["cost"] == "manual" or (spec["cost"] == "full" and not full_ok) \
                or (spec["cost"] == "net" and not net_ok):
            return False
        if args.simulate:
            return True
        if not driver_ready(spec["driver"], args)[0]:
            return False
        return not any(skip_reason([c], args, argv) for _, _, argv in commands_for({c: None}, args))

    platforms = args.platform or None
    if platforms:
        unknown = [p for p in platforms if p not in PLATFORMS]
        if unknown:
            print(f"unknown platform {', '.join(unknown)}; one of {', '.join(PLATFORMS)}")
            return 2
    picked, checks, manual, blocked, stuck = D.pick(
        ledger, today, rng, runnable, args.runs, args.pairs, args.manual, platforms)
    scope = f" on {', '.join(platforms)}" if platforms else ""
    print(f"# daily {today}{scope}: {len(picked)} pairs by {len(checks)} checks, {len(manual)} for a person or agent"
          f"{' (simulated)' if args.simulate else ' (dry run)' if args.dry_run else ''}")
    for action_id, plat, c in picked:
        st = D.state_of(ledger, action_id, plat, today)
        why = st["status"] if st["status"] != "pass" else f"last passed {st['age']}d ago"
        print(f"  {action_id:<34} {plat:<16} {c:<24} ({why})")

    results = {}
    for driver, ids, argv in commands_for({c: None for c in checks}, args):
        head = f"[{driver}] {', '.join(ids)}"
        if args.simulate:
            r = {"result": "pass"}
        else:
            r = execute(driver, ids, argv, args, head, dry=args.dry_run)
        if r is None:
            continue
        for c in ids:
            results[c] = r["result"]
            if r["result"] == "skipped":
                ledger["checks"].setdefault(c, {}).update(last_skip=today, skip_why=r.get("why", ""))
            else:
                extra = {"seconds": r.get("seconds")} if r["result"] == "pass" else {"tail": r.get("tail", [])}
                D.record_check(ledger, c, today, r["result"], **extra)

    # The day's sheet.
    lines = [f"# Vulti daily exploration, {today}" + (f" ({', '.join(platforms)})" if platforms else ""), ""]
    fails = [c for c, v in results.items() if v == "fail"]
    lines += [f"Automated: {sum(v == 'pass' for v in results.values())} checks passed, {len(fails)} failed, "
              f"{sum(v == 'skipped' for v in results.values())} skipped.", ""]
    for c in fails:
        lines += [f"- **FAILED {c}** (`{' '.join(CHECKS[c]['args'])}`)", "  ```", *("  " + t for t in ledger['checks'][c].get('tail', [])), "  ```"]
    if manual:
        lines += ["", "## To walk on the device", "",
                  "Follow each route from a fresh install (or from a state you already have that matches), "
                  "do the last step, compare with **Expect**, then record it.", ""]
    for n, (action_id, plat) in enumerate(manual, 1):
        a = G.ACTION_BY_ID[action_id]
        persona, route = _route_lines(action_id, plat, rng)
        _, man = D.checks_of(action_id, plat)
        lines += [f"### {n}. {a['label']} — {PLATFORMS[plat]['name']}"
                  + (f" (as {persona['id']} {persona['name']}, on {', '.join(persona['platforms'])})" if persona else ""), ""]
        lines += ["Route:", *("    " + r for r in route), f"    → **{a['label']}** ({'happy' if a['kind'] == 'happy' else 'bad on purpose'})", ""]
        lines += [f"Expect: {a['expect']}", ""]
        for c in man or [D.WALK_ON.get(plat)]:
            if c:
                lines += [f"Where: {CHECKS[c]['how']} — {CHECKS[c]['args'][0]}"]
        if not man and not D.checks_of(action_id, plat)[0]:
            lines += ["(No check covers this on this platform yet: this walk is its only test.)"]
        lines += ["", f"Record: `python3 flows/vflows.py record --action {action_id} --platform {plat} --result pass|fail --note \"...\"`", ""]
    if stuck:
        lines += ["", f"## Not runnable on this machine today ({len(stuck)})", "",
                  ", ".join(f"{a}@{p}" for a, p in stuck), ""]
    sheet = "\n".join(lines) + "\n"

    if args.dry_run and not args.simulate:
        print(sheet)
        return 0
    if args.simulate:
        for action_id, plat in manual:  # as if an agent walked the sheet and recorded each
            D.record_manual(ledger, action_id, plat, today, "pass", "simulated")
    ledger["days"] = (ledger["days"] + [{"date": today, "pairs": [[a, p, c] for a, p, c in picked],
                                         "results": results, "manual": manual}])[-365:]
    _ledger_save(args, path, ledger, before)
    os.makedirs(OUT, exist_ok=True)
    sheet_path = os.path.join(OUT, f"daily-{today}.md")
    with open(sheet_path, "w", encoding="utf-8") as f:
        f.write(sheet)
    if fails:
        print(f"  FAILED: {', '.join(fails)}")
    _print_status(D.summary(ledger, today), brief=True)
    print(f"# ledger {path}\n# sheet  {sheet_path}")
    return 1 if fails else 0

def cmd_record(args):
    import daily as D
    if (args.action, args.platform) not in set(D.pairs()):
        print(f"{args.action} on {args.platform} is not a pair any persona can reach")
        return 2
    path = _ledger_write_path(args)
    ledger = _ledger_load(args)
    before = copy.deepcopy(ledger)
    D.record_manual(ledger, args.action, args.platform, _today(args), args.result, args.note or "")
    _ledger_save(args, path, ledger, before)
    print(f"recorded {args.action}@{args.platform} {args.result} on {_today(args)}")
    return 0

def _print_status(s, brief=False):
    c = s["counts"]
    covered = c.get("pass", 0)
    total = s["pairs"] - c.get("blocked", 0)
    print(f"# coverage: {covered}/{total} pairs covered ({100 * covered // max(total, 1)}%), "
          f"{c.get('fail', 0)} failing, {c.get('never', 0)} never, {len(s['stale'])} older than 7 days, "
          f"{c.get('blocked', 0)} blocked (not built); device-level {c.get('device', 0)}/{c.get('device_total', 0)}")
    if brief:
        return
    for title, items in (("failing", s["failing"]), ("never covered, automated check exists", s["never_auto"]),
                         ("never covered, device-level check only", s["never_manual"]),
                         ("never covered, no check at all (walk it on the device)", s["never_gap"]),
                         ("older than 7 days", s["stale"])):
        if items:
            print(f"\n{title} ({len(items)}):")
            for i in range(0, len(items), 4):
                print("  " + "  ".join(f"{x:<38}" for x in items[i:i + 4]))

def cmd_status(args):
    import daily as D
    ledger = _ledger_load(args)
    _print_status(D.summary(ledger, _today(args)))
    if ledger["days"]:
        last = ledger["days"][-1]
        print(f"\nlast day {last['date']}: {len(last['pairs'])} pairs, "
              f"{sum(v == 'pass' for v in last['results'].values())}/{len(last['results'])} checks passed")
    return 0

# ------------------------------------------------------------------ report

def mermaid():
    edges = {}
    for a in G.ACTIONS:
        for f in a["from"]:
            t = f if a["to"] is G.SAME else a["to"]
            edges.setdefault((f, t, a["kind"]), []).append(a["id"])
    lines = ["stateDiagram-v2", "  [*] --> start"]
    for (f, t, kind), ids in sorted(edges.items()):
        label = f"{len(ids)} {'happy' if kind == 'happy' else 'bad'}" if f == t else ", ".join(ids[:3]) + ("…" if len(ids) > 3 else "")
        lines.append(f"  {f} --> {t}: {label}")
    lines.append("  gone --> [*]")
    return "\n".join(lines)

def cmd_report(_):
    data = {
        "generated": datetime.datetime.now().isoformat(timespec="seconds"),
        "platforms": PLATFORMS,
        "checks": {k: {**v, "covers": v["covers"]} for k, v in CHECKS.items()},
        "actions": [{**a, "to": a["to"] or "(same)"} for a in G.ACTIONS],
        "states": G.STATES,
        "personas": [],
        "trees": {},
        "coverage": {},
        "mermaid": mermaid(),
    }
    for p in PERSONAS:
        steps, _ = walk_journey(p)
        nodes, edges = reachable_edges(p)
        data["personas"].append({**p, "steps": [[a["id"], s] for a, s in steps],
                                 "reach": {"nodes": len(nodes), "edges": len(edges), "paths6": count_paths(p, 6)}})
        data["trees"][p["id"]] = situation_graph(p)
        plats, rows = coverage_rows(p)
        data["coverage"][p["id"]] = {"platforms": plats, "rows": [[a["id"], cells] for a, cells in rows]}
    plats, rows = coverage_rows(None)
    data["coverage"]["ALL"] = {"platforms": plats, "rows": [[a["id"], cells] for a, cells in rows]}
    os.makedirs(OUT, exist_ok=True)
    with open(os.path.join(HERE, "report.template.html"), encoding="utf-8") as f:
        page = f.read().replace("/*DATA*/null", json.dumps(data, separators=(",", ":")).replace("</", "<\\/"))
    path = os.path.join(OUT, "report.html")
    with open(path, "w", encoding="utf-8") as f:
        f.write(page)
    with open(os.path.join(OUT, "graph.mmd"), "w", encoding="utf-8") as f:
        f.write(data["mermaid"] + "\n")
    print(path)
    return 0

def cmd_merge_ledger(args):
    import daily as D
    ledger = D.load(args.ledger) if args.ledger else D.load_merged()
    os.makedirs(OUT, exist_ok=True)
    path = args.out or os.path.join(OUT, "ledger-merged.json")
    D.save(path, ledger)
    print(path)
    _print_status(D.summary(ledger, _today(args)), brief=True)
    return 0

def cmd_parity(args):
    import parity as P
    return P.main(args.dirs, out=args.out, threshold=args.threshold, names=args.names)

# ------------------------------------------------------------------ main

def main():
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        sys.stderr.reconfigure(encoding="utf-8", errors="replace")
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("check")
    sub.add_parser("personas")
    t = sub.add_parser("tree"); t.add_argument("-p", "--persona"); t.add_argument("-d", "--depth", type=int, default=3)
    t.add_argument("--json", action="store_true")
    pa = sub.add_parser("paths"); pa.add_argument("-p", "--persona"); pa.add_argument("-d", "--depth", type=int, default=6)
    c = sub.add_parser("coverage"); c.add_argument("-p", "--persona")
    for name in ("plan", "run"):
        s = sub.add_parser(name)
        s.add_argument("-p", "--persona", required=True)
        s.add_argument("--platform")
        s.add_argument("--scope", choices=("journey", "explore"), default="journey")
        s.add_argument("--allow-full", action="store_true")
        s.add_argument("--allow-net", action="store_true")
        s.add_argument("--dry-run", action="store_true")
        s.add_argument("--apple-harness")
        s.add_argument("--root", default=ROOT,
                       help="the checkout whose builds and sources the checks use (default: this one; a fresh worktree has no native builds)")
    sub.add_parser("report")
    ml = sub.add_parser("merge-ledger", help="merge flows/ledger.json and flows/ledger/*.json")
    ml.add_argument("--ledger", help="merge this file only (default: every ledger file)")
    ml.add_argument("--out", help="default flows/out/ledger-merged.json")
    ml.add_argument("--date", help="today, as YYYY-MM-DD")
    pr = sub.add_parser("parity", help="compare canonical screenshots across platforms")
    pr.add_argument("dirs", nargs="+", help="directories of platform screenshots")
    pr.add_argument("--out", default=os.path.join(OUT, "parity"), help="where to write side-by-side, diffs, summary")
    pr.add_argument("--threshold", type=float, default=0.02, help="fraction of pixels that may differ (default 0.02)")
    pr.add_argument("--names", nargs="*", help="canonical screens to compare (default: the shared set)")
    d = sub.add_parser("daily", help="the day's least-recently-tested actions: run them, record them, write the sheet")
    d.add_argument("--runs", type=int, default=10, help="most check runs today (desktop and extension count once each)")
    d.add_argument("--pairs", type=int, default=40, help="most (action, platform) pairs aimed at today")
    d.add_argument("--manual", type=int, default=5, help="device-level pairs put on the sheet for a person or agent")
    d.add_argument("--seed", help="random seed (default: the date, so a day can be replayed)")
    d.add_argument("--simulate", action="store_true", help="record every picked check, and the sheet's walks, as passed without running anything")
    d.add_argument("--timeout", type=int, default=1800, help="seconds before one check run is a failure")
    d.add_argument("--full-every", type=int, default=7, help="add the whole-harness runs when none ran for this many days (0: only with --allow-full)")
    d.add_argument("--net-every", type=int, default=7, help="the same for checks that need the internet")
    d.add_argument("--platform", action="append",
                   help="limit the day to this surface (repeatable: mac, iphone, safari-ext-mac, ...)")
    r = sub.add_parser("record", help="record a device-level walk of one action on one platform")
    r.add_argument("--action", required=True)
    r.add_argument("--platform", required=True)
    r.add_argument("--result", required=True, choices=("pass", "fail", "skipped"),
                   help="skipped: this machine could not do the walk (no signing team, no /dev/kvm, no Windows Hello); say why in --note")
    r.add_argument("--note")
    st = sub.add_parser("status", help="coverage so far, from the ledger")
    for s in (d, r, st):
        s.add_argument("--ledger", help="one ledger file (default: merge flows/ledger.json and flows/ledger/*.json; writes go to flows/ledger/<host>.json)")
        s.add_argument("--date", help="today, as YYYY-MM-DD (to replay or simulate)")
    for flag in ("--allow-full", "--allow-net", "--dry-run"):
        d.add_argument(flag, action="store_true")
    d.add_argument("--apple-harness")
    d.add_argument("--root", default=ROOT)
    args = ap.parse_args()
    if getattr(args, "persona", None) and args.persona not in PERSONA_BY_ID:
        ap.error(f"unknown persona {args.persona}; one of {', '.join(PERSONA_BY_ID)}")
    if args.cmd == "plan":
        return cmd_plan(args, run=False)
    if args.cmd == "run":
        return cmd_plan(args, run=True)
    return {"check": cmd_check, "personas": cmd_personas, "tree": cmd_tree, "paths": cmd_paths,
            "coverage": cmd_coverage, "report": cmd_report, "daily": cmd_daily,
            "record": cmd_record, "status": cmd_status, "merge-ledger": cmd_merge_ledger,
            "parity": cmd_parity}[args.cmd](args)

if __name__ == "__main__":
    sys.exit(main())
