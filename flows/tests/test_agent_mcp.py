#!/usr/bin/env python3
import json
import os
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
import agent_mcp as A  # noqa: E402


class AgentMcpHarnessTest(unittest.TestCase):
    def test_fake_stdio_list_and_concurrency(self):
        report = A.run_unit_fake()
        self.assertTrue(report["ok"], report)
        self.assertTrue(report["list"]["ok"])
        self.assertLessEqual(report["list"]["text_bytes"], A.LIST_PAYLOAD_LIMIT)
        self.assertTrue(report["concurrency"]["ok"], report["concurrency"])
        self.assertLessEqual(report["concurrency"]["status_seconds"], 5)

    def test_payload_limit(self):
        self.assertTrue(A.payload_ok(100))
        self.assertFalse(A.payload_ok(A.LIST_PAYLOAD_LIMIT + 1))

    def test_inspect_member_flags_missing_tcs(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = os.path.join(tmp, "store")
            os.makedirs(store)
            path = os.path.join(store, "member.json")
            with open(path, "w", encoding="utf-8") as f:
                json.dump({"roster": {"1": "a", "2": "b", "3": "c"}, "tcs": {"1": "ticket"}}, f)
            info = A.inspect_member(tmp)
            self.assertEqual(info["missing_tcs"], ["2", "3"])
            self.assertFalse(info["ok"])

            with open(path, "w", encoding="utf-8") as f:
                json.dump({"roster": {"1": "a", "2": "b"}, "tcs": {"1": "t1", "2": "t2"}}, f)
            info = A.inspect_member(tmp)
            self.assertEqual(info["missing_tcs"], [])
            self.assertTrue(info["ok"])

    def test_cli_without_live_passes(self):
        self.assertEqual(A.main([]), 0)

    def test_known_gaps_name_the_open_issues(self):
        self.assertIn("#7", A.KNOWN_GAPS["list_payload"])
        self.assertIn("#8", A.KNOWN_GAPS["multi_device_tcs"])
        self.assertIn("#9", A.KNOWN_GAPS["stdio_concurrency"])


if __name__ == "__main__":
    unittest.main()
