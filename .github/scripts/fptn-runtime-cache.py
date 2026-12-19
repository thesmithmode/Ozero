#!/usr/bin/env python3
"""Reuse an exact FPTN runtime from a successful push of desktop.yml to PC."""

import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import tarfile

ROOT = Path("desktop/src/main/resources/native")
INTEGRITY = Path("desktop/scripts/native/cache-integrity.py")
WORKFLOW = ".github/workflows/desktop.yml"


def verify(root, manifest):
    return subprocess.run(
        [sys.executable, str(INTEGRITY), "verify", "--root", str(root),
         "--manifest", str(manifest)], check=False
    ).returncode == 0


def api(path):
    return json.loads(subprocess.check_output(["gh", "api", path], text=True, timeout=60))


def eligible_run(run, repository):
    return (
        run.get("repository", {}).get("full_name") == repository
        and run.get("head_repository", {}).get("full_name") == repository
        and run.get("event") == "push"
        and run.get("head_branch") == "PC"
        and run.get("status") == "completed"
        and run.get("conclusion") == "success"
        and (run.get("path") == WORKFLOW or run.get("path", "").startswith(WORKFLOW + "@"))
    )


def prepare(stage, manifest, key):
    if not verify(ROOT, manifest):
        raise RuntimeError("Cannot publish an invalid FPTN runtime.")
    if stage.exists():
        shutil.rmtree(stage)
    stage.mkdir(parents=True)
    with tarfile.open(stage / "native.tar", "w") as archive:
        archive.add(ROOT, arcname="native")
    shutil.copy2(manifest, stage / "manifest")
    (stage / "key").write_text(key, encoding="utf-8")


def unpack(archive_path, destination):
    with tarfile.open(archive_path, "r") as archive:
        members = archive.getmembers()
        if not members or any(
            not (member.isdir() or member.isfile())
            or not (member.name == "native" or member.name.startswith("native/"))
            or ".." in Path(member.name).parts
            for member in members
        ):
            raise ValueError("Invalid native archive.")
        archive.extractall(destination, members=members, filter="data")


def restore(stage, manifest, key):
    repository = os.environ["GITHUB_REPOSITORY"]
    artifact_name = "fptn-" + key
    artifacts = api(f"repos/{repository}/actions/artifacts"
                    f"?name={artifact_name}&per_page=100")
    for artifact in artifacts.get("artifacts", []):
        if (artifact.get("name") != artifact_name or artifact.get("expired")
                or artifact.get("size_in_bytes", 0) <= 0):
            continue
        run_id = str((artifact.get("workflow_run") or {}).get("id", ""))
        if not run_id.isdigit():
            continue
        run = api(f"repos/{repository}/actions/runs/{run_id}")
        if not eligible_run(run, repository):
            continue
        stage.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=stage.parent) as temp:
            downloaded = Path(temp)
            subprocess.run(["gh", "run", "download", run_id, "--repo", repository,
                            "--name", artifact_name, "--dir", temp], check=True, timeout=120)
            if (downloaded / "key").read_text(encoding="utf-8") != key:
                continue
            unpack(downloaded / "native.tar", downloaded)
            if not verify(downloaded / "native", downloaded / "manifest"):
                continue
            if ROOT.exists():
                shutil.rmtree(ROOT)
            ROOT.parent.mkdir(parents=True, exist_ok=True)
            shutil.copytree(downloaded / "native", ROOT)
            manifest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(downloaded / "manifest", manifest)
            with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
                output.write("restored=true\n")
            return
    print("No matching successful PC runtime artifact found.")


def main():
    key = os.environ["FPTN_CACHE_KEY"]
    if not key:
        raise RuntimeError("Missing exact FPTN cache key.")
    stage = Path(os.environ["FPTN_CACHE_STAGE"])
    manifest = Path(os.environ["FPTN_CACHE_MANIFEST"])
    if sys.argv[1] == "prepare":
        prepare(stage, manifest, key)
    elif sys.argv[1] == "restore":
        try:
            restore(stage, manifest, key)
        except (OSError, ValueError, KeyError, tarfile.TarError,
                subprocess.SubprocessError) as error:
            print(f"FPTN artifact restore failed; rebuilding: {type(error).__name__}")
    else:
        raise ValueError("Expected prepare or restore.")


if __name__ == "__main__":
    main()
