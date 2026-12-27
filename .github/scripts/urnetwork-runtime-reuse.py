#!/usr/bin/env python3
"""Recover an exact URnetwork Linux artifact from an earlier successful dot native job.

This is a secondary cache, not a substitute for runtime/package tests. If any
identity or integrity check fails, the regular pinned native build still runs.
"""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import zipfile
from datetime import datetime


ROOT = Path("desktop/src/main/resources/native")
MANIFEST = Path(".gradle/native-cache-manifest")
STAGER = Path("desktop/scripts/native/urnetwork-sdk")
INTEGRITY = Path("desktop/scripts/native/cache-integrity.py")
PATH_PREFIX = "urnetwork-sdk/linux-x86_64/"
FILES = ("LICENSE", "THIRD-PARTY-LICENSES.txt", "build-manifest.json", "libURnetworkSdk.so")
WORKFLOW = ".github/workflows/desktop.yml"
ARTIFACT = "native-linux-urnetwork-sdk"
JOB = "Linux native — urnetwork-sdk"
KEY = re.compile(r"ozero-native-Linux-X64-urnetwork-sdk-[a-zA-Z0-9.-]+-[a-f0-9]{64}-[a-f0-9]{64}")
SHA = re.compile(r"[a-f0-9]{40}")
LIMIT = 128 * 1024 * 1024


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def gh_environment():
    # Do not let GitHub CLI's debug logger echo raw API response bodies.
    env = os.environ.copy()
    env.pop("GH_DEBUG", None)
    return env


def api(path):
    return json.loads(subprocess.check_output(
        ["gh", "api", path], timeout=30, stderr=subprocess.PIPE, env=gh_environment(),
    ))


def raw_api_command(path):
    # Recent gh versions reject ANSI escapes even when stdout is a pipe.
    # Only use the opt-in for captured logs or a verified archive file: never
    # print the response body or stderr to a workflow log or terminal.
    return ["gh", "api", "--allow-escape-sequences", path]


def cache_key_matches(log, key):
    return any(re.fullmatch(r"\S+Z +key: " + re.escape(key), line.strip()) for line in log.splitlines())


def same_run(run, repository, current):
    return (
        type(run.get("id")) is int
        and run["id"] > 0
        and run["id"] != current
        and (run.get("repository") or {}).get("full_name") == repository
        and (run.get("head_repository") or {}).get("full_name") == repository
        and run.get("event") == "push"
        and run.get("head_branch") == "dot"
        and SHA.fullmatch(run.get("head_sha") or "") is not None
        and (run.get("path") == WORKFLOW or (run.get("path") or "").startswith(WORKFLOW + "@"))
    )


def successful_job(job, run):
    return (
        job.get("name") == JOB
        and job.get("status") == "completed"
        and job.get("conclusion") == "success"
        and job.get("run_id") == run.get("id")
        and job.get("run_attempt") == run.get("run_attempt")
        and job.get("head_sha") == run.get("head_sha")
    )


def artifact_from_job(artifact, run, job):
    origin = artifact.get("workflow_run") or {}
    if (
        artifact.get("name") != ARTIFACT or artifact.get("expired")
        or not 0 < artifact.get("size_in_bytes", 0) <= LIMIT
        or not re.fullmatch(r"sha256:[a-f0-9]{64}", artifact.get("digest") or "")
        or origin.get("id") != run.get("id") or origin.get("head_sha") != run.get("head_sha")
    ):
        return False
    created = datetime.fromisoformat(artifact["created_at"].replace("Z", "+00:00"))
    start = datetime.fromisoformat(job["started_at"].replace("Z", "+00:00"))
    end = datetime.fromisoformat(job["completed_at"].replace("Z", "+00:00"))
    return start <= created <= end


def extract_verified(archive_path, expected_digest, destination, stager=None):
    stager = stager or STAGER
    require(expected_digest == "sha256:" + sha256(archive_path), "Artifact digest mismatch")
    with zipfile.ZipFile(archive_path) as archive:
        entries = archive.infolist()
        require(sorted(e.filename for e in entries) == sorted(PATH_PREFIX + f for f in FILES),
                "Unexpected artifact entries")
        require(sum(e.file_size for e in entries) <= LIMIT, "Artifact expanded size too large")
        root = destination / PATH_PREFIX
        root.mkdir(parents=True)
        for entry in entries:
            require(not entry.is_dir() and not stat.S_ISLNK(entry.external_attr >> 16), "Unsafe artifact entry")
            with archive.open(entry) as source, (destination / entry.filename).open("xb") as target:
                shutil.copyfileobj(source, target)
    manifest = json.loads((root / "build-manifest.json").read_text(encoding="utf-8"))
    require(manifest["schemaVersion"] == 1 and manifest["target"] == "linux-x86_64", "Wrong native target")
    require(manifest["stager"] == {
        "scriptSha256": sha256(stager / "stage.py"), "lockSha256": sha256(stager / "lock.json")
    }, "Stager or lock changed")
    require(manifest["buildInputs"]["sourceFiles"]["urnetworkBootstrapDnsTestSha256"] ==
            sha256(stager / "ozero_bootstrap_dns_test.go"), "Native DNS test changed")
    for manifest_key, filename in (
        ("urnetworkControlPinsSdkSha256", "ozero_control_pins.go"),
        ("urnetworkControlPinsCgoSha256", "ozero_control_pins_cgo.go"),
        ("urnetworkControlPinsTestSha256", "ozero_control_pins_test.go"),
    ):
        require(manifest["buildInputs"]["sourceFiles"][manifest_key] == sha256(stager / filename),
                "Native control pin input changed")
    for manifest_key, filename in (
        ("urnetworkProvideSdkSha256", "ozero_provide.go"),
        ("urnetworkProvideCgoSha256", "ozero_provide_cgo.go"),
        ("urnetworkProvideTestSha256", "ozero_provide_test.go"),
    ):
        require(manifest["buildInputs"]["sourceFiles"].get(manifest_key) == sha256(stager / filename),
                "Native provide input changed")
    for manifest_key, filename in (
        ("urnetworkProviderSnapshotSdkSha256", "ozero_provider_ready.go"),
        ("urnetworkProviderSnapshotCgoSha256", "ozero_provider_ready_cgo.go"),
        ("urnetworkProviderSnapshotTestSha256", "ozero_provider_ready_test.go"),
    ):
        require(manifest["buildInputs"]["sourceFiles"].get(manifest_key) == sha256(stager / filename),
                "Native provider snapshot input changed")
    require(manifest["buildInputs"]["sourceFiles"].get("urnetworkRegistrationCgoSha256") ==
            sha256(stager / "ozero_registration_cgo.go"), "Native registration input changed")
    binary = root / "libURnetworkSdk.so"
    require(manifest["artifact"] == {"file": binary.name, "sha256": sha256(binary),
                                      "sizeBytes": binary.stat().st_size}, "Native binary mismatch")
    require(manifest["sdk"]["licenseSha256"] == sha256(root / "LICENSE"), "License mismatch")
    require(manifest["notices"]["file"] == "THIRD-PARTY-LICENSES.txt" and
            manifest["notices"]["sha256"] == sha256(root / "THIRD-PARTY-LICENSES.txt"), "Notices mismatch")


def restore(repository, current, head, key):
    require(KEY.fullmatch(key) is not None and SHA.fullmatch(head) is not None, "Invalid exact cache identity")
    runs = api(f"repos/{repository}/actions/workflows/desktop.yml/runs?branch=dot&event=push&per_page=10")
    for run in runs["workflow_runs"]:
        if not same_run(run, repository, current):
            continue
        run_id = run["id"]
        phase = "ancestor comparison"
        try:
            comparison = api(f"repos/{repository}/compare/{run['head_sha']}...{head}?per_page=1")
            if comparison.get("status") not in ("ahead", "identical") or (
                comparison.get("merge_base_commit", {}).get("sha") != run["head_sha"]
            ):
                continue
            phase = "job metadata"
            jobs = api(f"repos/{repository}/actions/runs/{run_id}/attempts/{run['run_attempt']}/jobs?per_page=100")
            job = next((j for j in jobs["jobs"] if successful_job(j, run)), None)
            if job is None:
                continue
            phase = "job log"
            log = subprocess.check_output(
                raw_api_command(f"repos/{repository}/actions/jobs/{job['id']}/logs"),
                timeout=30, text=True, stderr=subprocess.PIPE, env=gh_environment(),
            )
            if not cache_key_matches(log, key):
                continue
            phase = "artifact metadata"
            artifacts = api(f"repos/{repository}/actions/runs/{run_id}/artifacts?name={ARTIFACT}&per_page=100")
            artifact = next((a for a in artifacts["artifacts"] if artifact_from_job(a, run, job)), None)
            if artifact is None:
                continue
            ROOT.parent.mkdir(parents=True, exist_ok=True)
            with tempfile.TemporaryDirectory(dir=ROOT.parent) as temp:
                directory = Path(temp)
                archive = directory / "native.zip"
                stage = directory / "native"
                phase = "artifact download"
                with archive.open("wb") as output:
                    subprocess.run(
                        raw_api_command(f"repos/{repository}/actions/artifacts/{artifact['id']}/zip"),
                        stdout=output, stderr=subprocess.PIPE, env=gh_environment(), check=True, timeout=60,
                    )
                phase = "artifact integrity"
                extract_verified(archive, artifact["digest"], stage)
                manifest = directory / "manifest"
                subprocess.run([sys.executable, str(INTEGRITY), "create", "--root", str(stage),
                                "--manifest", str(manifest)], check=True)
                require(not ROOT.exists(), "Unexpected native staging directory")
                MANIFEST.parent.mkdir(parents=True, exist_ok=True)
                stage.rename(ROOT)
                try:
                    shutil.copyfile(manifest, MANIFEST)
                    subprocess.run([sys.executable, str(INTEGRITY), "verify", "--root", str(ROOT),
                                    "--manifest", str(MANIFEST)], check=True)
                except (OSError, subprocess.SubprocessError):
                    shutil.rmtree(ROOT)
                    MANIFEST.unlink(missing_ok=True)
                    raise
            with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
                output.write(f"restored=true\nrun_id={run_id}\n")
            print(f"Restored exact URnetwork runtime from successful native job {job['id']} of dot run {run_id}.")
            return
        except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError, zipfile.BadZipFile) as error:
            print(f"Skipping unusable native artifact from run {run_id} at {phase}: {type(error).__name__}")
    print("No matching verified URnetwork native artifact; normal pinned build required.")


if __name__ == "__main__":
    try:
        restore(os.environ["GITHUB_REPOSITORY"], int(os.environ["GITHUB_RUN_ID"]),
                os.environ["GITHUB_SHA"], os.environ["URNETWORK_CACHE_KEY"])
    except (OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
        print(f"Native artifact lookup unavailable; normal pinned build required: {type(error).__name__}")
