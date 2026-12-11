import unittest
from pathlib import Path

import yaml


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

        run_script = "\n".join(step.get("run", "") for step in gate["steps"])
        for job_id in sorted(expected):
            if job_id == "detect-open-pr-for-same-sha":
                continue
            self.assertIn(f"needs.{job_id}.result", run_script)
            self.assertIn(f'test "${{{{ needs.{job_id}.result }}}}" = "success"', run_script)


if __name__ == "__main__":
    unittest.main()
