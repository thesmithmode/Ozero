"""Reject absent, skipped, failed or mismatched Windows live test reports."""

import sys
import xml.etree.ElementTree as ET
from pathlib import Path


CLASS = "ru.ozero.desktop.vpn.windows.WindowsTelegramUnderlayLiveTest"


def verify(path: Path) -> None:
    suite = ET.parse(path).getroot()
    if suite.tag != "testsuite" or suite.get("name") != CLASS:
        raise ValueError("Unexpected live test suite")
    counts = {}
    for key in ("tests", "skipped", "failures", "errors"):
        value = suite.get(key, "")
        if not value.isascii() or not value.isdigit():
            raise ValueError(f"Invalid {key} count")
        counts[key] = int(value)
    cases = suite.findall("testcase")
    if counts["tests"] < 1 or len(cases) != counts["tests"]:
        raise ValueError("No complete live test execution")
    if any(counts[key] for key in ("skipped", "failures", "errors")):
        raise ValueError("Live test was skipped or failed")
    if any(
        case.get("classname") != CLASS
        or any(case.findall(tag) for tag in ("skipped", "failure", "error"))
        for case in cases
    ):
        raise ValueError("Unexpected or unsuccessful live test case")


if __name__ == "__main__":
    try:
        verify(Path(sys.argv[1]))
    except (OSError, ET.ParseError, ValueError, IndexError) as error:
        raise SystemExit(f"Invalid Windows live test report: {error}") from error
