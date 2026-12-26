#!/usr/bin/python3
"""Assemble the single installed Linux network helper from audited sources.

core.template is the skeleton: header, imports, constants, errors and main().
Each core-*.template part holds one 300-800 line slice of the root helper and is
inserted at its @@OZERO_HELPER_CORE_<NAME>@@ marker.  The standalone Python
modules (protocol.py, lease_state.py, ...) are then inserted at their
@@OZERO_HELPER_<NAME>@@ markers, which may sit in the skeleton or in a part.
"""

import argparse
from pathlib import Path
import sys

REPO_ROOT = Path(__file__).resolve().parents[2]
SOURCE_DIRECTORY = REPO_ROOT / "desktop" / "linux" / "helper-src"
CORE_NAME = "core.template"
CORE_PARTS = (
    "core-installation-state.template",
    "core-request-and-broker-manifests.template",
    "core-route-leases.template",
    "core-route-conflict-inspection.template",
    "core-vpn-handover-network-manager.template",
    "core-vpn-handover.template",
    "core-route-plan.template",
    "core-route-observation-and-state.template",
    "core-bridge-probe-lookups.template",
    "core-bridge-route-operations.template",
    "core-tun-routes-and-dns.template",
    "core-dns-guard.template",
    "core-warp-lease.template",
    "core-process-launch.template",
    "core-lease-supervision.template",
    "core-tgwss-relay.template",
    "core-session-broker.template",
    "core-session-broker-lifecycle.template",
    "core-session-start.template",
    "core-session-classifier-dns.template",
    "core-session-start-leases.template",
)
PYTHON_MODULES = (
    "protocol.py",
    "lease_state.py",
    "singbox_validation.py",
    "request_validation.py",
    "process_request_validation.py",
    "warp_validation.py",
)
OUTPUT = REPO_ROOT / "desktop" / "linux" / "ozero-net-helper"
MARKER_PREFIX = b"@@OZERO_HELPER_"
EXPECTED_INPUTS = {CORE_NAME, *CORE_PARTS, *PYTHON_MODULES}


def marker(name):
    """Return the insertion marker line for a part or module file name."""
    stem = name.split(".", 1)[0].upper().replace("-", "_")
    return MARKER_PREFIX + stem.encode("ascii") + b"@@\n"


def read_input(name):
    path = SOURCE_DIRECTORY / name
    if path.is_symlink() or not path.is_file():
        raise ValueError("Linux helper assembly inputs must be regular files")
    return path.read_bytes()


def insert(text, names, sources, where):
    for name in names:
        line = marker(name)
        if text.count(line) != 1:
            raise ValueError(f"Linux helper {where} must contain exactly one {name} marker")
        source = sources[name]
        if not source.endswith(b"\n") or source.endswith(b"\n\n"):
            raise ValueError(f"Linux helper source {name} must end with one newline")
        text = text.replace(line, source + b"\n\n", 1)
    return text


def assemble():
    if SOURCE_DIRECTORY.is_symlink() or not SOURCE_DIRECTORY.is_dir():
        raise ValueError("Linux helper source directory is unavailable")
    try:
        names = {path.name for path in SOURCE_DIRECTORY.iterdir()}
    except OSError as error:
        raise ValueError("Linux helper source directory is unavailable") from error
    if names != EXPECTED_INPUTS:
        raise ValueError("Linux helper source directory has missing or unexpected inputs")
    sources = {name: read_input(name) for name in sorted(EXPECTED_INPUTS)}
    for name in (*CORE_PARTS, *PYTHON_MODULES):
        if MARKER_PREFIX in sources[name] and name in PYTHON_MODULES:
            raise ValueError(f"Linux helper module {name} must not contain insertion markers")
        if any(marker(part) in sources[name] for part in CORE_PARTS):
            raise ValueError(f"Linux helper source {name} must not contain core part markers")
    assembled = insert(sources[CORE_NAME], CORE_PARTS, sources, "template")
    assembled = insert(assembled, PYTHON_MODULES, sources, "template")
    if MARKER_PREFIX in assembled:
        raise ValueError("Linux helper template contains an unknown insertion marker")
    return assembled


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--check", action="store_true", help="fail if the checked-in helper is stale")
    mode.add_argument("--write", action="store_true", help="regenerate the checked-in helper")
    mode.add_argument("--output", type=Path, help="write assembled helper to this path")
    args = parser.parse_args(argv)
    try:
        assembled = assemble()
        if args.write or args.output is not None:
            output = args.output if args.output is not None else OUTPUT
            if output.is_symlink() or (output.exists() and not output.is_file()):
                raise ValueError("Linux helper output must be a regular file")
            output.parent.mkdir(parents=True, exist_ok=True)
            output.write_bytes(assembled)
            output.chmod(0o755)
            return 0
        if not OUTPUT.is_file() or OUTPUT.is_symlink() or OUTPUT.read_bytes() != assembled:
            raise ValueError("checked-in Linux helper is stale; run the assembler with --write")
    except (OSError, ValueError) as error:
        print(str(error), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
