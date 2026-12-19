import tempfile
import unittest
from pathlib import Path
import xml.etree.ElementTree as ET

from desktop.scripts.verify_desktop_coverage_report import read_coverage_counters, verify_coverage


class DesktopCoverageReportGateTest(unittest.TestCase):
    def assert_report(self, line_covered, line_missed, branch_covered, branch_missed, expected_error=None):
        report = (
            "<report name='desktop'>"
            f"<counter type='LINE' covered='{line_covered}' missed='{line_missed}'/>"
            f"<counter type='BRANCH' covered='{branch_covered}' missed='{branch_missed}'/>"
            "</report>"
        )
        with tempfile.TemporaryDirectory() as temporary_directory:
            report_path = Path(temporary_directory) / "desktop" / "jacocoTestReport.xml"
            report_path.parent.mkdir()
            report_path.write_text(report, encoding="utf-8")
            if expected_error is None:
                verify_coverage(temporary_directory)
            else:
                with self.assertRaisesRegex(ValueError, expected_error):
                    verify_coverage(temporary_directory)

    def test_exact_line_and_branch_threshold_passes(self):
        self.assert_report(95, 5, 190, 10)

    def test_rounded_percentages_cannot_hide_a_deficit(self):
        self.assert_report(95, 5, 94999, 5001, "BRANCH coverage is below 95% .*1 more needed")
        self.assert_report(38350, 1973, 24466, 2559, "BRANCH coverage is below 95% .*1208 more needed")
        self.assert_report(18, 1, 19, 1, "LINE coverage is below 95% .*1 more needed")
        self.assert_report(19, 1, 20, 1)

    def test_either_metric_below_threshold_fails_independently(self):
        cases = (
            (94, 6, 190, 10, "LINE coverage is below 95%"),
            (95, 5, 189, 11, "BRANCH coverage is below 95%"),
        )
        for line_covered, line_missed, branch_covered, branch_missed, message in cases:
            with self.subTest(message=message):
                self.assert_report(line_covered, line_missed, branch_covered, branch_missed, message)

    def test_report_directory_requires_exactly_one_report(self):
        cases = (
            ("missing", "exactly one JaCoCo XML report, found 0"),
            ("duplicate", "exactly one JaCoCo XML report, found 2"),
        )
        for case, message in cases:
            with self.subTest(case=case), tempfile.TemporaryDirectory() as temporary_directory:
                root = Path(temporary_directory)
                if case == "duplicate":
                    for path in (root / "a" / "jacocoTestReport.xml", root / "b" / "jacocoTestReport.xml"):
                        path.parent.mkdir()
                        path.write_text("<report/>", encoding="utf-8")
                with self.assertRaisesRegex(ValueError, message):
                    read_coverage_counters(root)

    def test_malformed_missing_and_empty_counters_fail_closed(self):
        reports = (
            ("<report>", "no element found"),
            ("<report><counter type='LINE' covered='100' missed='0'/></report>", "missing counters: BRANCH"),
            (
                "<report><counter type='LINE' covered='0' missed='0'/><counter type='BRANCH' covered='1' missed='0'/></report>",
                "invalid LINE totals",
            ),
            (
                "<report><counter type='LINE' covered='100' missed='0'/><counter type='BRANCH' covered='1' missed='0'/><counter type='BRANCH' covered='1' missed='0'/></report>",
                "duplicate BRANCH counters",
            ),
        )
        for report, message in reports:
            with self.subTest(message=message), tempfile.TemporaryDirectory() as temporary_directory:
                report_path = Path(temporary_directory) / "jacocoTestReport.xml"
                report_path.write_text(report, encoding="utf-8")
                with self.assertRaisesRegex((ValueError, ET.ParseError), message):
                    read_coverage_counters(temporary_directory)


if __name__ == "__main__":
    unittest.main()
