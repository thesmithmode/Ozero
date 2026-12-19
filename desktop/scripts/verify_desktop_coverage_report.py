import argparse
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


REQUIRED_COUNTERS = ("LINE", "BRANCH")
MINIMUM_PERCENT = 95


def read_coverage_counters(report_directory):
    report_directory = Path(report_directory)
    reports = sorted(report_directory.rglob("jacocoTestReport.xml"))
    if len(reports) != 1:
        raise ValueError(f"Expected exactly one JaCoCo XML report, found {len(reports)}")

    root = ET.parse(reports[0]).getroot()
    counters = {}
    for counter in root.findall("counter"):
        counter_type = counter.get("type")
        if counter_type not in REQUIRED_COUNTERS:
            continue
        if counter_type in counters:
            raise ValueError(f"JaCoCo report contains duplicate {counter_type} counters")
        missed = int(counter.get("missed"))
        covered = int(counter.get("covered"))
        if missed < 0 or covered < 0 or missed + covered == 0:
            raise ValueError(f"JaCoCo report has invalid {counter_type} totals")
        counters[counter_type] = (covered, missed + covered)

    missing = [counter for counter in REQUIRED_COUNTERS if counter not in counters]
    if missing:
        raise ValueError(f"JaCoCo report is missing counters: {', '.join(missing)}")
    return counters


def verify_coverage(report_directory):
    counters = read_coverage_counters(report_directory)
    failures = []
    for counter_type in REQUIRED_COUNTERS:
        covered, total = counters[counter_type]
        ratio = covered / total
        required = (MINIMUM_PERCENT * total + 99) // 100
        print(f"{counter_type} coverage: {covered}/{total} ({ratio:.5%})")
        if covered < required:
            failures.append(
                f"{counter_type} coverage is below {MINIMUM_PERCENT}% "
                f"({required - covered} more needed at current total)"
            )
    if failures:
        raise ValueError("; ".join(failures))


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("report_directory", type=Path)
    arguments = parser.parse_args(argv)
    try:
        verify_coverage(arguments.report_directory)
    except (OSError, ET.ParseError, TypeError, ValueError) as error:
        print(f"Desktop JaCoCo coverage validation failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
