import argparse
import hashlib
import http.client
import json
import os
import shutil
import stat
import sys
import tempfile
import time
import urllib.request
import urllib.error
import zipfile
from pathlib import Path, PurePosixPath


SCRIPT_DIRECTORY = Path(__file__).resolve().parent
REPOSITORY_ROOT = SCRIPT_DIRECTORY.parents[3]
MANIFEST_PATH = SCRIPT_DIRECTORY / "manifest.json"
RESOURCE_ROOT = REPOSITORY_ROOT / "desktop/src/main/resources/native/masterdns"
USER_AGENT = "Ozero-Desktop-Runtime-Stager"
DOWNLOAD_ATTEMPTS = 5


def fail(message):
    raise RuntimeError(message)


def read_manifest():
    manifest = json.loads(MANIFEST_PATH.read_text(encoding="utf-8"))
    if manifest.get("repository") != "masterking32/MasterDnsVPN":
        fail("Unexpected MasterDnsVPN repository in runtime manifest.")
    if not manifest.get("source_commit") or not manifest.get("targets"):
        fail("Runtime manifest is missing its source pin or targets.")
    return manifest


def selected_targets(manifest):
    parser = argparse.ArgumentParser()
    parser.add_argument("--target", action="append", choices=manifest["targets"])
    arguments = parser.parse_args()
    return arguments.target or list(manifest["targets"])


def download_bytes(url):
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    for attempt in range(1, DOWNLOAD_ATTEMPTS + 1):
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                return response.read()
        except (urllib.error.URLError, TimeoutError, http.client.HTTPException) as error:
            if attempt == DOWNLOAD_ATTEMPTS:
                status = f"HTTP {error.code}" if isinstance(error, urllib.error.HTTPError) else type(error).__name__
                fail(f"MasterDnsVPN license download failed after {attempt} attempts ({status}).")
            time.sleep(min(2 ** (attempt - 1), 8))


def verify_license(manifest):
    license_specification = manifest["license"]
    content = download_bytes(license_specification["url"])
    header = b"blob " + str(len(content)).encode("ascii") + b"\0"
    actual = hashlib.sha1(header + content).hexdigest()
    if actual != license_specification["git_blob_sha1"]:
        fail("Pinned upstream license blob does not match the source commit.")
    return content


def download_archive(target_name, specification, temporary_directory):
    archive_path = temporary_directory / specification["archive_name"]
    request = urllib.request.Request(
        specification["archive_url"],
        headers={"User-Agent": USER_AGENT},
    )
    for attempt in range(1, DOWNLOAD_ATTEMPTS + 1):
        digest = hashlib.sha256()
        byte_count = 0
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                with archive_path.open("wb") as destination:
                    while True:
                        block = response.read(1024 * 1024)
                        if not block:
                            break
                        destination.write(block)
                        digest.update(block)
                        byte_count += len(block)
        except (urllib.error.URLError, TimeoutError, http.client.HTTPException) as error:
            archive_path.unlink(missing_ok=True)
            if attempt == DOWNLOAD_ATTEMPTS:
                status = f"HTTP {error.code}" if isinstance(error, urllib.error.HTTPError) else type(error).__name__
                fail(f"{target_name} archive download failed after {attempt} attempts ({status}).")
            time.sleep(min(2 ** (attempt - 1), 8))
            continue
        break
    if byte_count != specification["archive_size"]:
        fail(
            f"{target_name} archive size mismatch: expected "
            f"{specification['archive_size']}, received {byte_count}."
        )
    if digest.hexdigest() != specification["archive_sha256"]:
        fail(f"{target_name} archive SHA-256 mismatch.")
    return archive_path


def write_member(stream, output_directory, resource_name, executable):
    if PurePosixPath(resource_name).name != resource_name:
        fail("Runtime resource names must be simple filenames.")
    output_path = output_directory / resource_name
    with output_path.open("wb") as destination:
        shutil.copyfileobj(stream, destination)
    if os.name != "nt":
        mode = stat.S_IRUSR | stat.S_IWUSR | stat.S_IRGRP | stat.S_IROTH
        if executable:
            mode |= stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH
        output_path.chmod(mode)


def stage_target(target_name, specification, license_content, temporary_directory):
    archive_path = download_archive(target_name, specification, temporary_directory)
    output_directory = temporary_directory / "resources" / target_name
    output_directory.mkdir(parents=True)
    expected_entry = specification["binary_entry"]
    with zipfile.ZipFile(archive_path) as archive:
        entries = [entry for entry in archive.infolist() if entry.filename == expected_entry]
        if len(entries) != 1 or entries[0].is_dir():
            fail(f"Expected exactly one client executable in {target_name} archive.")
        mode = entries[0].external_attr >> 16
        if stat.S_ISLNK(mode):
            fail(f"Unexpected symbolic link in {target_name} archive.")
        with archive.open(entries[0]) as source:
            write_member(source, output_directory, specification["resource_name"], True)
    (output_directory / "LICENSE.txt").write_bytes(license_content)
    return output_directory


def publish_resources(staged_resources, target_names, temporary_directory):
    RESOURCE_ROOT.mkdir(parents=True, exist_ok=True)
    for target_name in target_names:
        destination = RESOURCE_ROOT / target_name
        if destination.is_symlink():
            fail(f"Refusing to replace symlink runtime directory: {destination}.")
        if destination.exists() and not destination.is_dir():
            fail(f"Runtime destination is not a directory: {destination}.")
        previous = temporary_directory / (target_name + ".previous")
        if destination.exists():
            os.replace(destination, previous)
        try:
            os.replace(staged_resources[target_name], destination)
        except Exception:
            if previous.exists() and not destination.exists():
                os.replace(previous, destination)
            raise
        if previous.exists():
            shutil.rmtree(previous)


def main():
    manifest = read_manifest()
    target_names = selected_targets(manifest)
    RESOURCE_ROOT.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(
        prefix=".masterdns-stage-", dir=RESOURCE_ROOT.parent
    ) as temporary_name:
        temporary_directory = Path(temporary_name)
        license_content = verify_license(manifest)
        staged_resources = {
            target_name: stage_target(
                target_name,
                manifest["targets"][target_name],
                license_content,
                temporary_directory,
            )
            for target_name in target_names
        }
        publish_resources(staged_resources, target_names, temporary_directory)
    print(f"Staged MasterDnsVPN targets: {', '.join(target_names)}.")


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(f"MasterDnsVPN runtime staging failed: {error}", file=sys.stderr)
        raise SystemExit(1)
