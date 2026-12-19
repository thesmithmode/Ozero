import json
import os
import subprocess
import unittest
from pathlib import Path

import yaml

from scripts.coverage.android_shards import SHARDS, tasks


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

    def test_android_coverage_keeps_checks_fresh_with_compilation_cache(self):
        workflow = yaml.safe_load(WORKFLOW.with_name("coverage-only.yml").read_text(encoding="utf-8"))
        self.assertEqual(list(SHARDS), workflow["jobs"]["android"]["strategy"]["matrix"]["shard"])
        for job in ("android", "gfvpn"):
            scope = " || matrix.shard != 'app'" if job == "android" else ""
            steps = workflow["jobs"][job]["steps"]
            setup = next(step for step in steps if "setup-gradle" in step.get("uses", ""))
            self.assertEqual(
                "${{ github.event_name != 'push' || github.ref != 'refs/heads/PC'" + scope + " }}",
                setup["with"]["cache-read-only"],
            )
            command = next(step["run"] for step in steps if "./gradlew" in step.get("run", ""))
            self.assertIn("--build-cache --init-script .github/scripts/android-coverage.init.gradle", command)
            self.assertNotIn("--no-build-cache", command)
            if job == "android":
                self.assertIn('tasks=$(python3 -m scripts.coverage.android_shards "$ANDROID_SHARD")', command)
                self.assertIn("android-coverage.init.gradle $tasks", command)
                for shard, modules in SHARDS.items():
                    for module in modules:
                        self.assertIn(f":{module}:jacocoTestCoverageVerification", tasks(shard))
            else:
                self.assertIn(":engine-gfvpn:jacocoTestCoverageVerification", command)


if __name__ == "__main__":
    unittest.main()
