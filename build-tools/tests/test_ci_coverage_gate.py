import json
import os
import subprocess
import unittest
from pathlib import Path

import yaml

from scripts.coverage.android_shards import JOBS
from scripts.coverage.aggregate_coverage import ANDROID_MODULES


WORKFLOW = Path(__file__).resolve().parents[2] / ".github" / "workflows" / "ci.yml"


class CoverageGateContractTest(unittest.TestCase):
    def test_rollup_depends_on_every_other_ci_job_and_fails_closed(self):
        workflow = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))
        jobs = workflow["jobs"]
        gate = jobs["coverage-gate"]
        expected = set(jobs) - {"coverage-gate"}

        self.assertEqual(expected, set(gate["needs"]))
        self.assertIn("always()", gate["if"])
        self.assertIn("!cancelled()", gate["if"])
        self.assertIn("outputs.run_ci == 'true'", gate["if"])

        step = gate["steps"][0]
        self.assertEqual("${{ toJSON(needs) }}", step["env"]["NEEDS"])
        results = {job: {"result": "success"} for job in expected}

        def run_gate():
            return subprocess.run(
                ["bash", "-eo", "pipefail", "-c", step["run"]],
                env={**os.environ, "NEEDS": json.dumps(results)},
                capture_output=True,
                text=True,
            )

        passed = run_gate()
        self.assertEqual(0, passed.returncode, passed.stderr)
        for job in sorted(expected):
            with self.subTest(job=job):
                results[job]["result"] = "failure"
                failed = run_gate()
                self.assertNotEqual(0, failed.returncode)
                self.assertIn(f"::error::{job} returned failure", failed.stdout)
                results[job]["result"] = "success"

        results["test-app"]["result"] = "skipped"
        results["assemble-debug"]["result"] = "cancelled"
        failed = run_gate()
        self.assertNotEqual(0, failed.returncode)
        self.assertIn("::error::test-app returned skipped", failed.stdout)
        self.assertIn("::error::assemble-debug returned cancelled", failed.stdout)

    def test_android_jobs_produce_fresh_coverage_once(self):
        workflow = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))
        jobs = workflow["jobs"]
        modules = [module for group in JOBS.values() for module in group]
        self.assertCountEqual(modules, [*ANDROID_MODULES, "buildSrc"])
        for job, owned in JOBS.items():
            steps = jobs[job]["steps"]
            commands = "\n".join(step.get("run", "") for step in steps)
            test_commands = "\n".join(step.get("run", "") for step in steps
                                      if "android-coverage.init.gradle" in step.get("run", ""))
            self.assertNotIn("reuse_android", jobs[job].get("if", ""))
            self.assertIn("--build-cache --init-script .github/scripts/android-coverage.init.gradle", commands)
            for module in owned:
                test = "test" if module in ("buildSrc", "shared-warp-settings") else "testDebugUnitTest"
                self.assertEqual(test_commands.count(f":{module}:{test} "), 1, job)
                self.assertIn(f":{module}:jacocoTestReport", commands)
                self.assertIn(f":{module}:jacocoTestCoverageVerification", commands)
            self.assertIn(f"stage {job} ", commands)
            upload = next(step for step in steps if step.get("name") == "Upload fresh coverage data")
            self.assertEqual(upload["with"]["name"], f"coverage-ci-android-{job}")
        fptn = "\n".join(step.get("run", "") for step in jobs["test-engine-fptn"]["steps"])
        self.assertIn(":engine-gfvpn:testDebugUnitTest", fptn)
        self.assertIn(":engine-gfvpn:jacocoTestCoverageVerification", fptn)
        self.assertIn("stage gfvpn ", fptn)

    def test_pc_push_uses_desktop_caller_and_ci_remains_reusable(self):
        workflow = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))
        triggers = workflow.get("on", workflow.get(True))
        self.assertEqual(triggers["push"]["branches"], ["dev"])
        self.assertIn("workflow_call", triggers)
        self.assertIn("pull_request", triggers)
        self.assertIn("workflow_dispatch", triggers)
        self.assertNotIn("github.workflow", workflow["concurrency"]["group"])


if __name__ == "__main__":
    unittest.main()
