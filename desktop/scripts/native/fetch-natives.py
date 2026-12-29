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
MAX_REPORTED_ARTIFACT_BYTES = 2_000_000_000
WINDOWS_RESERVED_NAMES = {"CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$"}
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
        "opera": ("opera/linux-x86_64", "opera/linux-x86_64/opera-proxy", {"opera/linux-x86_64/opera-proxy"}),
        "fptn": ("fptn/linux-x86_64", "fptn/linux-x86_64/fptn-desktop-host", {"fptn/linux-x86_64/fptn-desktop-host", "fptn/linux-x86_64/libfptn_desktop_host.so"}),
        "urnetwork-sdk": ("urnetwork-sdk/linux-x86_64", "urnetwork-sdk/linux-x86_64/libURnetworkSdk.so", {"urnetwork-sdk/linux-x86_64/libURnetworkSdk.so", "urnetwork-sdk/linux-x86_64/LICENSE", "urnetwork-sdk/linux-x86_64/THIRD-PARTY-LICENSES.txt"}),
    },
    "windows": {
        "hev": ("windows-x86_64", "windows-x86_64/hev-socks5-tunnel.exe", {"windows-x86_64/hev-socks5-tunnel.exe", "windows-x86_64/wintun.dll"}),
        "warp": ("warp/windows-x86_64", "warp/windows-x86_64/amneziawg.exe", {"warp/windows-x86_64/amneziawg.exe", "warp/windows-x86_64/wintun.dll"}),
        "masque": ("masque/windows-x86_64", "masque/windows-x86_64/usque.exe", {"masque/windows-x86_64/usque.exe", "masque/windows-x86_64/ozero-masque-ready.exe", "masque/windows-x86_64/wintun.dll"}),
        "singbox": ("singbox/windows-x86_64", "singbox/windows-x86_64/sing-box.exe", {"singbox/windows-x86_64/sing-box.exe"}),
        "byedpi": ("byedpi/windows-x86_64", "byedpi/windows-x86_64/ciadpi.exe", {"byedpi/windows-x86_64/ciadpi.exe"}),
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
        return gh_download(command, output)
    except FileNotFoundError as error:
        raise FetchError("GitHub CLI (gh) is required and must be authenticated.") from error


def gh_download(command: list[str], output: Path) -> bytes:
    process = subprocess.Popen(command, cwd=REPOSITORY_ROOT, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    total = 0
    try:
        with output.open("wb") as stream:
            while block := process.stdout.read(1024 * 1024):
                total += len(block)
                if total > MAX_ARCHIVE_BYTES:
                    process.kill()
                    process.wait()
                    output.unlink(missing_ok=True)
                    raise FetchError("Artifact download exceeds the size limit.")
                stream.write(block)
        if process.wait():
            output.unlink(missing_ok=True)
            raise FetchError("GitHub CLI request failed.")
    except Exception:
        if process.poll() is None:
            process.kill()
            process.wait()
        output.unlink(missing_ok=True)
        raise
    return b""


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


def stage_local_archive(source_path: Path, destination_path: Path) -> None:
    if source_path.is_symlink():
        raise FetchError("Local native archive must be a regular file, not a symbolic link.")
    flags = os.O_RDONLY | getattr(os, "O_BINARY", 0) | getattr(os, "O_NOFOLLOW", 0)
    try:
        source_descriptor = os.open(source_path, flags)
        with os.fdopen(source_descriptor, "rb") as source, destination_path.open("xb") as destination:
            file_info = os.fstat(source.fileno())
            if not stat.S_ISREG(file_info.st_mode):
                raise FetchError("Local native archive must be a regular file.")
            if file_info.st_size > MAX_ARCHIVE_BYTES:
                raise FetchError("Local native archive exceeds the size limit.")
            total = 0
            while block := source.read(1024 * 1024):
                total += len(block)
                if total > MAX_ARCHIVE_BYTES:
                    raise FetchError("Local native archive exceeds the size limit.")
                destination.write(block)
    except FetchError:
        destination_path.unlink(missing_ok=True)
        raise
    except OSError as error:
        destination_path.unlink(missing_ok=True)
        raise FetchError("Unable to read a local native archive as a regular file.") from error


def validate_member(name: str, prefix: str) -> tuple[str, bool]:
    if not name or "\\" in name or "\x00" in name or name.startswith("/"):
        raise FetchError("Artifact contains an unsafe archive path.")
    raw_parts = name.rstrip("/").split("/")
    path = PurePosixPath(name)
    if path.is_absolute() or any(part in ("", ".", "..") for part in raw_parts):
        raise FetchError("Artifact contains an unsafe archive path.")
    for part in raw_parts:
        validate_windows_component(part)
    normalized = path.as_posix().rstrip("/")
    is_directory = name.endswith("/")
    if not (normalized == prefix or normalized.startswith(prefix + "/")):
        raise FetchError("Artifact contains a path outside its component allowlist.")
    return normalized, is_directory


def validate_windows_component(part: str) -> None:
    if any(ord(character) < 32 or character in '<>:"|?*' for character in part):
        raise FetchError("Artifact contains a path component that is unsafe on Windows.")
    if part.endswith((".", " ")):
        raise FetchError("Artifact contains a path component that is unsafe on Windows.")
    device_name = part.split(".", 1)[0].rstrip(" .").upper()
    if (device_name in WINDOWS_RESERVED_NAMES
            or re.fullmatch(r"(?:COM|LPT)(?:[1-9]|[¹²³])", device_name)):
        raise FetchError("Artifact contains a reserved Windows device name.")


def validate_zip_entry(item: zipfile.ZipInfo, is_directory: bool) -> None:
    mode = item.external_attr >> 16
    file_type = stat.S_IFMT(mode)
    expected_type = stat.S_IFDIR if is_directory else stat.S_IFREG
    if file_type not in (0, expected_type):
        raise FetchError("Artifact contains a non-regular filesystem entry.")
    if item.external_attr & 0x400:
        raise FetchError("Artifact contains a Windows reparse-point entry.")
    if item.flag_bits & 0x1 or item.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
        raise FetchError("Artifact contains an unsupported ZIP entry type.")


def extract_member(archive: zipfile.ZipFile, item: zipfile.ZipInfo, target: Path, total_size: int) -> int:
    target.parent.mkdir(parents=True, exist_ok=True)
    with archive.open(item, "r") as source, target.open("xb") as output:
        while block := source.read(1024 * 1024):
            total_size += len(block)
            if total_size > MAX_EXTRACTED_BYTES:
                raise FetchError("Artifact expands beyond the size limit.")
            output.write(block)
    return total_size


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
    seen_casefolded: set[str] = set()
    total_size = 0
    declared_size = 0
    try:
        with zipfile.ZipFile(archive_path) as archive:
            for item in archive.infolist():
                name, is_directory = validate_member(item.filename, prefix)
                validate_zip_entry(item, is_directory)
                if is_directory:
                    continue
                if name in seen or name.casefold() in seen_casefolded or item.file_size < 0:
                    raise FetchError("Artifact contains a duplicate or invalid file entry.")
                seen.add(name)
                seen_casefolded.add(name.casefold())
                declared_size += item.file_size
                if declared_size > MAX_EXTRACTED_BYTES:
                    raise FetchError("Artifact expands beyond the size limit.")
                target = destination.joinpath(*PurePosixPath(name).parts)
                total_size = extract_member(archive, item, target, total_size)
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


def publication_targets(staged_root: Path, native_root: Path, prefixes: list[str]) -> list[tuple[Path, Path, Path | None]]:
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
    return targets


def publish(staged_root: Path, native_root: Path, prefixes: list[str]) -> None:
    targets = publication_targets(staged_root, native_root, prefixes)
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


def verified_repository(run_id: str, source_sha: str, platform: str) -> str:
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
            or run.get("status") != "completed"):
        raise FetchError("Run must be a completed Desktop packages workflow for the exact requested source SHA.")
    return repository


def verify_jobs(repository: str, run_id: str, platform: str) -> None:
    job_response = gh_json(["api", f"repos/{repository}/actions/runs/{run_id}/jobs?per_page=100&filter=latest"])
    jobs = job_response.get("jobs")
    if not isinstance(jobs, list):
        raise FetchError("GitHub returned an invalid workflow job listing.")
    expected_components = PLATFORMS[platform]
    job_prefix = "Linux native — " if platform == "linux" else "Windows native — "
    successful_jobs: set[str] = set()
    for job in jobs:
        if not isinstance(job, dict):
            continue
        name = job.get("name")
        if isinstance(name, str) and name.startswith(job_prefix):
            component = name.removeprefix(job_prefix)
            if component not in expected_components or job.get("status") != "completed" or job.get("conclusion") != "success":
                raise FetchError("A required native runtime job did not succeed.")
            if component in successful_jobs:
                raise FetchError("Workflow contains a duplicate native runtime job.")
            successful_jobs.add(component)
    if successful_jobs != expected_components.keys():
        raise FetchError("Run does not contain the complete successful native job set for this platform.")


def select_artifacts(repository: str, run_id: str, platform: str) -> dict[str, dict]:
    expected_components = PLATFORMS[platform]
    artifact_response = gh_json(["api", f"repos/{repository}/actions/runs/{run_id}/artifacts?per_page=100"])
    artifacts = artifact_response.get("artifacts")
    if not isinstance(artifacts, list):
        raise FetchError("GitHub returned an invalid artifact listing.")
    selected: dict[str, dict] = {}
    for artifact in artifacts:
        if not isinstance(artifact, dict):
            continue
        name = artifact.get("name")
        if isinstance(name, str) and name.startswith(f"native-{platform}-"):
            component = name.removeprefix(f"native-{platform}-")
            if component not in expected_components or component in selected or artifact.get("expired"):
                raise FetchError("Run contains an unexpected, duplicate, or expired native artifact.")
            size = artifact.get("size_in_bytes")
            if type(size) is not int or size <= 0 or size > MAX_REPORTED_ARTIFACT_BYTES:
                raise FetchError("Native artifact has a missing or excessive reported size.")
            selected[component] = artifact
    if selected.keys() != expected_components.keys():
        raise FetchError("Run does not contain the complete expected native artifact set.")
    return selected


def prepare_resource_paths(archive_dir: Path | None) -> tuple[Path, Path, Path | None]:
    resource_root = REPOSITORY_ROOT / "desktop/src/main/resources"
    for directory in (REPOSITORY_ROOT, REPOSITORY_ROOT / "desktop", REPOSITORY_ROOT / "desktop/src",
                      REPOSITORY_ROOT / "desktop/src/main", resource_root):
        if directory.is_symlink() or not directory.is_dir():
            raise FetchError("Desktop resource path must exist as a real directory, not a symbolic link.")
    native_root = resource_root / "native"
    if native_root.is_symlink():
        raise FetchError("Refusing to replace a symbolic link native resource root.")
    if archive_dir is not None:
        archive_dir = archive_dir.absolute()
        if archive_dir.is_symlink() or not archive_dir.is_dir():
            raise FetchError("Archive directory must exist as a real directory, not a symbolic link.")
    return resource_root, native_root, archive_dir


def stage_artifact(repository: str, artifact: dict, archive_dir: Path | None, download_root: Path,
                   stage_root: Path, prefix: str, required: set[str]) -> None:
    digest = parse_digest(artifact.get("digest"))
    artifact_id = artifact.get("id")
    if type(artifact_id) is not int or artifact_id <= 0:
        raise FetchError("GitHub returned an invalid artifact ID.")
    if archive_dir is None:
        archive_path = download_root / f"{artifact['name']}.zip"
        gh(["api", f"repos/{repository}/actions/artifacts/{artifact_id}/zip"], output=archive_path)
    else:
        local_archive_path = archive_dir / f"{artifact['name']}.zip"
        if local_archive_path.is_symlink() or not local_archive_path.is_file():
            raise FetchError("A required native artifact ZIP is missing or is not a regular file.")
        archive_path = download_root / f"{artifact['name']}.zip"
        stage_local_archive(local_archive_path, archive_path)
    extract_artifact(archive_path, digest, stage_root, prefix, required)


def fetch(run_id: str, source_sha: str, platform: str, archive_dir: Path | None = None) -> None:
    repository = verified_repository(run_id, source_sha, platform)
    verify_jobs(repository, run_id, platform)
    selected = select_artifacts(repository, run_id, platform)
    resource_root, native_root, archive_dir = prepare_resource_paths(archive_dir)
    expected_components = PLATFORMS[platform]
    with tempfile.TemporaryDirectory(prefix="ozero-native-fetch-", dir=resource_root) as directory:
        temporary_root = Path(directory)
        download_root = temporary_root / "archives"
        stage_root = temporary_root / "stage"
        download_root.mkdir()
        prefixes: list[str] = []
        executable_paths: set[str] = set()
        for component, (prefix, required_primary, required) in expected_components.items():
            stage_artifact(repository, selected[component], archive_dir, download_root, stage_root, prefix, required)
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
    parser.add_argument("--run-id", required=True, help="Completed Desktop packages run ID with successful native jobs")
    parser.add_argument("--sha", required=True, help="Exact full source commit SHA for the workflow run")
    parser.add_argument("--platform", choices=sorted(PLATFORMS), required=True)
    parser.add_argument(
        "--archive-dir",
        type=Path,
        help="Use local native-<platform>-<component>.zip files while still checking live run metadata and digests",
    )
    arguments = parser.parse_args()
    try:
        fetch(arguments.run_id, arguments.sha, arguments.platform, arguments.archive_dir)
    except FetchError as error:
        print(str(error), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
