"""Stage the pinned CLI for manual IKEv2 and OpenConnect profiles at packaging time."""
import argparse
import os
import subprocess
import tempfile
from pathlib import Path

from desktop.scripts.native.singbox import stage as singbox

ROOT = Path(__file__).resolve().parents[1]
VERSION = "1.15.0-beta.6"
MAX_RUNTIME_BYTES = 256 * 1024 * 1024  # Desktop extraction limit
REVISION = "ad93cbc1c4088f025dcc57842f66e76cb8c29085"
UPSTREAM = "https://github.com/SagerNet/sing-box"
# Release asset size and digest from https://api.github.com/repos/SagerNet/sing-box/releases/tags/v1.15.0-beta.6
TARGETS = {
    "arm64-v8a": ("android", "arm64", 20987175, "b32605c9dcd0a13b7cb15e0157b744691efbb9a7d42da5c06f6517abcbf6a8e2"),
    "x86_64": ("android", "amd64", 22772345, "5f1523611c27504cb6a378781772e18d074953bca5729f59adaac81a62d32242"),
    "linux-x86_64": ("linux", "amd64", 26498624, "740f5378fe1b4c31385755837ebfbd3a87aed2c70dbbd6fd43331202e7d0d340"),
    "windows-x86_64": ("windows", "amd64", 27641451, "6e05b5df8eebfcaa2057d6f4e0cffabfee5794c312540819743e3849908e2374"),
}


def specification(target):
    platform, arch, size, digest = TARGETS[target]
    prefix = f"sing-box-{VERSION}-{platform}-{arch}"
    extension = "zip" if platform == "windows" else "tar.gz"
    name = f"{prefix}.{extension}"
    binary = "sing-box.exe" if platform == "windows" else "sing-box"
    files = [binary, "LICENSE"]
    if platform != "android":
        # Verify the full release archive, but Naive's library isn't used by either endpoint.
        files.append("libcronet.dll" if platform == "windows" else "libcronet.so")
    return {
        "archive_name": name,
        "archive_url": f"{UPSTREAM}/releases/download/v{VERSION}/{name}",
        "archive_format": extension,
        "archive_size": size,
        "archive_sha256": digest,
        "files": {
            f"{prefix}/{entry}": {"resource_name": entry, "executable": entry == binary}
            for entry in files
        },
    }


def verify_build(binary, platform, arch):
    # Read Go build metadata without executing a foreign-architecture Android CLI.
    metadata = subprocess.check_output(["go", "version", "-m", str(binary)], text=True, timeout=30)
    settings = {}
    for line in metadata.splitlines():
        fields = line.strip().split(maxsplit=1)
        if len(fields) == 2 and fields[0] == "build":
            key, _, value = fields[1].partition("=")
            settings[key] = value.strip('"')
    if settings.get("GOOS") != platform or settings.get("GOARCH") != arch:
        raise RuntimeError(f"Unexpected endpoint runtime platform, expected {platform}/{arch}")
    tags = set(settings.get("-tags", "").split(","))
    if not {"with_ikev2", "with_openconnect"}.issubset(tags):
        raise RuntimeError("Endpoint runtime lacks with_ikev2 or with_openconnect")


def stage(target, root=ROOT):
    platform, arch, _, _ = TARGETS[target]
    name = "sing-box.exe" if platform == "windows" else "sing-box"
    with tempfile.TemporaryDirectory(dir=root, prefix=".ozero-endpoint-") as directory:
        staged = singbox.stage_target(target, specification(target), Path(directory))
        if not 0 < (staged / name).stat().st_size <= MAX_RUNTIME_BYTES:
            raise RuntimeError(f"Invalid endpoint runtime size for {target}")
        verify_build(staged / name, platform, arch)
        if platform == "android":
            build = root / "engine-singbox/build"
            binary = build / "native" / target / "libozero_endpoint.so"
            notices = build / "endpoint-assets/endpoint"
            notices.mkdir(parents=True, exist_ok=True)
            (notices / "SOURCE.txt").write_text(
                f"sing-box {VERSION}, GPL-3.0-or-later\n{UPSTREAM}/tree/{REVISION}\n",
                encoding="utf-8",
            )
        else:
            notices = root / "desktop/src/main/resources/native/endpoint" / target
            binary = notices / name
            notices.mkdir(parents=True, exist_ok=True)
        binary.parent.mkdir(parents=True, exist_ok=True)
        os.replace(staged / "LICENSE", notices / "LICENSE")
        os.replace(staged / name, binary)
    print(f"Verified sing-box {VERSION} for {target} with IKEv2 and OpenConnect")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--target", required=True, choices=TARGETS)
    stage(parser.parse_args().target)
