#!/usr/bin/env python3

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path, PurePosixPath


REPOSITORY_ROOT = Path(__file__).resolve().parents[3]
WORKFLOW_NAME = "Desktop packages"
WORKFLOW_PATH = ".github/workflows/desktop.yml"
MAX_ARCHIVE_BYTES = 2_000_000_000
MAX_EXTRACTED_BYTES = 2_000_000_000
LINUX_EXECUTABLES = {
    "warp": {"warp/linux-x86_64/awg"},
    "masque": {"masque/linux-x86_64/ozero-masque-ready"},
}

PLATFORMS = {
    "linux": {
        "hev": ("linux-x86_64", "linux-x86_64/hev-socks5-tunnel", {"linux-x86_64/hev-socks5-tunnel", "linux-x86_64/hev-runtime.sha256", "linux-x86_64/hev-runtime-version.txt"}),
        "warp": ("warp/linux-x86_64", "warp/linux-x86_64/amneziawg-go", {"warp/linux-x86_64/amneziawg-go", "warp/linux-x86_64/awg"}),
        "masque": ("masque/linux-x86_64", "masque/linux-x86_64/usque", {"masque/linux-x86_64/usque", "masque/linux-x86_64/ozero-masque-ready"}),
        "singbox": ("singbox/linux-x86_64", "singbox/linux-x86_64/sing-box", {"singbox/linux-x86_64/sing-box"}),
        "byedpi": ("byedpi/linux-x86_64", "byedpi/linux-x86_64/ciadpi", {"byedpi/linux-x86_64/ciadpi"}),
        "masterdns": ("masterdns/linux-x86_64", "masterdns/linux-x86_64/masterdnsvpn-client", {"masterdns/linux-x86_64/masterdnsvpn-client"}),
        "opera": ("opera/linux-x86_64", "opera/linux-x86_64/opera-proxy", {"opera/linux-x86_64/opera-proxy"}),
        "fptn": ("fptn/linux-x86_64", "fptn/linux-x86_64/fptn-desktop-host", {"fptn/linux-x86_64/fptn-desktop-host", "fptn/linux-x86_64/libfptn_desktop_host.so"}),
        "urnetwork-sdk": ("urnetwork-sdk/linux-x86_64", "urnetwork-sdk/linux-x86_64/libURnetworkSdk.so", {"urnetwork-sdk/linux-x86_64/libURnetworkSdk.so", "urnetwork-sdk/linux-x86_64/LICENSE", "urnetwork-sdk/linux-x86_64/THIRD-PARTY-LICENSES.txt"}),
    },
    "windows": {
        "hev": ("windows-x86_64", "windows-x86_64/hev-socks5-tunnel.exe", {"windows-x86_64/hev-socks5-tunnel.exe", "windows-x86_64/wintun.dll"}),
        "warp": ("warp/windows-x86_64", "warp/windows-x86_64/amneziawg.exe", {"warp/windows-x86_64/amneziawg.exe", "warp/windows-x86_64/wintun.dll"}),
        "tgwss-underlay": ("tgwss-underlay/windows-x86_64", "tgwss-underlay/windows-x86_64/ozero-tgwss-underlay.exe", {"tgwss-underlay/windows-x86_64/ozero-tgwss-underlay.exe"}),
        "masque": ("masque/windows-x86_64", "masque/windows-x86_64/usque.exe", {"masque/windows-x86_64/usque.exe", "masque/windows-x86_64/ozero-masque-ready.exe", "masque/windows-x86_64/wintun.dll"}),
        "singbox": ("singbox/windows-x86_64", "singbox/windows-x86_64/sing-box.exe", {"singbox/windows-x86_64/sing-box.exe"}),
        "byedpi": ("byedpi/windows-x86_64", "byedpi/windows-x86_64/ciadpi.exe", {"byedpi/windows-x86_64/ciadpi.exe"}),
        "masterdns": ("masterdns/windows-x86_64", "masterdns/windows-x86_64/masterdnsvpn-client.exe", {"masterdns/windows-x86_64/masterdnsvpn-client.exe"}),
        "opera": ("opera/windows-x86_64", "opera/windows-x86_64/opera-proxy.exe", {"opera/windows-x86_64/opera-proxy.exe"}),
        "fptn": ("fptn/windows-x86_64", "fptn/windows-x86_64/fptn-desktop-host.exe", {"fptn/windows-x86_64/fptn-desktop-host.exe", "fptn/windows-x86_64/fptn_desktop_host.dll", "fptn/windows-x86_64/wintun.dll"}),
        "urnetwork-sdk": ("urnetwork-sdk/windows-x86_64", "urnetwork-sdk/windows-x86_64/URnetworkSdk.dll", {"urnetwork-sdk/windows-x86_64/URnetworkSdk.dll", "urnetwork-sdk/windows-x86_64/LICENSE", "urnetwork-sdk/windows-x86_64/THIRD-PARTY-LICENSES.txt"}),
    },
}


class FetchError(RuntimeError):
    pass


def gh(arguments: list[str], *, output: Path | None = None) -> bytes:
    command = ["gh", *arguments]
    try:
        if output is None:
            result = subprocess.run(command, cwd=REPOSITORY_ROOT, check=False, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
            if result.returncode:
                raise FetchError("GitHub CLI request failed.")
            return result.stdout
        with output.open("wb") as stream:
            result = subprocess.run(command, cwd=REPOSITORY_ROOT, check=False, stdout=stream, stderr=subprocess.DEVNULL)
        if result.returncode:
            output.unlink(missing_ok=True)
            raise FetchError("GitHub CLI request failed.")
        return b""
    except FileNotFoundError as error:
        raise FetchError("GitHub CLI (gh) is required and must be authenticated.") from error


def gh_json(arguments: list[str]) -> dict:
    try:
        value = json.loads(gh(arguments))
    except (json.JSONDecodeError, UnicodeDecodeError) as error:
        raise FetchError("GitHub CLI returned invalid JSON.") from error
    if not isinstance(value, dict):
        raise FetchError("GitHub CLI returned an unexpected response.")
    return value


def artifact_name(platform: str, component: str) -> str:
    return f"native-{platform}-{component}"


def parse_digest(value: object) -> str:
    if not isinstance(value, str) or not re.fullmatch(r"sha256:[0-9a-f]{64}", value):
        raise FetchError("An artifact is missing its GitHub SHA-256 digest.")
    return value.removeprefix("sha256:")


def validate_member(name: str, prefix: str) -> tuple[str, bool]:
    if not name or "\\" in name or "\x00" in name or name.startswith("/"):
        raise FetchError("Artifact contains an unsafe archive path.")
    raw_parts = name.rstrip("/").split("/")
    path = PurePosixPath(name)
    if path.is_absolute() or any(part in ("", ".", "..") for part in raw_parts) or ":" in raw_parts[0]:
        raise FetchError("Artifact contains an unsafe archive path.")
    normalized = path.as_posix().rstrip("/")
    is_directory = name.endswith("/")
    if not (normalized == prefix or normalized.startswith(prefix + "/")):
        raise FetchError("Artifact contains a path outside its component allowlist.")
    return normalized, is_directory


def extract_artifact(archive_path: Path, digest: str, destination: Path, prefix: str, required: set[str]) -> None:
    if archive_path.stat().st_size > MAX_ARCHIVE_BYTES:
        raise FetchError("Artifact archive exceeds the size limit.")
    hasher = hashlib.sha256()
    with archive_path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            hasher.update(block)
    if hasher.hexdigest() != digest:
        raise FetchError("GitHub artifact SHA-256 mismatch.")

    destination.mkdir(parents=True, exist_ok=True)
    seen: set[str] = set()
    total_size = 0
    declared_size = 0
    try:
        with zipfile.ZipFile(archive_path) as archive:
            for item in archive.infolist():
                name, is_directory = validate_member(item.filename, prefix)
                mode = item.external_attr >> 16
                if stat.S_ISLNK(mode) or stat.S_ISCHR(mode) or stat.S_ISBLK(mode) or stat.S_ISFIFO(mode):
                    raise FetchError("Artifact contains a non-regular filesystem entry.")
                if is_directory:
                    continue
                if name in seen or item.file_size < 0:
                    raise FetchError("Artifact contains a duplicate or invalid file entry.")
                seen.add(name)
                declared_size += item.file_size
                if declared_size > MAX_EXTRACTED_BYTES:
                    raise FetchError("Artifact expands beyond the size limit.")
                target = destination.joinpath(*PurePosixPath(name).parts)
                target.parent.mkdir(parents=True, exist_ok=True)
                with archive.open(item, "r") as source, target.open("xb") as output:
                    while block := source.read(1024 * 1024):
                        total_size += len(block)
                        if total_size > MAX_EXTRACTED_BYTES:
                            raise FetchError("Artifact expands beyond the size limit.")
                        output.write(block)
    except (OSError, zipfile.BadZipFile, RuntimeError) as error:
        raise FetchError("GitHub artifact archive could not be safely extracted.") from error
    if not required <= seen:
        raise FetchError("Artifact is missing required native runtime files.")


def ensure_no_symlink_ancestors(root: Path, target: Path) -> None:
    current = root
    if current.is_symlink():
        raise FetchError("Refusing to write through a symbolic link in the native resource path.")
    relative = target.relative_to(root)
    for part in relative.parts[:-1]:
        current /= part
        if current.is_symlink():
            raise FetchError("Refusing to write through a symbolic link in the native resource path.")
    if target.is_symlink():
        raise FetchError("Refusing to replace a symbolic link in the native resource path.")


def publish(staged_root: Path, native_root: Path, prefixes: list[str]) -> None:
    native_root.parent.mkdir(parents=True, exist_ok=True)
    if native_root.is_symlink():
        raise FetchError("Refusing to replace a symbolic link native resource root.")
    native_root.mkdir(parents=True, exist_ok=True)
    targets: list[tuple[Path, Path, Path | None]] = []
    for index, prefix in enumerate(prefixes):
        source = staged_root.joinpath(*PurePosixPath(prefix).parts)
        target = native_root.joinpath(*PurePosixPath(prefix).parts)
        ensure_no_symlink_ancestors(native_root, target)
        if not source.is_dir() or source.is_symlink():
            raise FetchError("Validated artifact staging directory is missing.")
        if target.exists() and not target.is_dir():
            raise FetchError("Refusing to replace a non-directory native resource path.")
        backup = staged_root / f"backup-{index}" if target.exists() else None
        targets.append((source, target, backup))

    published: list[tuple[Path, Path, Path | None]] = []
    try:
        for source, target, backup in targets:
            target.parent.mkdir(parents=True, exist_ok=True)
            if backup is not None:
                os.replace(target, backup)
            try:
                os.replace(source, target)
            except Exception:
                if backup is not None:
                    os.replace(backup, target)
                raise
            published.append((source, target, backup))
    except Exception as error:
        for source, target, backup in reversed(published):
            if target.exists():
                os.replace(target, source)
            if backup is not None and backup.exists():
                os.replace(backup, target)
        raise FetchError("Unable to publish validated runtimes; previous resources were restored.") from error
    for _, _, backup in published:
        if backup is not None:
            shutil.rmtree(backup)


def fetch(run_id: str, source_sha: str, platform: str) -> None:
    if not re.fullmatch(r"[0-9]+", run_id):
        raise FetchError("Run ID must be a positive integer.")
    if not re.fullmatch(r"[0-9a-f]{40,64}", source_sha):
        raise FetchError("Source SHA must be a full hexadecimal commit SHA.")
    if platform not in PLATFORMS:
        raise FetchError("Unsupported native platform.")

    repository_response = gh_json(["repo", "view", "--json", "nameWithOwner"])
    repository = repository_response.get("nameWithOwner")
    if not isinstance(repository, str) or not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository):
        raise FetchError("Unable to determine the current GitHub repository.")
    run = gh_json(["api", f"repos/{repository}/actions/runs/{run_id}"])
    if (run.get("id") != int(run_id) or run.get("name") != WORKFLOW_NAME
            or run.get("path") != WORKFLOW_PATH or run.get("head_sha") != source_sha
            or run.get("status") != "completed" or run.get("conclusion") != "success"):
        raise FetchError("Run must be a successful Desktop packages workflow for the exact requested source SHA.")

    artifact_response = gh_json(["api", f"repos/{repository}/actions/runs/{run_id}/artifacts"])
    artifacts = artifact_response.get("artifacts")
    if not isinstance(artifacts, list):
        raise FetchError("GitHub returned an invalid artifact listing.")
    expected_components = PLATFORMS[platform]
    selected: dict[str, dict] = {}
    for artifact in artifacts:
        if not isinstance(artifact, dict):
            continue
        name = artifact.get("name")
        if isinstance(name, str) and name.startswith(f"native-{platform}-"):
            component = name.removeprefix(f"native-{platform}-")
            if component not in expected_components or name in selected or artifact.get("expired"):
                raise FetchError("Run contains an unexpected, duplicate, or expired native artifact.")
            selected[component] = artifact
    if selected.keys() != expected_components.keys():
        raise FetchError("Run does not contain the complete expected native artifact set.")

    resource_root = REPOSITORY_ROOT / "desktop/src/main/resources"
    for directory in (REPOSITORY_ROOT, REPOSITORY_ROOT / "desktop", REPOSITORY_ROOT / "desktop/src",
                      REPOSITORY_ROOT / "desktop/src/main", resource_root):
        if directory.is_symlink() or not directory.is_dir():
            raise FetchError("Desktop resource path must exist as a real directory, not a symbolic link.")
    native_root = resource_root / "native"
    if native_root.is_symlink():
        raise FetchError("Refusing to replace a symbolic link native resource root.")
    with tempfile.TemporaryDirectory(prefix="ozero-native-fetch-", dir=resource_root) as directory:
        temporary_root = Path(directory)
        download_root = temporary_root / "archives"
        stage_root = temporary_root / "stage"
        download_root.mkdir()
        prefixes: list[str] = []
        executable_paths: set[str] = set()
        for component, (prefix, required_primary, required) in expected_components.items():
            artifact = selected[component]
            digest = parse_digest(artifact.get("digest"))
            artifact_id = artifact.get("id")
            if type(artifact_id) is not int or artifact_id <= 0:
                raise FetchError("GitHub returned an invalid artifact ID.")
            archive_path = download_root / f"{component}.zip"
            gh(["api", f"repos/{repository}/actions/artifacts/{artifact_id}/zip"], output=archive_path)
            extract_artifact(archive_path, digest, stage_root, prefix, required)
            prefixes.append(prefix)
            executable_paths.add(required_primary)
            if platform == "linux":
                executable_paths.update(LINUX_EXECUTABLES.get(component, set()))
        for relative in executable_paths:
            (stage_root / relative).chmod(0o755)
        publish(stage_root, native_root, prefixes)
    print(f"Fetched verified {platform} native runtimes from run {run_id} at {source_sha}.")


def main() -> int:
    parser = argparse.ArgumentParser(description="Fetch desktop native runtimes from a verified GitHub Actions run.")
    parser.add_argument("--run-id", required=True, help="Successful Desktop packages workflow run ID")
    parser.add_argument("--sha", required=True, help="Exact full source commit SHA for the workflow run")
    parser.add_argument("--platform", choices=sorted(PLATFORMS), required=True)
    arguments = parser.parse_args()
    try:
        fetch(arguments.run_id, arguments.sha, arguments.platform)
    except FetchError as error:
        print(str(error), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
