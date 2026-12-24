#!/usr/bin/env python3
import os
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
import parity as P  # noqa: E402
import screens as S  # noqa: E402


def write_solid(path, w, h, color):
    P.write_png(path, w, h, P.solid(w, h, color))


class ScreensTest(unittest.TestCase):
    def test_aliases_map_to_canonical(self):
        self.assertEqual(S.canonical_of("02-home-light"), ("locked-home", "light"))
        self.assertEqual(S.canonical_of("home-dark"), ("locked-home", "dark"))
        self.assertEqual(S.canonical_of("locked-light"), ("locked-home", "light"))
        self.assertEqual(S.canonical_of("27-list-dark"), ("vault-list", "dark"))
        self.assertEqual(S.canonical_of("list-light-win0"), ("vault-list", "light"))
        self.assertEqual(S.canonical_of("35-detail-login-light"), ("login-detail", "light"))
        self.assertEqual(S.canonical_of("detail-dark"), ("login-detail", "dark"))
        self.assertEqual(S.canonical_of("45-settings-light"), ("settings", "light"))
        self.assertEqual(S.canonical_of("settings-dark"), ("settings", "dark"))
        self.assertEqual(S.canonical_of("unrelated-light"), (None, "light"))


class ParityTest(unittest.TestCase):
    def test_png_roundtrip(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "a.png")
            rgba = P.solid(4, 3, (10, 20, 30, 255))
            P.write_png(path, 4, 3, rgba)
            w, h, got = P.read_png(path)
            self.assertEqual((w, h), (4, 3))
            self.assertEqual(got, rgba)

    def test_identical_images_match(self):
        a = P.solid(8, 8, (1, 2, 3, 255))
        scores = P.compare(a, a)
        self.assertEqual(scores["pixel_frac"], 0)
        self.assertEqual(scores["mae"], 0)

    def test_different_images_diverge(self):
        a = P.solid(8, 8, (0, 0, 0, 255))
        b = P.solid(8, 8, (255, 255, 255, 255))
        scores = P.compare(a, b)
        self.assertGreater(scores["pixel_frac"], 0.9)

    def test_run_writes_summary_and_flags_divergence(self):
        with tempfile.TemporaryDirectory() as tmp:
            left = os.path.join(tmp, "linux")
            right = os.path.join(tmp, "windows")
            out_ok = os.path.join(tmp, "out-ok")
            out_bad = os.path.join(tmp, "out-bad")
            os.makedirs(left)
            os.makedirs(right)
            write_solid(os.path.join(left, "02-home-light.png"), 6, 6, (40, 40, 40))
            write_solid(os.path.join(right, "locked-home-light.png"), 6, 6, (40, 40, 40))
            summary = P.run([left, right], out_ok, threshold=0.02, names=["locked-home"])
            self.assertTrue(summary["ok"])
            self.assertEqual(len(summary["pairs"]), 1)
            self.assertTrue(os.path.isfile(os.path.join(out_ok, "summary.md")))
            self.assertTrue(os.path.isfile(os.path.join(out_ok, "summary.json")))

            write_solid(os.path.join(right, "locked-home-light.png"), 6, 6, (200, 10, 10))
            summary = P.run([left, right], out_bad, threshold=0.02, names=["locked-home"])
            self.assertFalse(summary["ok"])
            self.assertEqual(summary["diverged"], 1)
            self.assertEqual(P.main([left, right], out=out_bad, threshold=0.02, names=["locked-home"]), 1)

    def test_size_difference_is_reported_and_normalised(self):
        with tempfile.TemporaryDirectory() as tmp:
            a = os.path.join(tmp, "a")
            b = os.path.join(tmp, "b")
            out = os.path.join(tmp, "out")
            os.makedirs(a)
            os.makedirs(b)
            write_solid(os.path.join(a, "vault-list-light.png"), 4, 4, (9, 9, 9))
            write_solid(os.path.join(b, "27-list-light.png"), 8, 8, (9, 9, 9))
            summary = P.run([a, b], out, names=["vault-list"])
            self.assertEqual(len(summary["pairs"]), 1)
            self.assertTrue(summary["pairs"][0]["size_diff"])
            self.assertTrue(summary["ok"])  # same colour after scale


if __name__ == "__main__":
    unittest.main()
