"""Android coverage task partition and artifact assembly."""
from pathlib import Path
import shutil
import sys
import tempfile

SHARDS = {
    "app": ("app",),
    "modules-1": ("buildSrc", "common-vpn", "engine-warp", "engine-urnetwork", "engine-byedpi", "engine-fptn", "engine-opera"),
    "modules-2": ("core-storage", "core-backup", "engines-core", "common-dns", "common-crypto", "common-net", "engine-tgwss", "engine-masterdns"),
    "modules-3": ("engine-singbox", "singbox-process", "singbox-core", "singbox-fmt", "singbox-config", "singbox-room", "singbox-subscription", "shared-warp-settings", "engine-masque"),
}


def tasks(shard: str) -> list[str]:
    result = []
    for module in SHARDS[shard]:
        test = "test" if module in ("buildSrc", "shared-warp-settings") else "testDebugUnitTest"
        result.extend(f":{module}:{task}" for task in (test, "jacocoTestReport", "jacocoTestCoverageVerification"))
    return result


def regular_tree(path: Path) -> bool:
    if path.is_symlink() or not path.is_dir():
        return False
    return all(
        not child.is_symlink() and (child.is_file() or child.is_dir())
        for child in path.rglob("*")
    )


def origin_matches(path: Path, expected: tuple[str, str]) -> bool:
    marker = path / "coverage-origin.txt"
    if path.is_symlink() or marker.is_symlink() or not marker.is_file() or not all(expected):
        return False
    try:
        return marker.read_bytes().strip() == " ".join(expected).encode()
    except OSError:
        return False


def assemble(root: Path, expected: tuple[str, str], missing: list[str]) -> None:
    """Copy verified shards into an owned, replaceable output directory."""
    destination = root / "coverage-android"
    owned_modules = {module for modules in SHARDS.values() for module in modules} | {"engine-gfvpn"}
    if destination.exists() or destination.is_symlink():
        if (not regular_tree(destination) or not origin_matches(destination, expected)
                or any(child.name not in owned_modules or not child.is_dir()
                       for child in destination.iterdir() if child.name != "coverage-origin.txt")):
            missing.append("Android output: unverified or foreign destination")
            return

    errors = []
    copies = []
    for shard, modules in SHARDS.items():
        source = root / f"coverage-android-{shard}"
        if not origin_matches(source, expected):
            errors.append(f"Android {shard}: missing or mismatched run/SHA")
            continue
        if shard == "app":
            modules = (*modules, "engine-gfvpn")
        for module in modules:
            path = source / module
            if not path.exists():
                errors.append(f"Android {shard}: missing module {module}")
                continue
            if not regular_tree(path):
                errors.append(f"Android {shard}: unsafe module {module}")
                continue
            copies.append((path, module))

    if errors:
        if destination.exists():
            shutil.rmtree(destination)
        missing.extend(errors)
        return

    with tempfile.TemporaryDirectory(dir=root) as temporary:
        staged = Path(temporary) / "coverage-android"
        staged.mkdir()
        for source, module in copies:
            shutil.copytree(source, staged / module)
        (staged / "coverage-origin.txt").write_text(" ".join(expected))
        if destination.exists():
            shutil.rmtree(destination)
        staged.rename(destination)


if __name__ == "__main__":
    if sys.argv[1] == "modules":
        print(" ".join(SHARDS[sys.argv[2]]))
    else:
        print(" ".join(tasks(sys.argv[1])))
