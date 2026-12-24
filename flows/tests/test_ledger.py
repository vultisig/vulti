#!/usr/bin/env python3
import json
import os
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
import daily as D  # noqa: E402


class LedgerMergeTest(unittest.TestCase):
    def test_host_names(self):
        self.assertEqual(D.host_ledger_name("darwin"), "macos")
        self.assertEqual(D.host_ledger_name("win32"), "windows")
        self.assertEqual(D.host_ledger_name("linux"), "ubuntu")

    def test_merge_keeps_legacy_and_later_result(self):
        a = D.empty_ledger()
        a["checks"]["android.add"] = {
            "last": "2026-12-19", "last_pass": "2026-12-19", "result": "pass",
            "history": [["2026-12-19", "pass"]],
        }
        a["manual"]["install|linux"] = {
            "last": "2026-12-19", "last_pass": "2026-12-19", "result": "pass",
            "history": [["2026-12-19", "pass"]], "note": "legacy",
        }
        b = D.empty_ledger()
        b["checks"]["android.add"] = {
            "last": "2026-12-21", "result": "fail",
            "history": [["2026-12-21", "fail"]],
        }
        b["manual"]["install|windows"] = {
            "last": "2026-12-21", "result": "skipped",
            "history": [["2026-12-21", "skipped"]], "note": "no Hello",
        }
        b["days"] = [{"date": "2026-12-21", "pairs": [], "results": {}, "manual": []}]
        merged = D.merge_ledgers([a, b])
        self.assertEqual(merged["checks"]["android.add"]["last"], "2026-12-21")
        self.assertEqual(merged["checks"]["android.add"]["result"], "fail")
        self.assertEqual(merged["checks"]["android.add"]["last_pass"], "2026-12-19")
        self.assertEqual(len(merged["checks"]["android.add"]["history"]), 2)
        self.assertIn("install|linux", merged["manual"])
        self.assertIn("install|windows", merged["manual"])
        self.assertEqual(merged["days"][0]["date"], "2026-12-21")

    def test_same_day_failure_is_not_hidden_by_a_later_file(self):
        fail = {"last": "2026-12-21", "result": "fail", "history": [["2026-12-21", "fail"]]}
        ok = {"last": "2026-12-21", "last_pass": "2026-12-21", "result": "pass", "history": [["2026-12-21", "pass"]]}
        for order in ([fail, ok], [ok, fail]):
            leds = []
            for e in order:
                led = D.empty_ledger(); led["checks"]["extension.cases"] = dict(e); leds.append(led)
            self.assertEqual(D.merge_ledgers(leds)["checks"]["extension.cases"]["result"], "fail")

    def test_own_part_keeps_other_machines_out(self):
        mine = D.empty_ledger()
        theirs = D.empty_ledger()
        theirs["checks"]["apple.list"] = {"last": "2026-12-20", "result": "pass", "last_pass": "2026-12-20",
                                         "history": [["2026-12-20", "pass"]]}
        merged = D.merge_ledgers([mine, theirs])
        before = json.loads(json.dumps(merged))
        D.record_check(merged, "desktop.list", "2026-12-21", "pass")
        merged["days"].append({"date": "2026-12-21", "pairs": []})
        own = D.own_part(merged, before, D.empty_ledger())
        self.assertEqual(set(own["checks"]), {"desktop.list"})
        self.assertEqual([d["date"] for d in own["days"]], ["2026-12-21"])

    def test_load_merged_reads_legacy_and_dir(self):
        with tempfile.TemporaryDirectory() as tmp:
            legacy = os.path.join(tmp, "ledger.json")
            folder = os.path.join(tmp, "ledger")
            os.makedirs(folder)
            D.save(legacy, {"version": 1, "checks": {"apple.list": {
                "last": "2026-12-19", "last_pass": "2026-12-19", "result": "pass",
                "history": [["2026-12-19", "pass"]]}}, "manual": {}, "days": []})
            D.save(os.path.join(folder, "ubuntu.json"), {"version": 1, "checks": {"android.add": {
                "last": "2026-12-21", "last_pass": "2026-12-21", "result": "pass",
                "history": [["2026-12-21", "pass"]]}}, "manual": {}, "days": []})
            merged = D.load_merged(directory=folder, legacy=legacy)
            self.assertIn("apple.list", merged["checks"])
            self.assertIn("android.add", merged["checks"])

    def test_existing_repo_ledger_still_loads(self):
        merged = D.load_merged()
        self.assertTrue(merged["checks"], "legacy flows/ledger.json coverage must survive the split")
        self.assertIn("android.add", merged["checks"])


class LedgerCliTest(unittest.TestCase):
    def test_status_runs_on_merged_ledger(self):
        import subprocess
        root = os.path.dirname(os.path.dirname(HERE))
        p = subprocess.run([sys.executable, os.path.join(root, "flows", "vflows.py"), "status"],
                           capture_output=True, text=True)
        self.assertEqual(p.returncode, 0, p.stderr)
        self.assertIn("coverage:", p.stdout)


if __name__ == "__main__":
    unittest.main()
