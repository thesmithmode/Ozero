"""Verify the complete, unfiltered Linux Gradle test tasks produced matching XML."""

from pathlib import Path
import os
import re
import xml.etree.ElementTree as ET


def main():
    progress = Path(os.environ["OZERO_LINUX_TEST_PROGRESS_DIR"])
    tasks = {
        "desktop": Path("desktop/build/test-results/test"),
        "shared-routing": Path("shared-routing-ui/build/test-results/jvmTest"),
    }
    for label, directory in tasks.items():
        marker = progress / f"{label}.completed"
        if not marker.is_file():
            raise SystemExit(f"Missing completion marker for {label}")
        count = marker.read_text(encoding="utf-8").strip()
        if not re.fullmatch(r"[1-9][0-9]*", count):
            raise SystemExit(f"Invalid completion marker for {label}")
        reports = list(directory.glob("TEST-*.xml"))
        if not reports:
            raise SystemExit(f"Missing test XML for {label}")
        cases = 0
        for report in reports:
            try:
                root = ET.parse(report).getroot()
            except (OSError, ET.ParseError) as error:
                raise SystemExit(f"Unreadable test XML for {label}") from error
            for case in root.iter("testcase"):
                cases += 1
                if case.find("failure") is not None or case.find("error") is not None:
                    raise SystemExit(f"Failed test XML for {label}")
        if cases != int(count):
            raise SystemExit(f"Incomplete test XML for {label}: {cases} of {count}")
        print(f"Verified {label}: {cases} test results")


if __name__ == "__main__":
    main()
