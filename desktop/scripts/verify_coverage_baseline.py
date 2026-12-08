#!/usr/bin/env python3
"""Fail when desktop Kotlin coverage falls below the measured interim floor."""

import sys
import xml.etree.ElementTree as ET
from pathlib import Path


BASELINES = {
    "LINE": (18_224, 31_707),
    "BRANCH": (11_117, 26_287),
}


def read_counters(report_path: Path) -> dict[str, tuple[int, int]]:
    root = ET.parse(report_path).getroot()
    counters = {}
    for kind in BASELINES:
        counter = next(
            (node for node in root.findall("counter") if node.get("type") == kind),
            None,
        )
        if counter is None:
            raise ValueError(f"JaCoCo report is missing the {kind} counter")
        covered = int(counter.get("covered", "-1"))
        missed = int(counter.get("missed", "-1"))
        if covered < 0 or missed < 0 or covered + missed == 0:
            raise ValueError(f"JaCoCo report has invalid {kind} counters")
        counters[kind] = (covered, covered + missed)
    return counters


def verify_baseline(counters: dict[str, tuple[int, int]]) -> list[str]:
    failures = []
    for kind, (baseline_covered, baseline_total) in BASELINES.items():
        covered, total = counters[kind]
        if covered * baseline_total < baseline_covered * total:
            failures.append(
                f"{kind} coverage {covered}/{total} is below interim baseline "
                f"{baseline_covered}/{baseline_total}"
            )
    return failures


def main() -> int:
    if len(sys.argv) != 2:
        print("Usage: verify_coverage_baseline.py JACOCO_XML", file=sys.stderr)
        return 2
    try:
        counters = read_counters(Path(sys.argv[1]))
    except (OSError, ET.ParseError, ValueError) as error:
        print(f"Desktop coverage baseline could not be verified: {error}", file=sys.stderr)
        return 2

    failures = verify_baseline(counters)
    for kind, (covered, total) in counters.items():
        print(f"{kind} coverage: {covered}/{total} ({covered / total:.4%})")
    if failures:
        for failure in failures:
            print(f"ERROR: {failure}", file=sys.stderr)
        return 1
    print("Desktop Kotlin coverage meets the interim no-regression baseline.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
