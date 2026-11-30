#!/usr/bin/env python3

from __future__ import annotations

import argparse
import hashlib
import sys
from pathlib import Path


def fail(message: str) -> int:
    print(message, file=sys.stderr)
    return 1


def files_below(root: Path) -> list[Path]:
    if not root.is_dir() or root.is_symlink():
        return []
    files = []
    for path in root.rglob("*"):
        if path.is_symlink():
            raise ValueError(f"Native cache contains a symbolic link: {path.relative_to(root)}")
        if path.is_file():
            files.append(path)
    return sorted(files, key=lambda path: path.relative_to(root).as_posix())


def digest(path: Path) -> str:
    hasher = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            hasher.update(block)
    return hasher.hexdigest()


def create(root: Path, manifest: Path) -> int:
    try:
        files = files_below(root)
    except ValueError as error:
        return fail(str(error))
    if not files:
        return fail("Native cache output is empty.")
    manifest.parent.mkdir(parents=True, exist_ok=True)
    lines = [
        f"{digest(path)}\t{path.relative_to(root).as_posix()}"
        for path in files
    ]
    manifest.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return 0


def verify(root: Path, manifest: Path) -> int:
    if manifest.is_symlink() or not manifest.is_file():
        return fail("Native cache manifest is missing.")
    expected: dict[str, str] = {}
    for line in manifest.read_text(encoding="utf-8").splitlines():
        parts = line.split("\t", 1)
        if len(parts) != 2 or len(parts[0]) != 64:
            return fail("Native cache manifest is malformed.")
        expected[parts[1]] = parts[0]
    try:
        files = files_below(root)
    except ValueError as error:
        return fail(str(error))
    actual = {path.relative_to(root).as_posix(): digest(path) for path in files}
    if not expected or actual != expected:
        return fail("Native cache files do not match the saved integrity manifest.")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("create", "verify"))
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--manifest", type=Path, required=True)
    arguments = parser.parse_args()
    root = arguments.root.absolute()
    manifest = arguments.manifest.absolute()
    if root.is_symlink():
        return fail("Native cache root must not be a symbolic link.")
    return create(root, manifest) if arguments.mode == "create" else verify(root, manifest)


if __name__ == "__main__":
    raise SystemExit(main())
