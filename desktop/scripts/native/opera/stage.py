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
from pathlib import Path


SCRIPT_DIRECTORY = Path(__file__).resolve().parent
REPOSITORY_ROOT = SCRIPT_DIRECTORY.parents[3]
MANIFEST_PATH = SCRIPT_DIRECTORY / "manifest.json"
RESOURCE_ROOT = REPOSITORY_ROOT / "desktop/src/main/resources/native/opera"
USER_AGENT = "Ozero-Desktop-Runtime-Stager"
DOWNLOAD_ATTEMPTS = 5


def fail(message):
    raise RuntimeError(message)


def read_manifest():
    manifest = json.loads(MANIFEST_PATH.read_text(encoding="utf-8"))
    if manifest.get("repository") != "Alexey71/opera-proxy":
        fail("Unexpected Opera Proxy repository in runtime manifest.")
    if not manifest.get("source_commit") or not manifest.get("targets"):
        fail("Opera Proxy source pin or runtime targets are missing.")
    return manifest


def selected_targets(manifest):
    parser = argparse.ArgumentParser()
    parser.add_argument("--target", action="append", choices=manifest["targets"])
    arguments = parser.parse_args()
    return arguments.target or list(manifest["targets"])


def download_asset(target_name, specification, temporary_directory):
    asset_path = temporary_directory / specification["asset_name"]
    request = urllib.request.Request(
        specification["asset_url"],
        headers={"User-Agent": USER_AGENT},
    )
    for attempt in range(1, DOWNLOAD_ATTEMPTS + 1):
        digest = hashlib.sha256()
        byte_count = 0
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                with asset_path.open("wb") as destination:
                    while True:
                        block = response.read(1024 * 1024)
                        if not block:
                            break
                        destination.write(block)
                        digest.update(block)
                        byte_count += len(block)
        except (urllib.error.URLError, TimeoutError, http.client.HTTPException) as error:
            asset_path.unlink(missing_ok=True)
            if attempt == DOWNLOAD_ATTEMPTS:
                status = f"HTTP {error.code}" if isinstance(error, urllib.error.HTTPError) else type(error).__name__
                fail(f"{target_name} asset download failed after {attempt} attempts ({status}).")
            time.sleep(min(2 ** (attempt - 1), 8))
            continue
        break
    if byte_count != specification["asset_size"]:
        fail(
            f"{target_name} asset size mismatch: expected "
            f"{specification['asset_size']}, received {byte_count}."
        )
    if digest.hexdigest() != specification["asset_sha256"]:
        fail(f"{target_name} asset SHA-256 mismatch.")
    return asset_path


def copy_license(manifest, output_directory):
    specification = manifest["license"]
    source = REPOSITORY_ROOT / specification["source_path"]
    if source.is_symlink() or not source.is_file():
        fail("Pinned Opera Proxy license source is missing or invalid.")
    license_bytes = source.read_bytes()
    if hashlib.sha256(license_bytes).hexdigest() != specification["source_sha256"]:
        fail("Pinned Opera Proxy license source SHA-256 mismatch.")
    destination = output_directory / specification["resource_name"]
    destination.write_bytes(license_bytes)
    destination.chmod(stat.S_IRUSR | stat.S_IWUSR | stat.S_IRGRP | stat.S_IROTH)


def stage_target(target_name, specification, manifest, temporary_directory):
    asset_path = download_asset(target_name, specification, temporary_directory)
    output_directory = temporary_directory / "resources" / target_name
    output_directory.mkdir(parents=True)
    destination = output_directory / specification["resource_name"]
    shutil.copyfile(asset_path, destination)
    if specification["executable"] and os.name != "nt":
        destination.chmod(
            stat.S_IRUSR | stat.S_IWUSR | stat.S_IXUSR |
            stat.S_IRGRP | stat.S_IXGRP |
            stat.S_IROTH | stat.S_IXOTH
        )
    else:
        destination.chmod(stat.S_IRUSR | stat.S_IWUSR | stat.S_IRGRP | stat.S_IROTH)
    copy_license(manifest, output_directory)
    return output_directory


def publish_resources(staged_resources, target_names, temporary_directory):
    RESOURCE_ROOT.mkdir(parents=True, exist_ok=True)
    published = []
    try:
        for target_name in target_names:
            destination = RESOURCE_ROOT / target_name
            if destination.is_symlink():
                fail(f"Refusing to replace symlink runtime directory: {destination}.")
            previous = temporary_directory / ("previous-" + target_name)
            if destination.exists():
                os.replace(destination, previous)
            try:
                os.replace(staged_resources[target_name], destination)
            except Exception:
                if previous.exists():
                    os.replace(previous, destination)
                raise
            published.append((destination, previous))
    except Exception:
        for destination, previous in reversed(published):
            if destination.exists():
                shutil.rmtree(destination)
            if previous.exists():
                os.replace(previous, destination)
        raise


def main():
    manifest = read_manifest()
    target_names = selected_targets(manifest)
    RESOURCE_ROOT.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(
        prefix=".ozero-opera-stage-",
        dir=RESOURCE_ROOT.parent,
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
    print(f"Staged Opera Proxy {manifest['version']} targets: {', '.join(target_names)}.")


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(f"Opera Proxy runtime staging failed: {error}", file=sys.stderr)
        raise SystemExit(1)
