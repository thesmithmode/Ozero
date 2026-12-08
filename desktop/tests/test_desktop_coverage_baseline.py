import tempfile
import unittest
from pathlib import Path

from desktop.scripts.verify_coverage_baseline import (
    BASELINES,
    read_counters,
    verify_baseline,
)


class DesktopCoverageBaselineTest(unittest.TestCase):
    def test_exact_measured_ratios_pass_without_rounding(self):
        counters = dict(BASELINES)

        self.assertEqual([], verify_baseline(counters))

    def test_better_ratios_pass(self):
        counters = {
            kind: (covered + 1, total)
            for kind, (covered, total) in BASELINES.items()
        }

        self.assertEqual([], verify_baseline(counters))

    def test_any_ratio_decrease_fails(self):
        counters = {
            "LINE": (18_223, 31_707),
            "BRANCH": BASELINES["BRANCH"],
        }

        failures = verify_baseline(counters)

        self.assertEqual(1, len(failures))
        self.assertTrue(
            failures[0].startswith("LINE coverage 18223/31707 is below interim baseline")
        )

    def test_report_counters_are_read_from_bundle_totals(self):
        report = """<?xml version="1.0"?><report name="desktop">
          <counter type="LINE" missed="13483" covered="18224" />
          <counter type="BRANCH" missed="15170" covered="11117" />
        </report>"""
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "jacoco.xml"
            path.write_text(report, encoding="utf-8")

            self.assertEqual(BASELINES, read_counters(path))

    def test_missing_and_empty_counters_are_rejected(self):
        reports = (
            "<report><counter type='LINE' missed='0' covered='1' /></report>",
            "<report><counter type='LINE' missed='0' covered='1' />"
            "<counter type='BRANCH' missed='0' covered='0' /></report>",
        )
        for report in reports:
            with self.subTest(report=report), tempfile.TemporaryDirectory() as directory:
                path = Path(directory) / "jacoco.xml"
                path.write_text(report, encoding="utf-8")

                with self.assertRaises(ValueError):
                    read_counters(path)


if __name__ == "__main__":
    unittest.main()
