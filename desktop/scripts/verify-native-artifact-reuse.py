#!/usr/bin/env python3
"""Validate a trusted prior desktop run before reusing its Linux native artifacts."""

import json
import os
import re
import subprocess
import sys


WORKFLOW_PATH = ".github/workflows/desktop.yml"
NATIVE_INPUT_PATHS = (
    "desktop/scripts/native",
    "desktop/src/main/resources/native",
    ".github/actions/record-desktop-validation-sha",
    "engine-opera/LICENSE.upstream",
)
NATIVE_JOBS = ("native-linux-test-runtimes", "native-linux", "native-linux-fptn")
EXPECTED_ARTIFACTS = {
    "native-linux-byedpi",
    "native-linux-masque",
    "native-linux-warp",
    "native-linux-opera",
    "native-linux-singbox",
    "native-linux-fptn",
    "native-linux-masterdns",
    "native-linux-hev",
    "native-linux-urnetwork-sdk",
}
REUSE_GUARD = "    if: ${{ !startsWith(github.ref, 'refs/tags/deb-build/reuse-') }}"


class ReuseError(RuntimeError):
    pass


def parse_reuse_tag(tag_name):
    match = re.fullmatch(r"deb-build/reuse-([0-9]+)-[A-Za-z0-9._-]+", tag_name)
    if not match:
        raise ReuseError("Reuse tag must use deb-build/reuse-<source-run-id>-<label>.")
    return match.group(1)


def extract_job_block(workflow_text, job_name):
    lines = workflow_text.splitlines()
    try:
        start = lines.index(f"  {job_name}:")
    except ValueError as error:
        raise ReuseError(f"Native job is missing from the source workflow: {job_name}.") from error
    end = next(
        (index for index in range(start + 1, len(lines)) if lines[index].startswith("  ") and not lines[index].startswith("    ") and lines[index].strip()),
        len(lines),
    )
    return "\n".join(line for line in lines[start:end] if line != REUSE_GUARD)


def validate_run(run, repository):
    run_path = run.get("path", "")
    if (
        run.get("repository", {}).get("full_name") != repository
        or run.get("head_repository", {}).get("full_name") != repository
        or not (run_path == WORKFLOW_PATH or run_path.startswith(WORKFLOW_PATH + "@"))
        or run.get("head_branch") != "PC"
        or run.get("event") != "push"
        or run.get("status") not in {"in_progress", "completed"}
        or not re.fullmatch(r"[0-9a-f]{40}", run.get("head_sha", ""))
    ):
        raise ReuseError("Source run must be a same-repository PC push using desktop.yml.")


def validate_jobs(jobs_response):
    jobs = [job for job in jobs_response.get("jobs", []) if job.get("name") == "linux-deb"]
    if len(jobs) != 1 or jobs[0].get("conclusion") != "success":
        raise ReuseError("Source run must have exactly one successful linux-deb job.")


def validate_artifacts(artifacts_response, run_id):
    found = {}
    for artifact in artifacts_response.get("artifacts", []):
        name = artifact.get("name")
        if name not in EXPECTED_ARTIFACTS or artifact.get("expired") or artifact.get("size_in_bytes", 0) <= 0:
            continue
        workflow_run = artifact.get("workflow_run") or {}
        if str(workflow_run.get("id")) != str(run_id):
            continue
        found[name] = found.get(name, 0) + 1
    if found != {name: 1 for name in EXPECTED_ARTIFACTS}:
        raise ReuseError("Source run must contain exactly one active artifact for each Linux native runtime.")


def run_json(api_path):
    completed = subprocess.run(
        ["gh", "api", api_path], check=True, capture_output=True, text=True
    )
    return json.loads(completed.stdout)


def validate_native_inputs(source_sha, current_sha):
    subprocess.run(
        ["git", "fetch", "--no-tags", "--depth=1", "origin", source_sha],
        check=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.PIPE,
        text=True,
    )
    diff = subprocess.run(
        ["git", "diff", "--quiet", source_sha, current_sha, "--", *NATIVE_INPUT_PATHS]
    )
    if diff.returncode != 0:
        raise ReuseError("Native input files differ from the source run.")

    source_workflow = subprocess.run(
        ["git", "show", f"{source_sha}:{WORKFLOW_PATH}"],
        check=True,
        capture_output=True,
        text=True,
    ).stdout
    current_workflow = open(WORKFLOW_PATH, encoding="utf-8").read()
    for job_name in NATIVE_JOBS:
        if extract_job_block(source_workflow, job_name) != extract_job_block(current_workflow, job_name):
            raise ReuseError(f"Native job definition changed since source run: {job_name}.")


def validate_reuse(source_run_id, repository, current_sha):
    run = run_json(f"repos/{repository}/actions/runs/{source_run_id}")
    validate_run(run, repository)
    jobs = run_json(f"repos/{repository}/actions/runs/{source_run_id}/jobs?filter=latest&per_page=100")
    validate_jobs(jobs)
    artifacts = run_json(f"repos/{repository}/actions/runs/{source_run_id}/artifacts?per_page=100")
    validate_artifacts(artifacts, source_run_id)
    validate_native_inputs(run["head_sha"], current_sha)


def main():
    try:
        source_tag = os.environ.get("SOURCE_TAG", "")
        if not source_tag.startswith("deb-build/reuse-"):
            print("source_run_id=")
            print("reuse=false")
            return 0
        source_run_id = parse_reuse_tag(source_tag)
        repository = os.environ["GITHUB_REPOSITORY"]
        current_sha = os.environ["GITHUB_SHA"]
        validate_reuse(source_run_id, repository, current_sha)
        print(f"source_run_id={source_run_id}")
        print("reuse=true")
    except (KeyError, ReuseError, subprocess.CalledProcessError, json.JSONDecodeError) as error:
        message = str(error) if isinstance(error, ReuseError) else "Unable to verify prior native artifacts."
        print(f"::error::{message}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
