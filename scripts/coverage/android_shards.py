"""Android coverage task partition and artifact assembly."""
from pathlib import Path
import shutil
import sys

if __package__:
    from .aggregate_coverage import ANDROID_MODULES
else:
    from aggregate_coverage import ANDROID_MODULES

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


def assemble(root: Path, expected: tuple[str, str], missing: list[str]) -> None:
    """Move only owned modules after validating each shard's origin."""
    destination = root / "coverage-android"
    for shard, modules in SHARDS.items():
        source = root / f"coverage-android-{shard}"
        marker = source / "coverage-origin.txt"
        try:
            origin = marker.read_text().strip().split()
        except OSError:
            origin = []
        if tuple(origin) != expected or not all(expected):
            missing.append(f"Android {shard}: missing or mismatched run/SHA")
            continue
        for module in modules:
            path = source / module
            if not path.is_dir():
                missing.append(f"Android {shard}: missing module {module}")
                continue
            destination.mkdir(exist_ok=True)
            if (destination / module).exists():
                missing.append(f"Android {shard}: duplicate module {module}")
                continue
            shutil.move(str(path), str(destination / module))
    if not any(message.startswith("Android ") for message in missing):
        (destination / "coverage-origin.txt").write_text(" ".join(expected))


if __name__ == "__main__":
    if sys.argv[1] == "modules":
        print(" ".join(SHARDS[sys.argv[2]]))
    else:
        print(" ".join(tasks(sys.argv[1])))
