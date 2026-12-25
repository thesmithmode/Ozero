#!/usr/bin/env python3
"""Install the exact bundled FPTN runtime as immutable Debian-owned files.

The raw desktop JAR and staged native artifacts must agree byte-for-byte. No
runtime download, library search path, arbitrary manifest path, or symlink is
admitted into the installed helper's future scoped bootstrap boundary.
"""
import argparse
import hashlib
from pathlib import Path
import re
import shutil
import zipfile

PREFIX = "native/fptn/linux-x86_64/"
RUNNER = "fptn-desktop-host"
LIBRARY = "libfptn_desktop_host.so"
MANIFEST = "SHA256SUMS"
PROVENANCE = "provenance.json"
FILES = {
    RUNNER, LIBRARY, "FPTN-LICENSE.txt", "licenses/base64-LICENSE",
    "licenses/boringssl-LICENSE", "licenses/camouflage_tls-LICENSE",
    "licenses/fptn-LICENSE", "licenses/libtuntap-README.md",
    "licenses/ntp_client-license.md", "licenses/yaff-2-NOTICES", "licenses/yaff-LICENSE",
}
MAX_MANIFEST = 8192


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def digest(stream):
    value = hashlib.sha256()
    for part in iter(lambda: stream.read(1024 * 1024), b""):
        value.update(part)
    return value.hexdigest()


def secure_relative(root, relative, *, directory=False):
    path = root
    require(root.is_dir() and not root.is_symlink(), "FPTN runtime source/root is not a real directory")
    for component in Path(relative).parts:
        path = path / component
        require(not path.is_symlink(), "FPTN runtime path is a symlink")
    require(path.is_dir() if directory else path.is_file(), "Missing FPTN runtime component")
    return path


def manifest_hashes(content):
    require(len(content) <= MAX_MANIFEST, "Oversized FPTN runtime manifest")
    result = {}
    for line in content.decode("ascii", errors="strict").splitlines():
        match = re.fullmatch(r"([a-f0-9]{64})  ([A-Za-z0-9_./-]+)", line)
        require(match is not None, "Invalid FPTN runtime manifest row")
        sha, name = match.groups()
        require(name in FILES and name not in result, "Unexpected or duplicate FPTN manifest member")
        result[name] = sha
    require(set(result) == FILES, "Incomplete FPTN manifest")
    return result


def stage(source, package_root):
    source = source.absolute()
    package_root = package_root.absolute()
    manifest_path = secure_relative(source, MANIFEST)
    require(manifest_path.stat().st_size <= MAX_MANIFEST, "Oversized FPTN runtime manifest")
    manifest = manifest_path.read_bytes()
    hashes = manifest_hashes(manifest)
    app = secure_relative(package_root, "opt/ozero/lib/app", directory=True)
    jars = list(app.glob("Ozero Desktop-*.jar"))
    require(len(jars) == 1 and jars[0].is_file() and not jars[0].is_symlink(), "No exact desktop application JAR")
    observed = {}
    with zipfile.ZipFile(jars[0]) as archive:
        names = archive.namelist()
        for name in FILES | {MANIFEST, PROVENANCE}:
            require(names.count(PREFIX + name) == 1, "Missing or ambiguous bundled FPTN member")
            original = secure_relative(source, name)
            with original.open("rb") as file, archive.open(PREFIX + name) as bundled:
                sha = digest(file)
                require(sha == digest(bundled), "Installed FPTN source differs from the bundled application")
            observed[name] = sha
            if name in hashes:
                require(sha == hashes[name], "FPTN runtime does not match its exact manifest")

    # Package staging has no reason to replace an existing FPTN directory.
    base = secure_relative(package_root, "usr/libexec/ozero", directory=True)
    destination = base / "fptn"
    require(not destination.exists() and not destination.is_symlink(), "FPTN installed runtime already exists")
    destination.mkdir(mode=0o755)
    (destination / "licenses").mkdir(mode=0o755)
    for name in sorted(FILES | {MANIFEST, PROVENANCE}):
        target = destination / name
        shutil.copyfile(source / name, target)
        target.chmod(0o755 if name == RUNNER else 0o644)
        with target.open("rb") as staged:
            require(digest(staged) == observed[name], "FPTN source changed during immutable staging")
    return destination


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--source", required=True, type=Path)
    parser.add_argument("--package-root", required=True, type=Path)
    args = parser.parse_args()
    stage(args.source, args.package_root)
