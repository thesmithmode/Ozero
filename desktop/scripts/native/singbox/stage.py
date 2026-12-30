import argparse
import hashlib
import json
import os
import shutil
import stat
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.request
import zipfile
from pathlib import Path, PurePosixPath


SCRIPT_DIRECTORY = Path(__file__).resolve().parent
REPOSITORY_ROOT = SCRIPT_DIRECTORY.parents[3]
MANIFEST_PATH = SCRIPT_DIRECTORY / "manifest.json"
RESOURCE_ROOT = REPOSITORY_ROOT / "desktop/src/main/resources/native/singbox"
USER_AGENT = "Ozero-Desktop-Runtime-Stager"


def fail(message):
    raise RuntimeError(message)


def read_manifest():
    manifest = json.loads(MANIFEST_PATH.read_text(encoding="utf-8"))
    if manifest.get("repository") != "SagerNet/sing-box":
        fail("Unexpected sing-box repository in runtime manifest.")
    if not manifest.get("targets"):
        fail("Runtime manifest has no targets.")
    return manifest


def selected_targets(manifest):
    parser = argparse.ArgumentParser()
    parser.add_argument("--target", action="append", choices=manifest["targets"])
    arguments = parser.parse_args()
    return arguments.target or list(manifest["targets"])


def _is_timeout_failure(error):
    if isinstance(error, TimeoutError):
        return True
    if isinstance(error, urllib.error.URLError):
        return _is_timeout_failure(error.reason) if isinstance(error.reason, BaseException) else False
    return False


def _download_archive_once(request, archive_path, target_name, expected_size):
    digest = hashlib.sha256()
    byte_count = 0
    with urllib.request.urlopen(request, timeout=90) as response:
        with archive_path.open("wb") as destination:
            while block := response.read(1024 * 1024):
                byte_count += len(block)
                if byte_count > expected_size:
                    fail(f"{target_name} archive exceeds its manifest size.")
                destination.write(block)
                digest.update(block)
    return byte_count, digest


def download_archive(target_name, specification, temporary_directory):
    archive_path = temporary_directory / specification["archive_name"]
    request = urllib.request.Request(
        specification["archive_url"],
        headers={"User-Agent": USER_AGENT},
    )
    expected_size = specification["archive_size"]
    for attempt in range(3):
        try:
            byte_count, digest = _download_archive_once(request, archive_path, target_name, expected_size)
        except (TimeoutError, urllib.error.URLError) as error:
            if not _is_timeout_failure(error) or attempt == 2:
                raise
            time.sleep(0.25 * (attempt + 1))
            continue
        if byte_count != expected_size:
            fail(
                f"{target_name} archive size mismatch: expected "
                f"{expected_size}, received {byte_count}."
            )
        if digest.hexdigest() != specification["archive_sha256"]:
            fail(f"{target_name} archive SHA-256 mismatch.")
        return archive_path
    raise AssertionError("unreachable download retry state")


def write_member(stream, output_directory, resource_name, executable):
    if PurePosixPath(resource_name).name != resource_name:
        fail("Runtime resource names must be simple filenames.")
    output_path = output_directory / resource_name
    with output_path.open("wb") as destination:
        shutil.copyfileobj(stream, destination)
    if executable and os.name != "nt":
        output_path.chmod(stat.S_IRUSR | stat.S_IWUSR | stat.S_IXUSR |
                          stat.S_IRGRP | stat.S_IXGRP |
                          stat.S_IROTH | stat.S_IXOTH)
    else:
        output_path.chmod(stat.S_IRUSR | stat.S_IWUSR |
                          stat.S_IRGRP | stat.S_IROTH)


def stage_tar_archive(archive_path, specification, output_directory):
    expected_names = set(specification["files"])
    with tarfile.open(archive_path, "r:gz") as archive:
        members = archive.getmembers()
        if any(not (member.isfile() or member.isdir()) for member in members):
            fail("Unexpected link or special file in sing-box tar archive.")
        file_members = [member for member in members if member.isfile()]
        if len(file_members) != len(expected_names):
            fail("Unexpected duplicate file entries in sing-box Linux archive.")
        if {member.name for member in file_members} != expected_names:
            fail("Unexpected file list in sing-box Linux archive.")
        for archive_name, file_specification in specification["files"].items():
            member = archive.getmember(archive_name)
            source = archive.extractfile(member)
            if source is None:
                fail(f"Could not read {archive_name} from sing-box archive.")
            with source:
                write_member(
                    source,
                    output_directory,
                    file_specification["resource_name"],
                    file_specification["executable"],
                )


def stage_zip_archive(archive_path, specification, output_directory):
    expected_names = set(specification["files"])
    with zipfile.ZipFile(archive_path) as archive:
        members = [member for member in archive.infolist() if not member.is_dir()]
        actual_names = {member.filename for member in members}
        if actual_names != expected_names:
            fail("Unexpected file list in sing-box Windows archive.")
        if len(actual_names) != len(members):
            fail("Duplicate file entries in sing-box Windows archive.")
        for member in members:
            mode = member.external_attr >> 16
            if stat.S_ISLNK(mode):
                fail("Unexpected symbolic link in sing-box Windows archive.")
        for archive_name, file_specification in specification["files"].items():
            with archive.open(archive_name) as source:
                write_member(
                    source,
                    output_directory,
                    file_specification["resource_name"],
                    file_specification["executable"],
                )


def stage_target(target_name, specification, temporary_directory):
    archive_path = download_archive(target_name, specification, temporary_directory)
    output_directory = temporary_directory / "resources" / target_name
    output_directory.mkdir(parents=True)
    archive_format = specification["archive_format"]
    if archive_format == "tar.gz":
        stage_tar_archive(archive_path, specification, output_directory)
    elif archive_format == "zip":
        stage_zip_archive(archive_path, specification, output_directory)
    else:
        fail(f"Unsupported archive format for {target_name}.")
    return output_directory


def publish_resources(staged_resources, target_names):
    RESOURCE_ROOT.mkdir(parents=True, exist_ok=True)
    for target_name in target_names:
        destination = RESOURCE_ROOT / target_name
        if destination.is_symlink():
            fail(f"Refusing to replace symlink runtime directory: {destination}.")
        if destination.exists():
            shutil.rmtree(destination)
        os.replace(staged_resources[target_name], destination)


def main():
    manifest = read_manifest()
    target_names = selected_targets(manifest)
    with tempfile.TemporaryDirectory(prefix=".ozero-singbox-stage-", dir=REPOSITORY_ROOT) as temporary_name:
        temporary_directory = Path(temporary_name)
        staged_resources = {
            target_name: stage_target(target_name, manifest["targets"][target_name], temporary_directory)
            for target_name in target_names
        }
        publish_resources(staged_resources, target_names)
    print(f"Staged sing-box {manifest['version']} targets: {', '.join(target_names)}.")


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(f"sing-box runtime staging failed: {error}", file=sys.stderr)
        raise SystemExit(1)
