"""Extract and verify the Debian candidate from a GitHub Actions archive."""
import hashlib
import os
import re
import shutil
import sys
import zipfile
from pathlib import Path

archive, destination = map(Path, sys.argv[1:])
with zipfile.ZipFile(archive) as source:
    entries = source.infolist()
    packages = [entry for entry in entries if re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9.+_~-]*\.deb", entry.filename)]
    names = {entry.filename for entry in entries}
    if len(packages) != 1 or len(names) != len(entries):
        raise SystemExit("Unexpected Debian candidate contents")
    sidecars = {"THIRD-PARTY-SOURCE.txt"}
    if "OZERO-BUILD.txt" in names:
        sidecars.add("OZERO-BUILD.txt")
    if names != sidecars | {packages[0].filename, "SHA256SUMS"}:
        raise SystemExit("Unexpected Debian candidate contents")
    if any(source.getinfo(name).file_size > 1024 * 1024 for name in sidecars | {"SHA256SUMS"}):
        raise SystemExit("Oversized Debian candidate metadata")
    package = packages[0]
    if not 0 < package.file_size <= 2 * 1024**3:
        raise SystemExit("Invalid Debian package size")
    checksums = {}
    for line in source.read("SHA256SUMS").decode("ascii").splitlines():
        match = re.fullmatch(r"([0-9a-f]{64})  (.+)", line)
        if not match or match[2] in checksums:
            raise SystemExit("Invalid checksum manifest")
        checksums[match[2]] = match[1]
    if set(checksums) != sidecars | {package.filename}:
        raise SystemExit("Unexpected checksum manifest entries")
    for name in sidecars:
        if hashlib.sha256(source.read(name)).hexdigest() != checksums[name]:
            raise SystemExit(f"Candidate metadata checksum mismatch: {name}")
    if "OZERO-BUILD.txt" in sidecars:
        lines = source.read("OZERO-BUILD.txt").decode("ascii").splitlines()
        if len(lines) != 5:
            raise SystemExit("Invalid build identity")
        build = dict(line.split("=", 1) for line in lines)
        if set(build) != {"source_commit", "actions_run", "package", "version", "architecture"} or not all((
            re.fullmatch(r"[0-9a-f]{40}", build["source_commit"]),
            re.fullmatch(r"[0-9]+", build["actions_run"]),
            re.fullmatch(r"[a-z0-9][a-z0-9.+-]+", build["package"]),
            re.fullmatch(r"[0-9][A-Za-z0-9.+:~-]*", build["version"]),
            re.fullmatch(r"[a-z0-9][a-z0-9-]*", build["architecture"]),
        )):
            raise SystemExit("Invalid build identity")
        for field, env in (("source_commit", "SOURCE_SHA"), ("actions_run", "SOURCE_RUN_ID")):
            if env in os.environ and build[field] != os.environ[env]:
                raise SystemExit(f"Debian candidate identity mismatch: {field}")
    with source.open(package) as reader, destination.open("xb") as writer:
        shutil.copyfileobj(reader, writer)
    digest = hashlib.sha256()
    with destination.open("rb") as reader:
        for chunk in iter(lambda: reader.read(1024 * 1024), b""):
            digest.update(chunk)
    if digest.hexdigest() != checksums[package.filename]:
        raise SystemExit("Debian package checksum mismatch")
