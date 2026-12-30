import argparse
import hashlib
import json
import os
import platform
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path, PurePosixPath


SCRIPT_DIRECTORY = Path(__file__).resolve().parent
REPOSITORY_ROOT = SCRIPT_DIRECTORY.parents[3]
MANIFEST_PATH = SCRIPT_DIRECTORY / "manifest.json"
RESOURCE_ROOT = REPOSITORY_ROOT / "desktop/src/main/resources/native/byedpi"
USER_AGENT = "Ozero-Desktop-Runtime-Stager"
MAX_ARCHIVE_SIZE = 32 * 1024 * 1024
MAX_EXECUTABLE_SIZE = 16 * 1024 * 1024
MAX_LICENSE_SIZE = 1024 * 1024
UPSTREAM_GIT_URL = "https://github.com/hufrea/byedpi.git"
UPSTREAM_SOURCE_COMMIT = "7efde1b1296eaaa187b70e951894dde17527489c"
SOCKET_MARK = 438


def fail(message):
    raise RuntimeError(message)


def read_manifest():
    manifest = json.loads(MANIFEST_PATH.read_text(encoding="utf-8"))
    if manifest.get("repository") != "hufrea/byedpi":
        fail("Unexpected ByeDPI repository in runtime manifest.")
    if manifest.get("source_commit") != UPSTREAM_SOURCE_COMMIT:
        fail("Unexpected ByeDPI source commit in runtime manifest.")
    patch = manifest.get("linux_source_patch", {})
    if patch.get("file") != "ciadpi-socket-mark.patch" or patch.get("socket_mark") != SOCKET_MARK:
        fail("Unexpected Linux ByeDPI socket-mark patch configuration.")
    if (
        not isinstance(patch.get("sha256"), str)
        or len(patch["sha256"]) != 64
        or any(character not in "0123456789abcdef" for character in patch["sha256"])
    ):
        fail("Invalid Linux ByeDPI socket-mark patch digest.")
    if set(manifest.get("targets", {})) != {"linux-x86_64", "windows-x86_64"}:
        fail("Runtime manifest must contain the Linux and Windows x86_64 targets.")
    license_specification = manifest.get("license", {})
    if license_specification.get("name") != "MIT":
        fail("Unexpected ByeDPI license in runtime manifest.")
    return manifest


def selected_targets(manifest):
    parser = argparse.ArgumentParser()
    parser.add_argument("--target", action="append", choices=manifest["targets"])
    arguments = parser.parse_args()
    return arguments.target or list(manifest["targets"])


def open_asset(url):
    """Retry short upstream overloads only, with all pins checked by the caller."""
    for attempt in range(3):
        request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
        try:
            return urllib.request.urlopen(request, timeout=90)
        except urllib.error.HTTPError as error:
            if error.code not in {502, 503, 504} or attempt == 2:
                raise
            error.close()
            time.sleep(2 ** attempt)


def download(url, destination, expected_size=None):
    digest = hashlib.sha256()
    byte_count = 0
    with open_asset(url) as response:
        with destination.open("wb") as output:
            while True:
                block = response.read(1024 * 1024)
                if not block:
                    break
                byte_count += len(block)
                if expected_size is not None and byte_count > expected_size:
                    fail("Downloaded runtime exceeds its pinned size.")
                output.write(block)
                digest.update(block)
    return byte_count, digest.hexdigest()


def _archive_pins(target_name, specification):
    archive_name = specification.get("archive_name")
    if (
        not isinstance(archive_name, str)
        or not archive_name
        or archive_name in {".", ".."}
        or any(
            not (character.isascii() and (character.isalnum() or character in "._-"))
            for character in archive_name
        )
    ):
        fail(f"{target_name} archive name is unsafe.")
    expected_size = specification.get("archive_size")
    if (
        not isinstance(expected_size, int)
        or isinstance(expected_size, bool)
        or not 1 <= expected_size <= MAX_ARCHIVE_SIZE
    ):
        fail(f"{target_name} archive size is invalid.")
    expected_digest = specification.get("archive_sha256")
    if (
        not isinstance(expected_digest, str)
        or len(expected_digest) != 64
        or any(character not in "0123456789abcdef" for character in expected_digest)
    ):
        fail(f"{target_name} archive SHA-256 is invalid.")
    return archive_name, expected_size, expected_digest


def download_archive(target_name, specification, temporary_directory):
    archive_name, expected_size, expected_digest = _archive_pins(target_name, specification)
    archive_path = temporary_directory / archive_name
    archive_url = specification["archive_url"]
    try:
        byte_count, digest = download(archive_url, archive_path, expected_size)
    except urllib.error.HTTPError as error:
        if error.code != 618:
            raise
        error.close()
        retry_url = add_cache_buster(archive_url, time.time_ns())
        byte_count, digest = download(retry_url, archive_path, expected_size)
    if byte_count != expected_size:
        fail(f"{target_name} archive size mismatch.")
    if digest != expected_digest:
        fail(f"{target_name} archive SHA-256 mismatch.")
    return archive_path


def add_cache_buster(url, value):
    parts = urllib.parse.urlsplit(url)
    query = urllib.parse.parse_qsl(parts.query, keep_blank_values=True)
    query.append(("ozero_retry", str(value)))
    return urllib.parse.urlunsplit(
        parts._replace(query=urllib.parse.urlencode(query))
    )


def safe_archive_path(name):
    path = PurePosixPath(name)
    return not path.is_absolute() and ".." not in path.parts and "\\" not in name


def ensure_directory_chain(directory):
    """Create a repository directory chain without following checked-out symlinks."""
    try:
        relative = directory.absolute().relative_to(REPOSITORY_ROOT)
    except ValueError:
        fail("Runtime output directory is outside the repository.")

    current = REPOSITORY_ROOT
    for component in relative.parts:
        current = current / component
        try:
            current.mkdir()
        except FileExistsError:
            pass
        try:
            mode = current.lstat().st_mode
        except OSError:
            fail("Could not inspect runtime output directory.")
        is_junction = getattr(current, "is_junction", None)
        if (
            stat.S_ISLNK(mode)
            or (is_junction is not None and is_junction())
            or not stat.S_ISDIR(mode)
        ):
            fail("Runtime output path contains a symlink or non-directory.")


def write_runtime(source, output_directory, resource_name, executable, windows=False):
    if PurePosixPath(resource_name).name != resource_name or "\\" in resource_name:
        fail("Runtime resource names must be simple filenames.")
    output_path = output_directory / resource_name
    with output_path.open("wb") as destination:
        shutil.copyfileobj(source, destination)
    if executable and not windows:
        output_path.chmod(
            stat.S_IRUSR | stat.S_IWUSR | stat.S_IXUSR |
            stat.S_IRGRP | stat.S_IXGRP |
            stat.S_IROTH | stat.S_IXOTH
        )
    else:
        output_path.chmod(stat.S_IRUSR | stat.S_IWUSR | stat.S_IRGRP | stat.S_IROTH)


def stage_tar_archive(archive_path, specification, output_directory):
    with tarfile.open(archive_path, "r:gz") as archive:
        members = archive.getmembers()
        if any(not safe_archive_path(member.name) for member in members):
            fail("Unsafe path in ByeDPI Linux archive.")
        if any(not (member.isfile() or member.isdir()) for member in members):
            fail("Unexpected link or special file in ByeDPI Linux archive.")
        matches = [member for member in members if member.name == specification["archive_member"]]
        if len(matches) != 1 or not matches[0].isfile():
            fail("Expected exactly one ByeDPI Linux executable in the archive.")
        source = archive.extractfile(matches[0])
        if source is None:
            fail("Could not read the ByeDPI Linux executable.")
        with source:
            write_runtime(
                source,
                output_directory,
                specification["resource_name"],
                specification["executable"],
            )


def stage_zip_archive(archive_path, specification, output_directory):
    with zipfile.ZipFile(archive_path) as archive:
        members = archive.infolist()
        if len({member.filename for member in members}) != len(members):
            fail("Duplicate entries in ByeDPI Windows archive.")
        for member in members:
            if not safe_archive_path(member.filename):
                fail("Unsafe path in ByeDPI Windows archive.")
            mode = member.external_attr >> 16
            if stat.S_ISLNK(mode):
                fail("Unexpected symbolic link in ByeDPI Windows archive.")
        matches = [member for member in members if member.filename == specification["archive_member"]]
        if len(matches) != 1 or matches[0].is_dir():
            fail("Expected exactly one ByeDPI Windows executable in the archive.")
        with archive.open(matches[0]) as source:
            write_runtime(
                source,
                output_directory,
                specification["resource_name"],
                specification["executable"],
                windows=True,
            )


def run_source_command(arguments, capture_output=False):
    try:
        return subprocess.run(
            arguments,
            check=True,
            text=True,
            stdout=subprocess.PIPE if capture_output else None,
        )
    except (OSError, subprocess.CalledProcessError):
        fail("Pinned ByeDPI source checkout or build failed.")


def stage_linux_source(manifest, specification, output_directory, temporary_directory):
    if platform.machine().lower() not in {"x86_64", "amd64"}:
        fail("Patched ByeDPI Linux runtime must be built on x86_64.")
    if specification.get("build") != "pinned-source-patch":
        fail("Unexpected ByeDPI Linux build mode.")

    patch_specification = manifest["linux_source_patch"]
    patch_path = SCRIPT_DIRECTORY / patch_specification["file"]
    patch_contents = patch_path.read_bytes()
    if hashlib.sha256(patch_contents).hexdigest() != patch_specification["sha256"]:
        fail("ByeDPI Linux socket-mark patch SHA-256 mismatch.")

    source_directory = temporary_directory / "upstream"
    run_source_command([
        "git", "clone", "--quiet", "--depth", "1", "--single-branch",
        "--branch", "v" + manifest["version"], UPSTREAM_GIT_URL, str(source_directory),
    ])
    revision = run_source_command(
        ["git", "-C", str(source_directory), "rev-parse", "HEAD"],
        capture_output=True,
    ).stdout.strip()
    if revision != manifest["source_commit"]:
        fail("ByeDPI release tag does not match its pinned source commit.")

    run_source_command([
        "git", "-C", str(source_directory), "apply", "--", str(patch_path),
    ])
    run_source_command(["make", "-C", str(source_directory)])

    executable = source_directory / "ciadpi"
    if executable.is_symlink() or not executable.is_file():
        fail("Patched ByeDPI Linux executable was not produced as a regular file.")
    size = executable.stat().st_size
    if size not in range(1, MAX_EXECUTABLE_SIZE + 1):
        fail("Patched ByeDPI Linux executable is empty or exceeds its size limit.")
    with executable.open("rb") as source:
        write_runtime(
            source,
            output_directory,
            specification["resource_name"],
            specification["executable"],
        )
    return source_directory / "LICENSE"


def read_source_license(path):
    """Read only the regular license from the verified local source checkout."""
    try:
        before = path.lstat()
        if not stat.S_ISREG(before.st_mode) or not 1 <= before.st_size <= MAX_LICENSE_SIZE:
            fail("ByeDPI source license is not a bounded regular file.")
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        with os.fdopen(fd, "rb") as source:
            opened = os.fstat(source.fileno())
            if not stat.S_ISREG(opened.st_mode) or (opened.st_dev, opened.st_ino) != (before.st_dev, before.st_ino):
                fail("ByeDPI source license changed while opening.")
            contents = source.read(MAX_LICENSE_SIZE + 1)
    except OSError:
        fail("Could not read the ByeDPI source license.")
    if not 1 <= len(contents) <= MAX_LICENSE_SIZE:
        fail("ByeDPI source license exceeds its size limit or is empty.")
    return contents


def stage_license(manifest, output_directory, source_path=None):
    specification = manifest["license"]
    if source_path is None:
        with open_asset(specification["url"]) as response:
            contents = response.read(MAX_LICENSE_SIZE + 1)
        if not 1 <= len(contents) <= MAX_LICENSE_SIZE:
            fail("ByeDPI downloaded license exceeds its size limit or is empty.")
    else:
        contents = read_source_license(source_path)
    blob_header = f"blob {len(contents)}\0".encode("ascii")
    digest = hashlib.sha1(blob_header + contents).hexdigest()
    if digest != specification["git_blob_sha1"]:
        fail("ByeDPI license does not match the pinned upstream source.")
    (output_directory / "LICENSE").write_bytes(contents)


def stage_target(target_name, specification, manifest, temporary_directory):
    output_directory = temporary_directory / "resources" / target_name
    output_directory.mkdir(parents=True)
    license_source = None
    if target_name == "linux-x86_64":
        license_source = stage_linux_source(manifest, specification, output_directory, temporary_directory)
    else:
        archive_path = download_archive(target_name, specification, temporary_directory)
        archive_format = specification["archive_format"]
        if archive_format == "zip":
            stage_zip_archive(archive_path, specification, output_directory)
        else:
            fail(f"Unsupported archive format for {target_name}.")
    stage_license(manifest, output_directory, license_source)
    return output_directory


def publish_resources(staged_resources, target_names, temporary_directory):
    ensure_directory_chain(RESOURCE_ROOT)
    moved_previous = []
    installed = []
    try:
        for target_name in target_names:
            destination = RESOURCE_ROOT / target_name
            if destination.is_symlink():
                fail(f"Refusing to replace symlink runtime directory: {destination}.")
            if destination.exists():
                if not destination.is_dir():
                    fail(f"Runtime destination is not a directory: {destination}.")
                previous = temporary_directory / f"previous-{target_name}"
                os.replace(destination, previous)
                moved_previous.append((previous, destination))
            os.replace(staged_resources[target_name], destination)
            installed.append(destination)
    except Exception:
        for destination in reversed(installed):
            shutil.rmtree(destination)
        for previous, destination in reversed(moved_previous):
            os.replace(previous, destination)
        raise
    for previous, _ in moved_previous:
        shutil.rmtree(previous)


def main():
    manifest = read_manifest()
    target_names = selected_targets(manifest)
    ensure_directory_chain(RESOURCE_ROOT.parent)
    with tempfile.TemporaryDirectory(
        prefix=".ozero-byedpi-stage-", dir=RESOURCE_ROOT.parent
    ) as temporary_name:
        temporary_directory = Path(temporary_name)
        staged_resources = {
            target_name: stage_target(
                target_name,
                manifest["targets"][target_name],
                manifest,
                temporary_directory,
            )
            for target_name in target_names
        }
        publish_resources(staged_resources, target_names, temporary_directory)
    print(f"Staged ByeDPI {manifest['version']} targets: {', '.join(target_names)}.")


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(f"ByeDPI runtime staging failed: {error}", file=sys.stderr)
        raise SystemExit(1)
