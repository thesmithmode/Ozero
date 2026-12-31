#!/usr/bin/env python3
"""Compute desktop package versions from git tags.

Release tags are named desktop-vMAJOR.MINOR.PATCH (Android keeps the plain v* tags).
Prints two lines:
  package=MAJOR.MINOR.BUILD   numeric, valid for the Windows installer
  deb=VERSION                 Debian upstream version; untagged builds sort below the release

  tagged commit           -> package=1.2.3        deb=1.2.3
  N commits after a tag   -> package=1.2.4        deb=1.2.4~dev.N
  no desktop tag          -> package=0.1.<run|0>  deb=0.1.<run|0>~dev.<commits>
"""

import os
import re
import subprocess
import sys

TAG_PATTERN = "desktop-v[0-9]*.[0-9]*.[0-9]*"
DESCRIBE = re.compile(r"^desktop-v(\d+)\.(\d+)\.(\d+)-(\d+)-g[0-9a-f]+$")


def git(repository, *arguments):
    try:
        result = subprocess.run(
            ["git", "-C", repository, *arguments],
            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            text=True, timeout=20, check=False,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    return result.stdout.strip() if result.returncode == 0 else None


def validate_windows(major, minor, build):
    if not (0 <= major <= 255 and 0 <= minor <= 255 and 0 <= build <= 65535):
        raise ValueError(f"desktop version {major}.{minor}.{build} exceeds Windows installer limits (255.255.65535)")


def compute(repository, run_number=None):
    # Filter before selecting the nearest tag; a preview tag must not mask an older release.
    described = git(
        repository, "describe", "--tags", "--match", TAG_PATTERN,
        "--exclude", "desktop-v*[!0-9.]*", "--exclude", "desktop-v*.*.*.*", "--long", "HEAD",
    )
    match = DESCRIBE.fullmatch(described or "")
    if match is not None:
        major, minor, patch, distance = (int(value) for value in match.groups())
        if distance == 0:
            validate_windows(major, minor, patch)
            version = f"{major}.{minor}.{patch}"
            return version, version
        validate_windows(major, minor, patch + 1)
        version = f"{major}.{minor}.{patch + 1}"
        return version, f"{version}~dev.{distance}"
    build = 0
    if run_number:
        if not re.fullmatch(r"[0-9]{1,5}", run_number):
            raise ValueError("GITHUB_RUN_NUMBER must be an integer")
        build = int(run_number)
    validate_windows(0, 1, build)
    version = f"0.1.{build}"
    commits = git(repository, "rev-list", "--count", "HEAD")
    suffix = f".{commits}" if commits and commits.isdigit() else ""
    return version, f"{version}~dev{suffix}"


def main(argv=None):
    argv = sys.argv[1:] if argv is None else argv
    repository = argv[0] if argv else os.path.dirname(os.path.abspath(__file__))
    try:
        package, deb = compute(repository, os.environ.get("GITHUB_RUN_NUMBER") or None)
    except ValueError as error:
        print(str(error), file=sys.stderr)
        return 1
    print(f"package={package}")
    print(f"deb={deb}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
