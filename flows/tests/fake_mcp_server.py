#!/usr/bin/env python3
"""A tiny MCP stdio server for harness unit tests.

vulti_need_logins waits 2 s on a worker thread so a concurrent vulti_status
can still be answered — the behaviour issue #9 asks of the real agent.
vulti_list returns a short payload.
"""
import json
import sys
import threading
import time

OUT = sys.stdout
LOCK = threading.Lock()


def write(msg):
    with LOCK:
        OUT.write(json.dumps(msg) + "\n")
        OUT.flush()


def result(i, body):
    write({"jsonrpc": "2.0", "id": i, "result": body})


def text(i, s, err=False):
    result(i, {"content": [{"type": "text", "text": s}], "isError": err})


def handle(msg):
    i = msg.get("id")
    method = msg.get("method")
    if i is None:
        return
    if method == "initialize":
        result(i, {"protocolVersion": "2025-06-18", "capabilities": {"tools": {}},
                   "serverInfo": {"name": "fake-vulti-agent", "version": "0"}})
        return
    if method == "ping":
        result(i, {})
        return
    if method == "tools/list":
        result(i, {"tools": [{"name": n} for n in ("vulti_list", "vulti_status", "vulti_need_logins")]})
        return
    if method == "tools/call":
        params = msg.get("params") or {}
        name = params.get("name")
        if name == "vulti_list":
            text(i, "Ask first (2): the owner allows these when you ask with vulti_need_logins.\n"
                    "- aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa · a on example.com\n"
                    "- bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb · b on example.com")
            return
        if name == "vulti_status":
            text(i, "vulti-agent fake\nShared by Test PC")
            return
        if name == "vulti_need_logins":
            def wait():
                time.sleep(2)
                text(i, "no answer from the owner's devices", err=True)
            threading.Thread(target=wait, daemon=True).start()
            return
        text(i, f"unknown tool {name}", err=True)
        return
    write({"jsonrpc": "2.0", "id": i, "error": {"code": -32601, "message": f"method not found: {method}"}})


def main():
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except json.JSONDecodeError:
            write({"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "parse error"}})
            continue
        handle(msg)


if __name__ == "__main__":
    main()
