"""Extract and verify the Debian candidate from a GitHub Actions archive."""
import hashlib
import re
import shutil
import sys
import zipfile
from pathlib import Path

archive, destination = map(Path, sys.argv[1:])
with zipfile.ZipFile(archive) as source:
    entries = source.infolist()
    packages = [entry for entry in entries if re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9.+_~-]*\.deb", entry.filename)]
    if len(packages) != 1 or len(entries) != 3 or {
        entry.filename for entry in entries
    } != {packages[0].filename, "SHA256SUMS", "THIRD-PARTY-SOURCE.txt"}:
        raise SystemExit("Unexpected Debian candidate contents")
    package = packages[0]
    if not 0 < package.file_size <= 2 * 1024**3:
        raise SystemExit("Invalid Debian package size")
    checksums = {}
    for line in source.read("SHA256SUMS").decode("ascii").splitlines():
        match = re.fullmatch(r"([0-9a-f]{64})  (.+)", line)
        if not match or match[2] in checksums:
            raise SystemExit("Invalid checksum manifest")
        checksums[match[2]] = match[1]
    if set(checksums) != {package.filename, "THIRD-PARTY-SOURCE.txt"}:
        raise SystemExit("Unexpected checksum manifest entries")
    if hashlib.sha256(source.read("THIRD-PARTY-SOURCE.txt")).hexdigest() != checksums["THIRD-PARTY-SOURCE.txt"]:
        raise SystemExit("Source notice checksum mismatch")
    with source.open(package) as reader, destination.open("xb") as writer:
        shutil.copyfileobj(reader, writer)
    digest = hashlib.sha256()
    with destination.open("rb") as reader:
        for chunk in iter(lambda: reader.read(1024 * 1024), b""):
            digest.update(chunk)
    if digest.hexdigest() != checksums[package.filename]:
        raise SystemExit("Debian package checksum mismatch")
