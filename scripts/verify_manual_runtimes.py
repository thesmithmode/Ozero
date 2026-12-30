"""Compare the manual runtimes and notices in an APK or packaged desktop JAR with staged files."""
import argparse
import hashlib
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]


def digest(stream):
    result = hashlib.sha256()
    for block in iter(lambda: stream.read(1024 * 1024), b""):
        result.update(block)
    return result.digest()


def verify_psiphon_dependencies(directory):
    dependencies = directory / "dependencies"
    if not dependencies.is_dir() or dependencies.is_symlink():
        raise RuntimeError("Missing Psiphon dependency notices")
    modules = list(dependencies.iterdir())
    if not modules:
        raise RuntimeError("Missing Psiphon dependency notices")
    for module in modules:
        if module.is_symlink() or not module.is_dir() or not (module / "MODULE.txt").is_file():
            raise RuntimeError("Invalid Psiphon dependency notice")
        if not any(path.name.upper().startswith(("LICENSE", "LICENCE", "COPYING")) for path in module.iterdir()):
            raise RuntimeError("Missing Psiphon dependency license")


def add_psiphon_notices(files, directory, prefix):
    for required in (directory / "LICENSE", directory / "SOURCE.txt"):
        if required.is_symlink() or not required.is_file():
            raise RuntimeError(f"Missing Psiphon notice: {required.name}")
    verify_psiphon_dependencies(directory)
    for path in directory.rglob("*"):
        if path.is_symlink():
            raise RuntimeError("Invalid Psiphon notice link")
        if path.is_file() and (path.name not in ("ozero-psiphon", "ozero-psiphon.exe")):
            files[f"{prefix}/{path.relative_to(directory).as_posix()}"] = path


def verify(package, target, root=ROOT):
    if target in {"arm64-v8a", "x86_64"}:
        build = root / "engine-singbox/build"
        files = {
            f"lib/{target}/{name}": build / "native" / target / name
            for name in ("libozero_endpoint.so", "libozero_psiphon.so")
        }
        for notice in ("endpoint/LICENSE", "endpoint/SOURCE.txt"):
            files[f"assets/{notice}"] = build / "endpoint-assets" / notice
        psiphon_dir = build / "psiphon-assets/psiphon"
        add_psiphon_notices(files, psiphon_dir, "assets/psiphon")
    else:
        suffix = ".exe" if target == "windows-x86_64" else ""
        files = {}
        for folder, executable in (("endpoint", "sing-box"), ("psiphon", "ozero-psiphon")):
            for name in (executable + suffix, "LICENSE"):
                entry = f"native/{folder}/{target}/{name}"
                files[entry] = root / "desktop/src/main/resources" / entry
        psiphon_dir = root / "desktop/src/main/resources/native/psiphon" / target
        add_psiphon_notices(files, psiphon_dir, f"native/psiphon/{target}")
    if package.is_dir():
        jars = list(package.rglob("Ozero Desktop-*.jar"))
        if len(jars) != 1 or jars[0].is_symlink() or not jars[0].is_file():
            raise RuntimeError("Expected exactly one desktop application JAR")
        package = jars[0]
    with ZipFile(package) as archive:
        names = archive.namelist()
        for entry, original in files.items():
            if names.count(entry) != 1 or original.stat().st_size == 0:
                raise RuntimeError(f"Missing, duplicate or empty runtime file: {entry}")
            with archive.open(entry) as actual, original.open("rb") as expected:
                if digest(actual) != digest(expected):
                    raise RuntimeError(f"Bundled runtime differs from staged file: {entry}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("package", type=Path)
    parser.add_argument("target", choices=("arm64-v8a", "x86_64", "linux-x86_64", "windows-x86_64"))
    args = parser.parse_args()
    verify(args.package, args.target)
