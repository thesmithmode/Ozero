#!/usr/bin/env python3
"""Reuse an exact FPTN runtime from a successful native job of a trusted desktop.yml PC push."""

import hashlib
import json
import os
from datetime import datetime
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import tarfile
import zipfile

ROOT = Path("desktop/src/main/resources/native")
INTEGRITY = Path("desktop/scripts/native/cache-integrity.py")
WORKFLOW = ".github/workflows/desktop.yml"


def verify(root, manifest):
    return subprocess.run(
        [sys.executable, str(INTEGRITY), "verify", "--root", str(root),
         "--manifest", str(manifest)], check=False
    ).returncode == 0


def api(path):
    return json.loads(subprocess.check_output(["gh", "api", path], timeout=30))


def eligible_run(run, repository):
    return (
        run.get("repository", {}).get("full_name") == repository
        and run.get("head_repository", {}).get("full_name") == repository
        and run.get("event") == "push"
        and run.get("head_branch") == "PC"
        and (
            (run.get("status") == "completed" and run.get("conclusion") in ("success", "failure", "cancelled"))
            or (run.get("status") == "in_progress" and run.get("conclusion") is None)
        )
        and (run.get("path") == WORKFLOW or run.get("path", "").startswith(WORKFLOW + "@"))
    )


def available_artifact(artifact, name):
    return not (artifact.get("name") != name or artifact.get("expired")
                or artifact.get("size_in_bytes", 0) <= 0)


def artifact_matches_run(artifact, run, name):
    workflow_run = artifact.get("workflow_run") or {}
    return (available_artifact(artifact, name)
            and str(artifact.get("id", "")).isdigit()
            and workflow_run.get("id") == run.get("id")
            and bool(run.get("head_sha"))
            and workflow_run.get("head_sha") == run.get("head_sha"))


def successful_native_job(job, run, platform):
    return (job.get("name") == platform and job.get("conclusion") == "success"
            and job.get("status") == "completed"
            and job.get("run_id") == run.get("id")
            and job.get("run_attempt") == run.get("run_attempt")
            and job.get("head_sha") == run.get("head_sha"))


def eligible_artifact(artifact, run, jobs, key):
    if not artifact_matches_run(artifact, run, "fptn-" + key):
        return False
    platform = next((name for prefix, name in (
        ("ozero-native-Linux-", "Linux native — fptn"),
        ("ozero-native-Windows-", "Windows native — fptn"),
    ) if key.startswith(prefix)), None)
    if not platform or not run.get("run_attempt"):
        return False
    try:
        created = datetime.fromisoformat(artifact["created_at"].replace("Z", "+00:00"))
        for job in jobs:
            if not successful_native_job(job, run, platform):
                continue
            start = datetime.fromisoformat(job["started_at"].replace("Z", "+00:00"))
            end = datetime.fromisoformat(job["completed_at"].replace("Z", "+00:00"))
            if start <= created <= end:
                return True
    except (AttributeError, KeyError, TypeError, ValueError):
        return False
    return False


def download_artifact(repository, artifact_id, destination, digest):
    archive_path = destination / "artifact.zip"
    with archive_path.open("wb") as output:
        subprocess.run(["gh", "api", f"repos/{repository}/actions/artifacts/{artifact_id}/zip"],
                       stdout=output, check=True, timeout=60)
    with archive_path.open("rb") as stream:
        if digest != "sha256:" + hashlib.file_digest(stream, "sha256").hexdigest():
            raise ValueError("Artifact digest mismatch.")
    with zipfile.ZipFile(archive_path) as archive:
        if sorted(archive.namelist()) != ["key", "manifest", "native.tar"]:
            raise ValueError("Invalid artifact contents.")
        archive.extractall(destination)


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


RESTORE_ERRORS = (OSError, ValueError, KeyError, tarfile.TarError, subprocess.SubprocessError, zipfile.BadZipFile)


def restore_artifact(repository, artifact, run_id, stage, manifest, key):
    run = api(f"repos/{repository}/actions/runs/{run_id}")
    if not eligible_run(run, repository):
        return False
    attempt = run.get("run_attempt")
    if not isinstance(attempt, int) or attempt < 1:
        return False
    jobs = api(f"repos/{repository}/actions/runs/{run_id}/attempts/{attempt}/jobs?per_page=100")
    if not eligible_artifact(artifact, run, jobs.get("jobs", []), key):
        return False
    stage.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=stage.parent) as temp:
        downloaded = Path(temp)
        download_artifact(repository, artifact["id"], downloaded, artifact.get("digest"))
        if (downloaded / "key").read_text(encoding="utf-8") != key:
            return False
        unpack(downloaded / "native.tar", downloaded)
        if not verify(downloaded / "native", downloaded / "manifest"):
            return False
        if ROOT.exists():
            shutil.rmtree(ROOT)
        ROOT.parent.mkdir(parents=True, exist_ok=True)
        shutil.copytree(downloaded / "native", ROOT)
        manifest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(downloaded / "manifest", manifest)
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
            output.write(f"restored=true\nrun_id={run_id}\n")
        print(f"Restored verified FPTN runtime from run {run_id}, attempt {attempt}.")
        return True


def restore(stage, manifest, key):
    if os.environ.get("FPTN_PRIMARY_HIT") == "true":
        if verify(ROOT, manifest):
            print("FPTN runtime verified in Actions cache.")
            return
        print("FPTN cache integrity check failed. Looking for a verified artifact.")
    repository = os.environ["GITHUB_REPOSITORY"]
    artifact_name = "fptn-" + key
    artifacts = api(f"repos/{repository}/actions/artifacts"
                    f"?name={artifact_name}&per_page=100")
    for artifact in artifacts.get("artifacts", []):
        if not available_artifact(artifact, artifact_name):
            continue
        run_id = str((artifact.get("workflow_run") or {}).get("id", ""))
        if not run_id.isdigit():
            continue
        try:
            if restore_artifact(repository, artifact, run_id, stage, manifest, key):
                return
        except RESTORE_ERRORS as error:
            print(f"Skipping unusable FPTN artifact from run {run_id}: {type(error).__name__}")
    print("No matching successful PC native job artifact found.")


def summarize():
    primary = os.environ.get("FPTN_PRIMARY_HIT") == "true"
    restored = os.environ.get("FPTN_ARTIFACT_RUN_ID", "")
    valid = os.environ.get("FPTN_VALID") == "true"
    conan = os.environ.get("FPTN_CONAN_HIT", "")
    source = (f"verified artifact (run {restored})" if valid and restored.isdigit()
              else "exact cache" if valid and primary else "rebuild")
    conan_status = "skipped" if valid else "hit" if conan == "true" else "miss"
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
        summary.write(f"FPTN runtime: {source}; Conan cache: {conan_status}.\n")


def main():
    if sys.argv[1] == "summary":
        summarize()
        return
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
        except RESTORE_ERRORS as error:
            print(f"FPTN artifact restore failed; rebuilding: {type(error).__name__}")
    else:
        raise ValueError("Expected prepare or restore.")


if __name__ == "__main__":
    main()
