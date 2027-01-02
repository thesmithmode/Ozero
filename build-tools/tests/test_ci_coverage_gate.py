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
    def test_pc_pull_request_runs_android_once_through_desktop(self):
        android = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))
        desktop = yaml.safe_load(WORKFLOW.with_name("desktop.yml").read_text(encoding="utf-8"))
        triggers = android.get("on", android.get(True))
        self.assertCountEqual(triggers["pull_request"]["branches"], ["main", "dev"])
        self.assertIn("workflow_call", triggers)
        self.assertIn("PC", desktop.get("on", desktop.get(True))["pull_request"]["branches"])
        callers = [
            name for name, job in desktop["jobs"].items()
            if job.get("uses") == "./.github/workflows/ci.yml"
        ]
        self.assertEqual(callers, ["android-ci"])
        caller = desktop["jobs"]["android-ci"]
        self.assertIn("github.event_name == 'pull_request' && github.event.pull_request.base.ref == 'PC'", caller["if"])
        self.assertIs(caller["with"]["desktop-validation"], True)

    def test_rollup_depends_on_every_build_job_and_fails_closed(self):
        workflow = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))
        jobs = workflow["jobs"]
        gate = jobs["coverage-gate"]
        # compare-ui is an independent workflow_dispatch mode, skipped in builds.
        expected = set(jobs) - {"coverage-gate", "compare-ui"}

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
            for result in ("failure", "skipped", "cancelled", "missing"):
                with self.subTest(job=job, result=result):
                    results[job] = {} if result == "missing" else {"result": result}
                    failed = run_gate()
                    self.assertNotEqual(0, failed.returncode)
                    self.assertIn(f"::error::{job} returned {result}", failed.stdout)
                    results[job] = {"result": "success"}

        results.clear()
        self.assertNotEqual(0, run_gate().returncode)

    def test_ui_comparison_is_a_separate_dispatch_mode(self):
        jobs = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))["jobs"]
        compare = jobs["compare-ui"]
        self.assertEqual(
            "github.event_name == 'workflow_dispatch' && "
            "(inputs.compare_android_run != '' || inputs.compare_desktop_run != '')",
            compare["if"],
        )
        self.assertEqual("./.github/workflows/compare-ui.yml", compare["uses"])
        self.assertEqual(
            {"android-run": "${{ inputs.compare_android_run }}",
             "desktop-run": "${{ inputs.compare_desktop_run }}"},
            compare["with"],
        )
        self.assertEqual(
            "github.event_name != 'workflow_dispatch' || "
            "(inputs.compare_android_run == '' && inputs.compare_desktop_run == '')",
            jobs["detect-open-pr-for-same-sha"]["if"],
        )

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
