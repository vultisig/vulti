"""Smoke-test an unpacked agent release without system Java or a real pairing."""

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile


def check(root):
    windows = os.name == "nt"
    launcher = root / "bin" / ("vulti-agent.cmd" if windows else "vulti-agent")
    runtime = root / "runtime"
    assert (runtime / "legal/java.base/LICENSE").is_file()
    assert (runtime / "bin" / ("java.exe" if windows else "java")).is_file()

    env = os.environ.copy()
    for key in ("JAVA", "JAVA_HOME", "JAVA_OPTS", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"):
        env.pop(key, None)
    with tempfile.TemporaryDirectory() as tmp:
        env["PATH"] = tmp
        cmd = [str(launcher), "--dir", str(Path(tmp) / "test state")]
        opts = dict(cwd=tmp, env=env, text=True, timeout=90)
        version = subprocess.check_output([*cmd, "--version"], **opts)
        assert version.startswith("vulti-agent "), version
        status = subprocess.check_output([*cmd, "status"], **opts)
        assert status.strip() == "Nothing shared yet.", status
        request = {"jsonrpc": "2.0", "id": 1, "method": "initialize",
                   "params": {"protocolVersion": "2025-06-18"}}
        reply = subprocess.check_output([*cmd, "mcp"], input=json.dumps(request) + "\n", **opts)
        assert json.loads(reply)["result"]["serverInfo"]["name"] == "vulti-agent"


if __name__ == "__main__":
    check(Path(sys.argv[1]).resolve())
