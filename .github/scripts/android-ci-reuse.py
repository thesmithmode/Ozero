"""Find a full Android CI pass with the same non-desktop inputs."""
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import subprocess


def inputs(root, desktop):
    def filtered(data, excluded):
        if not data or not data.endswith(b"\0"):
            raise ValueError("Incomplete Git tree")
        for entry in data[:-1].split(b"\0"):
            metadata, name = entry.split(b"\t", 1)
            if metadata.startswith(b"040000 tree ") and name in excluded:
                continue
            yield entry + b"\0"

    remaining = list(filtered(root, {b"desktop"}))
    if len(remaining) != root.count(b"\0") - 1:
        raise ValueError("Expected a desktop tree")
    return b"".join(remaining) + b"\0" + b"".join(filtered(
        desktop, {b"src", b"tests", b"linux", b"windows", b"scripts"}))


def proof_name():
    sha = os.environ["GITHUB_SHA"]
    if subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip() != sha:
        raise ValueError("Unexpected checkout")
    trees = [subprocess.check_output(["git", "ls-tree", "-z", tree]) for tree in (sha, sha + ":desktop")]
    digest = hashlib.sha256(inputs(*trees))
    for key in ("ImageOS", "ImageVersion", "RUNNER_ARCH", "JAVA_HOME_17_X64"):
        if not os.environ.get(key):
            raise ValueError("Missing " + key)
        digest.update(b"\0" + os.environ[key].encode())
    digest.update((Path(os.environ["JAVA_HOME_17_X64"]) / "release").read_bytes())
    return f"android-ci-{datetime.now(timezone.utc):%Y%m%d}-{digest.hexdigest()}"


def eligible(artifact, run, repo, name):
    origin = artifact.get("workflow_run") or {}
    return (
        artifact.get("name") == name and artifact.get("expired") is False
        and artifact.get("size_in_bytes", 0) > 0
        and origin.get("id") == run.get("id") and run.get("id")
        and origin.get("head_sha") == run.get("head_sha") and run.get("head_sha")
        and run.get("repository", {}).get("full_name") == repo
        and run.get("head_repository", {}).get("full_name") == repo
        and run.get("path") == ".github/workflows/ci.yml"
        and run.get("event") == "push" and run.get("head_branch") == "PC"
        and run.get("status") == "completed" and run.get("conclusion") == "success"
    )


def main():
    repo = os.environ["GITHUB_REPOSITORY"]
    name = proof_name()
    print("proof=" + name)

    def api(path):
        return json.loads(subprocess.check_output(["gh", "api", f"repos/{repo}/actions/{path}"], timeout=15))

    for artifact in api(f"artifacts?name={name}&per_page=5")["artifacts"]:
        run_id = (artifact.get("workflow_run") or {}).get("id")
        if not isinstance(run_id, int) or str(run_id) == os.environ["GITHUB_RUN_ID"]:
            continue
        run = api(f"runs/{run_id}")
        if eligible(artifact, run, repo, name):
            with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as summary:
                print(f"Duplicate Android suites passed in [run {run_id}]({run['html_url']}). "
                      "Coverage still runs for this commit.", file=summary)
            print("reuse=true")
            return


if __name__ == "__main__":
    main()
