#!/usr/bin/env python3
"""Verify the TGWSS build manifest against the checked-out source and binary."""

import argparse
import hashlib
import json
import sys
from pathlib import Path


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def verify(source: Path, directory: Path) -> None:
    manifest = json.loads((directory / "source-manifest.json").read_text(encoding="utf-8-sig"))
    expected = {
        "version": 1,
        "toolchain": "go1.25.14",
        "sourceSha256": sha256(source),
        "binarySha256": sha256(directory / "ozero-tgwss-underlay.exe"),
    }
    if manifest != expected:
        raise ValueError("TGWSS helper manifest does not match the source and binary")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--directory", type=Path, required=True)
    args = parser.parse_args()
    try:
        verify(args.source, args.directory)
    except (OSError, ValueError) as error:
        print(error, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
