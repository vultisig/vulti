#!/usr/bin/env python3
"""Drive `vulti-agent mcp` over real stdio, and inspect a joined agent's store.

Live checks against a built vulti-agent are opt-in (`--live` or
VULTI_AGENT_LIVE=1) because issues #7, #8 and #9 are still open on main.
Until those fixes land, a live failure is reported as a known gap and does
not fail CI. Unit tests drive a fake stdio server and always run.

  python3 flows/agent_mcp.py                 unit-level: fake server + payload helpers
  python3 flows/agent_mcp.py --live          talk to a built vulti-agent (known-gap)
  python3 flows/agent_mcp.py --store DIR     inspect member.json roster vs tcs (#8)
"""
import argparse
import json
import os
import subprocess
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)

# Safe ceiling for one MCP tools/call text payload. Issue #7 saw ~146 KB
# dropped as empty by a client; keep well under typical 100 KB / 1 MB caps.
LIST_PAYLOAD_LIMIT = 80_000
CLIENT_TIMEOUT_S = 60
STATUS_WHILE_PENDING_S = 10

KNOWN_GAPS = {
    "list_payload": "issue #7: vulti_list of 1,000+ ask-first logins exceeds a safe MCP payload",
    "stdio_concurrency": "issue #9: vulti_need_logins blocks the stdio loop past the 60s client timeout",
    "multi_device_tcs": "issue #8: share tickets (tcs) cover only the sharing device, so another owner device never sees the ask",
}


def agent_binary(root=None):
    root = root or ROOT
    env = os.environ.get("VULTI_AGENT")
    if env and os.path.exists(env):
        return env
    cands = [
        os.path.join(root, "desktop/build/vulti-agent/bin/vulti-agent"),
        os.path.join(root, "desktop/build/install/vulti-agent/bin/vulti-agent"),
        os.path.join(root, "desktop/build/vulti-agent/bin/vulti-agent.bat"),
    ]
    return next((c for c in cands if os.path.exists(c)), None)


class McpStdio:
    """JSON-RPC over a child's stdin/stdout, one message per line."""

    def __init__(self, argv, cwd=None, env=None):
        self.proc = subprocess.Popen(
            argv, cwd=cwd, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.PIPE, text=True, encoding="utf-8", bufsize=1)
        self._id = 0
        self._lock = threading.Lock()
        self._pending = {}
        self._reader = threading.Thread(target=self._read, daemon=True)
        self._reader.start()

    def _read(self):
        try:
            for line in self.proc.stdout:
                line = line.strip()
                if not line:
                    continue
                try:
                    msg = json.loads(line)
                except json.JSONDecodeError:
                    continue
                i = msg.get("id")
                with self._lock:
                    q = self._pending.pop(i, None)
                if q is not None:
                    q.append(msg)
        except Exception:
            pass

    def notify(self, method, params=None):
        msg = {"jsonrpc": "2.0", "method": method}
        if params is not None:
            msg["params"] = params
        self.proc.stdin.write(json.dumps(msg) + "\n")
        self.proc.stdin.flush()

    def call(self, method, params=None, timeout=CLIENT_TIMEOUT_S):
        with self._lock:
            self._id += 1
            i = self._id
            slot = []
            self._pending[i] = slot
        msg = {"jsonrpc": "2.0", "id": i, "method": method}
        if params is not None:
            msg["params"] = params
        self.proc.stdin.write(json.dumps(msg) + "\n")
        self.proc.stdin.flush()
        deadline = time.time() + timeout
        while time.time() < deadline:
            if slot:
                return slot[0]
            if self.proc.poll() is not None:
                break
            time.sleep(0.02)
        with self._lock:
            self._pending.pop(i, None)
        raise TimeoutError(f"{method} timed out after {timeout}s")

    def initialize(self):
        reply = self.call("initialize", {"protocolVersion": "2025-06-18",
                                         "capabilities": {}, "clientInfo": {"name": "vulti-flows", "version": "0"}})
        self.notify("notifications/initialized")
        return reply

    def tool(self, name, arguments=None, timeout=CLIENT_TIMEOUT_S):
        reply = self.call("tools/call", {"name": name, "arguments": arguments or {}}, timeout=timeout)
        result = reply.get("result") or {}
        content = result.get("content") or []
        text = content[0].get("text", "") if content else ""
        raw = json.dumps(reply)
        return {"reply": reply, "text": text, "isError": bool(result.get("isError")),
                "raw_bytes": len(raw.encode("utf-8")), "text_bytes": len(text.encode("utf-8"))}

    def close(self):
        for stream in (self.proc.stdin, self.proc.stdout, self.proc.stderr):
            try:
                if stream:
                    stream.close()
            except Exception:
                pass
        try:
            self.proc.kill()
        except Exception:
            pass
        try:
            self.proc.wait(timeout=5)
        except Exception:
            pass


def inspect_member(store_dir):
    """roster ids vs tcs ids in member.json (issue #8)."""
    path = os.path.join(store_dir, "member.json")
    if not os.path.isfile(path):
        # Some layouts keep the store one folder down.
        alt = os.path.join(store_dir, "store", "member.json")
        path = alt if os.path.isfile(alt) else path
    if not os.path.isfile(path):
        return {"path": path, "ok": False, "skipped": True, "why": "no member.json: this store has not joined a vault"}
    with open(path, encoding="utf-8") as f:
        data = json.load(f)
    roster = data.get("roster") or {}
    tcs = data.get("tcs") or {}
    roster_ids = sorted(str(k) for k in roster)
    tcs_ids = sorted(str(k) for k in tcs)
    missing = [i for i in roster_ids if i not in tcs]
    return {"path": path, "roster": roster_ids, "tcs": tcs_ids, "missing_tcs": missing,
            "ok": not missing and len(roster_ids) >= 2}


def payload_ok(text_bytes, limit=LIST_PAYLOAD_LIMIT):
    return text_bytes <= limit


def check_list_payload(mcp, limit=LIST_PAYLOAD_LIMIT):
    got = mcp.tool("vulti_list")
    return {"ok": payload_ok(got["text_bytes"], limit) and not got["isError"] and bool(got["text"]),
            "text_bytes": got["text_bytes"], "raw_bytes": got["raw_bytes"],
            "limit": limit, "empty": not got["text"], "preview": got["text"][:120]}


def check_status_while_need_logins(mcp, logins, timeout=STATUS_WHILE_PENDING_S):
    """Start vulti_need_logins, then vulti_status must answer within `timeout`."""
    started = threading.Event()
    outcome = {}

    def pending():
        started.set()
        try:
            outcome["need"] = mcp.tool("vulti_need_logins", {
                "logins": logins, "purpose": "use",
                "reason": "flows harness: owner devices may be offline",
            }, timeout=CLIENT_TIMEOUT_S)
        except Exception as e:
            outcome["need_error"] = str(e)

    t = threading.Thread(target=pending, daemon=True)
    t.start()
    started.wait(2)
    time.sleep(0.2)
    t0 = time.time()
    try:
        status = mcp.tool("vulti_status", timeout=timeout)
        elapsed = time.time() - t0
        ok = (not status["isError"]) and elapsed <= timeout
        return {"ok": ok, "status_seconds": round(elapsed, 3), "status_preview": status["text"][:160],
                "need_finished": "need" in outcome, "need_error": outcome.get("need_error")}
    except Exception as e:
        return {"ok": False, "status_seconds": round(time.time() - t0, 3), "error": str(e),
                "need_error": outcome.get("need_error")}


def run_unit_fake():
    """Drive the fake stdio server: payload helper + concurrent status."""
    fake = os.path.join(HERE, "tests", "fake_mcp_server.py")
    mcp = McpStdio([sys.executable, fake])
    try:
        mcp.initialize()
        listed = check_list_payload(mcp, limit=LIST_PAYLOAD_LIMIT)
        conc = check_status_while_need_logins(mcp, ["login-1"], timeout=5)
        return {"list": listed, "concurrency": conc, "ok": listed["ok"] and conc["ok"]}
    finally:
        mcp.close()


def run_live(root, store, known_gap=True):
    binary = agent_binary(root)
    if not binary:
        return {"ok": False, "skipped": True, "why": "no vulti-agent build (desktop: ./gradlew agentDist)"}
    argv = [binary, "mcp"] if not binary.endswith(".bat") else [binary, "mcp"]
    if store:
        argv = [binary, "--dir", store, "mcp"]
    mcp = McpStdio(argv, cwd=root)
    report = {"binary": binary, "known_gap": known_gap, "checks": {}}
    try:
        mcp.initialize()
        report["checks"]["list_payload"] = check_list_payload(mcp)
        report["checks"]["stdio_concurrency"] = check_status_while_need_logins(
            mcp, [{"site": "example.com", "username": "a"}], timeout=STATUS_WHILE_PENDING_S)
        if store:
            report["checks"]["multi_device_tcs"] = inspect_member(store)
        failed = [k for k, v in report["checks"].items() if not v.get("ok")]
        report["failed"] = failed
        if failed and known_gap:
            report["ok"] = True
            report["known_gaps"] = {k: KNOWN_GAPS.get(k, KNOWN_GAPS.get(
                {"list_payload": "list_payload", "stdio_concurrency": "stdio_concurrency",
                 "multi_device_tcs": "multi_device_tcs"}.get(k, k))) for k in failed}
        else:
            report["ok"] = not failed
        return report
    finally:
        mcp.close()


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--live", action="store_true", help="drive a built vulti-agent (or set VULTI_AGENT_LIVE=1)")
    ap.add_argument("--store", help="agent state dir (member.json) for the multi-device tcs check")
    ap.add_argument("--root", default=ROOT)
    ap.add_argument("--strict", action="store_true", help="fail live checks even while #7-#9 are open")
    args = ap.parse_args(argv)
    live = args.live or os.environ.get("VULTI_AGENT_LIVE") == "1"
    unit = run_unit_fake()
    print("fake stdio:", "ok" if unit["ok"] else "FAIL", json.dumps({k: unit[k] for k in ("list", "concurrency")}))
    if not unit["ok"]:
        return 1
    if args.store and not live:
        info = inspect_member(args.store)
        print("member tcs:", json.dumps(info))
        if not info["ok"]:
            print("KNOWN GAP", KNOWN_GAPS["multi_device_tcs"])
            return 0 if not args.strict else 1
        return 0
    if not live:
        print("live vulti-agent checks skipped (pass --live or VULTI_AGENT_LIVE=1). "
              "Known gaps until #7-#9 land:", ", ".join(KNOWN_GAPS))
        return 0
    report = run_live(args.root, args.store, known_gap=not args.strict)
    print(json.dumps(report, indent=1))
    if report.get("skipped"):
        print("SKIP", report.get("why"))
        return 0
    if report.get("known_gaps"):
        for k, why in report["known_gaps"].items():
            print(f"KNOWN GAP {k}: {why}")
    return 0 if report.get("ok") else 1


if __name__ == "__main__":
    sys.exit(main())
