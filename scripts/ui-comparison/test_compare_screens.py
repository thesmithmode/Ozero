import json
from pathlib import Path
import tempfile
import unittest

from PIL import Image, ImageDraw

from compare_screens import compare, load_capture, most_unmatched_bands, validate_source
from scripts.coverage.screen_pairs import HERE, shard_for


class PairedScreenTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.android = self.root / "android"
        self.linux = self.root / "linux"
        self.windows = self.root / "windows"
        self.output = self.root / "output"
        self.pair = dict(file="home.png", width=360, height=720, desktop_class="ru.ozero.desktop.HomeTest")
        shard = shard_for(self.pair["desktop_class"])
        self.shard = self.windows / f"desktop-ui-screens-windows-{shard}"
        for directory in (self.android, self.linux, self.shard):
            directory.mkdir(parents=True)
            self.capture(directory)

    def capture(self, directory, offset=0, button=True):
        image = Image.new("RGB", (360, 720), "white")
        draw = ImageDraw.Draw(image)
        draw.rectangle((30, 20, 120, 35), fill="black")
        if button:
            draw.ellipse((304 + offset, 16, 323 + offset, 35), outline="black", width=2)
        image.save(directory / "home.png")

    def compare(self):
        return compare([self.pair], self.android, self.linux, self.windows, self.output)

    def capture_singbox_window(self, root, state, width=211, changed=False):
        folder = root / "singbox-windows"
        folder.mkdir(exist_ok=True, parents=True)
        image = Image.new("RGB", (width, 137), "white")
        draw = ImageDraw.Draw(image)
        draw.rectangle((4, 4, 40, 20), fill="black")
        if changed:
            draw.rectangle((width - 25, 112, width - 1, 136), fill="black")
        path = folder / f"{state}-{width}x137.png"
        image.save(path)
        return path

    def capture_singbox_states(self, roots, states, changed=False):
        for root in roots:
            for state in states:
                self.capture_singbox_window(root, state, changed=changed)

    def capture_singbox_pair(self, root, pair, changed=False):
        name = pair["file"]
        if name.startswith("singbox-windows/"):
            return self.capture_singbox_window(root, Path(name).stem, changed=changed)
        image = Image.new("RGB", (pair["width"], pair["height"]), "white")
        draw = ImageDraw.Draw(image)
        draw.rectangle((4, 4, 40, 20), fill="black")
        if changed:
            draw.rectangle((300, 650, 324, 674), fill="black")
        path = root / name
        image.save(path)
        return path

    def singbox_pair_roots(self, pair):
        shard = shard_for(pair["desktop_class"])
        windows = self.windows / f"desktop-ui-screens-windows-{shard}"
        windows.mkdir(parents=True, exist_ok=True)
        return self.android, self.linux, windows

    def test_native_singbox_windows_are_compared_at_both_desktop_targets(self):
        manifest = json.loads((HERE / "screen_pairs.json").read_text(encoding="utf-8"))
        states = ("pinned-menu", "missing-pin-menu", "country-excluded-dialog")
        pairs = [next(p for p in manifest if p["file"] == f"singbox-windows/{state}.png") for state in states]
        shard = self.windows / ("desktop-ui-screens-windows-" + shard_for(pairs[0]["desktop_class"]))

        def run():
            return compare(pairs, self.android, self.linux, self.windows, self.output)

        self.capture_singbox_states((self.android, self.linux, shard), states)
        self.assertEqual([], run())
        report = json.loads((self.output / "comparison.json").read_text(encoding="utf-8"))
        keys = {f"{platform}/{p['file']}" for platform in ("linux", "windows") for p in pairs}
        self.assertEqual(keys, set(report["metrics"]))
        for key in keys:
            with Image.open(self.output / key) as sheet:
                self.assertEqual((633, 137), sheet.size)
        self.capture_singbox_states((self.linux, shard), states, changed=True)
        errors = run()
        self.assertEqual(keys, {error.split(":")[0] for error in errors})
        self.capture_singbox_states((self.linux, shard), states)
        (self.android / "singbox-windows/pinned-menu-211x137.png").unlink()
        self.capture_singbox_window(self.linux, states[1], width=212)
        (shard / "singbox-windows/country-excluded-dialog-211x137.png").unlink()
        self.capture_singbox_window(shard, states[2], width=210)
        errors = run()
        self.assertEqual(3, len(errors))
        for label in ("android/singbox-windows/pinned-menu.png: expected one",
                      "linux/singbox-windows/missing-pin-menu.png: expected one",
                      "windows/singbox-windows/country-excluded-dialog.png: different dimensions"):
            self.assertTrue(any(error.startswith(label) for error in errors), errors)

    def test_singbox_pairs_reject_missing_and_changed_captures(self):
        manifest = json.loads((HERE / "screen_pairs.json").read_text(encoding="utf-8"))
        names = ("singbox-screen-360.png", "singbox-scrolled-360.png",
                 "singbox-empty-360.png", "singbox-failed-group-360.png",
                 "singbox-windows/import-menu.png", "singbox-windows/subscription-dialog.png",
                 "singbox-windows/subscription-empty-dialog.png", "singbox-windows/manual-links-dialog.png")
        pairs = [next(pair for pair in manifest if pair["file"] == name) for name in names]

        def run():
            return compare(pairs, self.android, self.linux, self.windows, self.output)

        for pair in pairs:
            for root in self.singbox_pair_roots(pair):
                self.capture_singbox_pair(root, pair)
        self.assertEqual([], run())
        keys = {f"{platform}/{name}" for platform in ("linux", "windows") for name in names}
        report = json.loads((self.output / "comparison.json").read_text(encoding="utf-8"))
        self.assertEqual(keys, set(report["metrics"]))

        for pair in pairs:
            self.capture_singbox_pair(self.android, pair).unlink()
        self.assertEqual({f"android/{name}" for name in names}, {e.split(":")[0] for e in run()})
        self.assert_singbox_desktop_captures_rejected(pairs, keys, run)

    def assert_singbox_desktop_captures_rejected(self, pairs, keys, run):
        for pair in pairs:
            self.capture_singbox_pair(self.android, pair)
            for root in self.singbox_pair_roots(pair)[1:]:
                self.capture_singbox_pair(root, pair).unlink()
        self.assertEqual(keys, {e.split(":")[0] for e in run()})
        for pair in pairs:
            for root in self.singbox_pair_roots(pair)[1:]:
                self.capture_singbox_pair(root, pair, changed=True)
        self.assertEqual(keys, {e.split(":")[0] for e in run()})

    def test_manual_comparison_rejects_another_commit_workflow_or_unfinished_run(self):
        source = dict(head_sha="123", status="completed", event="workflow_dispatch", path=".github/workflows/ci.yml")
        validate_source(source, "123", "ci.yml")
        for field, value in (("head_sha", "456"), ("status", "queued"), ("event", "pull_request"),
                             ("path", ".github/workflows/desktop.yml")):
            with self.subTest(field=field), self.assertRaises(ValueError):
                validate_source({**source, field: value}, "123", "ci.yml")

    def test_one_pixel_edge_rounding_still_produces_a_visible_difference(self):
        self.capture(self.linux, offset=1)
        self.assertEqual([], self.compare())
        for platform in ("linux", "windows"):
            with Image.open(self.output / platform / "home.png") as sheet:
                self.assertEqual((1080, 720), sheet.size)
                delta = sheet.crop((720, 0, 1080, 720))
                self.assertEqual(platform == "linux", delta.getbbox() is not None)

    def test_missing_and_displaced_controls_fail_even_on_an_otherwise_identical_page(self):
        self.capture(self.linux, button=False)
        self.capture(self.shard, offset=-48)
        errors = self.compare()
        self.assertEqual(2, len(errors))
        for platform in ("linux", "windows"):
            self.assertTrue(any(f"{platform}/home.png" in error for error in errors))
            self.assertTrue((self.output / platform / "home.png").is_file())

    def test_failure_reports_rows_with_most_unmatched_pixels(self):
        image = Image.open(self.linux / "home.png")
        draw = ImageDraw.Draw(image)
        draw.rectangle((30, 101, 79, 110), fill="black")
        draw.rectangle((30, 301, 59, 310), fill="black")
        image.save(self.linux / "home.png")
        errors = self.compare()
        self.assertEqual(1, len(errors))
        report = json.loads((self.output / "comparison.json").read_text(encoding="utf-8"))
        self.assertEqual([30, 101, 80, 311], report["metrics"]["linux/home.png"]["unmatched_bounds"])
        self.assertIsNone(report["metrics"]["windows/home.png"]["unmatched_bounds"])
        bands = report["failure_bands"]["linux/home.png"]
        self.assertEqual([(100, 125), (300, 325)], [(b["y_start"], b["y_end"]) for b in bands])
        self.assertGreater(bands[0]["unmatched_pixels"], bands[1]["unmatched_pixels"])

    def test_unmatched_bounds_are_per_band_with_exclusive_right_edge(self):
        mask = Image.new("L", (360, 53))
        draw = ImageDraw.Draw(mask)
        draw.rectangle((30, 1, 299, 2), fill=255)
        draw.point((359, 52), fill=255)
        bands = most_unmatched_bands(mask)
        self.assertEqual([(30, 300), (359, 360)], [(b["x_start"], b["x_end"]) for b in bands])
        self.assertEqual([], most_unmatched_bands(Image.new("L", (360, 53))))

    def test_blank_or_wrong_size_capture_is_not_a_reference(self):
        for size in ((360, 720), (720, 360)):
            image = Image.new("RGB", size, "black")
            image.save(self.android / "home.png")
            with self.assertRaises(ValueError):
                load_capture(self.android, self.pair)

    def test_wrong_windows_shard_cannot_supply_a_missing_capture(self):
        self.shard.rename(self.windows / "wrong")
        errors = self.compare()
        self.assertEqual(1, len(errors))
        self.assertIn("windows/home.png", errors[0])
        self.assertTrue((self.output / "linux" / "home.png").is_file())
