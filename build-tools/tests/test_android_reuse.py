import importlib.util
import json
import os
from pathlib import Path
import subprocess
import unittest

import yaml

from scripts.coverage.android_shards import SHARDS, tasks

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location("reuse", ROOT / ".github/scripts/android-ci-reuse.py")
reuse = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(reuse)


class AndroidReuseTest(unittest.TestCase):
    def test_only_desktop_implementation_trees_can_change(self):
        tree = b"040000 tree abc\t"
        root = tree + b"desktop\0" + tree + b"app\0" + tree + b"shared\0"
        desktop = tree + b"src\0" + tree + b"tests\0" + b"100644 blob x\tbuild.gradle.kts\0"
        baseline = reuse.inputs(root, desktop)
        self.assertEqual(baseline, reuse.inputs(root.replace(b"abc", b"def", 1), desktop.replace(b"abc", b"def")))
        for changed in [root.replace(b"app", b"other"), root.replace(b"abc", b"xyz"),
                        root + b"100644 blob 1\tnew\nfile\0", tree + b"desktop\0" + tree + b"app\0"]:
            self.assertNotEqual(baseline, reuse.inputs(changed, desktop))
        for changed in [desktop.replace(b"blob x", b"blob y"), desktop + tree + b"unknown\0",
                        desktop.replace(b"040000 tree", b"120000 blob")]:
            self.assertNotEqual(baseline, reuse.inputs(root, changed))
        with self.assertRaises(ValueError):
            reuse.inputs(tree + b"app\0", desktop)

    def test_only_successful_pc_push_with_matching_proof(self):
        repo = "org/repo"
        run = dict(repository=dict(full_name=repo), head_repository=dict(full_name=repo),
                   event="push", head_branch="PC", path=".github/workflows/ci.yml",
                   status="completed", conclusion="success", id=42, head_sha="abc")
        artifact = dict(name="proof", expired=False, size_in_bytes=10, workflow_run=dict(id=42, head_sha="abc"))
        self.assertTrue(reuse.eligible(artifact, run, repo, "proof"))
        for key, value in dict(event="pull_request", head_repository={}, head_branch="dev",
                               path="other", status="in_progress", conclusion="cancelled", id=3,
                               head_sha="def").items():
            self.assertFalse(reuse.eligible(artifact, {**run, key: value}, repo, "proof"))
        for key, value in dict(name="other", expired=True, size_in_bytes=0, workflow_run={}).items():
            self.assertFalse(reuse.eligible({**artifact, key: value}, run, repo, "proof"))

    def test_reuse_is_limited_to_duplicate_suites_and_gates_reject_other_skips(self):
        jobs = yaml.safe_load((ROOT / ".github/workflows/ci.yml").read_text())["jobs"]
        duplicate = {name for name, job in jobs.items() if "outputs.reuse_android !=" in job.get("if", "")}
        self.assertEqual(len(duplicate), 14)
        coverage = {task for shard in SHARDS for task in tasks(shard)}
        for name in duplicate:
            commands = " ".join(step.get("run", "") for step in jobs[name]["steps"])
            gradle = [word for word in commands.split() if word.startswith(":") and word.count(":") == 2]
            self.assertTrue(gradle)
            self.assertTrue(set(gradle) <= coverage, name)
        for group in ("test-singbox", "test-engines-urnetwork-byedpi", "test-singbox-and-extra-modules", "coverage-gate"):
            step = jobs[group]["steps"][0]
            needs = {job: {"result": "skipped" if job in duplicate else "success"} for job in jobs[group]["needs"]}
            detector = needs["detect-open-pr-for-same-sha"]
            def check():
                return subprocess.run(["bash", "-ec", step["run"]], env={**os.environ, "NEEDS": json.dumps(needs)},
                                      capture_output=True).returncode
            self.assertNotEqual(check(), 0)
            detector["outputs"] = {"reuse_android": "true"}
            self.assertEqual(check(), 0)
            for name in needs:
                original = needs[name]["result"]
                needs[name]["result"] = "failure" if name in duplicate else "skipped"
                self.assertNotEqual(check(), 0, name)
                needs[name]["result"] = original
