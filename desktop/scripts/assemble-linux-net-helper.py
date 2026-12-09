#!/usr/bin/python3
"""Assemble the single installed Linux network helper from audited sources."""

import argparse
from pathlib import Path
import sys

REPO_ROOT = Path(__file__).resolve().parents[2]
SOURCE_DIRECTORY = REPO_ROOT / "desktop" / "linux" / "helper-src"
CORE_NAME = "core.template"
PROTOCOL_NAME = "protocol.py"
LEASE_STATE_NAME = "lease_state.py"
SINGBOX_VALIDATION_NAME = "singbox_validation.py"
REQUEST_VALIDATION_NAME = "request_validation.py"
PROCESS_REQUEST_VALIDATION_NAME = "process_request_validation.py"
WARP_VALIDATION_NAME = "warp_validation.py"
OUTPUT = REPO_ROOT / "desktop" / "linux" / "ozero-net-helper"
PROTOCOL_MARKER = b"@@OZERO_HELPER_PROTOCOL@@\n"
LEASE_STATE_MARKER = b"@@OZERO_HELPER_LEASE_STATE@@\n"
SINGBOX_VALIDATION_MARKER = b"@@OZERO_HELPER_SINGBOX_VALIDATION@@\n"
REQUEST_VALIDATION_MARKER = b"@@OZERO_HELPER_REQUEST_VALIDATION@@\n"
PROCESS_REQUEST_VALIDATION_MARKER = b"@@OZERO_HELPER_PROCESS_REQUEST_VALIDATION@@\n"
WARP_VALIDATION_MARKER = b"@@OZERO_HELPER_WARP_VALIDATION@@\n"
EXPECTED_INPUTS = {CORE_NAME, PROTOCOL_NAME, LEASE_STATE_NAME, SINGBOX_VALIDATION_NAME, REQUEST_VALIDATION_NAME, PROCESS_REQUEST_VALIDATION_NAME, WARP_VALIDATION_NAME}


def assemble():
    if SOURCE_DIRECTORY.is_symlink() or not SOURCE_DIRECTORY.is_dir():
        raise ValueError("Linux helper source directory is unavailable")
    try:
        names = {path.name for path in SOURCE_DIRECTORY.iterdir()}
    except OSError as error:
        raise ValueError("Linux helper source directory is unavailable") from error
    if names != EXPECTED_INPUTS:
        raise ValueError("Linux helper source directory has missing or unexpected inputs")
    core_path = SOURCE_DIRECTORY / CORE_NAME
    protocol_path = SOURCE_DIRECTORY / PROTOCOL_NAME
    lease_state_path = SOURCE_DIRECTORY / LEASE_STATE_NAME
    singbox_validation_path = SOURCE_DIRECTORY / SINGBOX_VALIDATION_NAME
    request_validation_path = SOURCE_DIRECTORY / REQUEST_VALIDATION_NAME
    process_request_validation_path = SOURCE_DIRECTORY / PROCESS_REQUEST_VALIDATION_NAME
    warp_validation_path = SOURCE_DIRECTORY / WARP_VALIDATION_NAME
    if any(path.is_symlink() or not path.is_file() for path in (core_path, protocol_path, lease_state_path, singbox_validation_path, request_validation_path, process_request_validation_path, warp_validation_path)):
        raise ValueError("Linux helper assembly inputs must be regular files")
    core = core_path.read_bytes()
    protocol = protocol_path.read_bytes()
    lease_state = lease_state_path.read_bytes()
    singbox_validation = singbox_validation_path.read_bytes()
    request_validation = request_validation_path.read_bytes()
    process_request_validation = process_request_validation_path.read_bytes()
    warp_validation = warp_validation_path.read_bytes()
    if core.count(PROTOCOL_MARKER) != 1:
        raise ValueError("Linux helper template must contain exactly one protocol marker")
    if core.count(LEASE_STATE_MARKER) != 1:
        raise ValueError("Linux helper template must contain exactly one lease-state marker")
    if core.count(SINGBOX_VALIDATION_MARKER) != 1:
        raise ValueError("Linux helper template must contain exactly one Sing-box-validation marker")
    if core.count(REQUEST_VALIDATION_MARKER) != 1:
        raise ValueError("Linux helper template must contain exactly one request-validation marker")
    if core.count(PROCESS_REQUEST_VALIDATION_MARKER) != 1:
        raise ValueError("Linux helper template must contain exactly one process-request-validation marker")
    if core.count(WARP_VALIDATION_MARKER) != 1:
        raise ValueError("Linux helper template must contain exactly one WARP-validation marker")
    if not protocol.endswith(b"\n") or protocol.endswith(b"\n\n"):
        raise ValueError("Linux helper protocol source must end with one newline")
    if not lease_state.endswith(b"\n") or lease_state.endswith(b"\n\n"):
        raise ValueError("Linux helper lease-state source must end with one newline")
    if not singbox_validation.endswith(b"\n") or singbox_validation.endswith(b"\n\n"):
        raise ValueError("Linux helper Sing-box-validation source must end with one newline")
    if not request_validation.endswith(b"\n") or request_validation.endswith(b"\n\n"):
        raise ValueError("Linux helper request-validation source must end with one newline")
    if not process_request_validation.endswith(b"\n") or process_request_validation.endswith(b"\n\n"):
        raise ValueError("Linux helper process-request-validation source must end with one newline")
    if not warp_validation.endswith(b"\n") or warp_validation.endswith(b"\n\n"):
        raise ValueError("Linux helper WARP-validation source must end with one newline")
    assembled = core.replace(PROTOCOL_MARKER, protocol + b"\n\n", 1)
    assembled = assembled.replace(LEASE_STATE_MARKER, lease_state + b"\n\n", 1)
    assembled = assembled.replace(SINGBOX_VALIDATION_MARKER, singbox_validation + b"\n\n", 1)
    assembled = assembled.replace(REQUEST_VALIDATION_MARKER, request_validation + b"\n\n", 1)
    assembled = assembled.replace(PROCESS_REQUEST_VALIDATION_MARKER, process_request_validation + b"\n\n", 1)
    return assembled.replace(WARP_VALIDATION_MARKER, warp_validation + b"\n\n", 1)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--check", action="store_true", help="fail if the checked-in helper is stale")
    mode.add_argument("--write", action="store_true", help="regenerate the checked-in helper")
    args = parser.parse_args(argv)
    try:
        assembled = assemble()
        if args.write:
            if OUTPUT.is_symlink() or (OUTPUT.exists() and not OUTPUT.is_file()):
                raise ValueError("Linux helper output must be a regular file")
            OUTPUT.write_bytes(assembled)
            OUTPUT.chmod(0o755)
            return 0
        if not OUTPUT.is_file() or OUTPUT.is_symlink() or OUTPUT.read_bytes() != assembled:
            raise ValueError("checked-in Linux helper is stale; run the assembler with --write")
    except (OSError, ValueError) as error:
        print(str(error), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
