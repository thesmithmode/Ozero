"""Stage Coverage.py's file-level data for the whole-repository collector."""

import argparse
import json
from pathlib import Path

from .aggregate_coverage import unique_fields


def stage(input_path: Path, output_path: Path) -> None:
    report = json.loads(input_path.read_text(encoding="utf-8"), object_pairs_hook=unique_fields)
    for details in report["files"].values():
        # Function and class indices duplicate the file-level lines and branch destinations.
        details.pop("functions", None)
        details.pop("classes", None)
    output_path.write_text(json.dumps(report), encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    stage(args.input, args.output)
