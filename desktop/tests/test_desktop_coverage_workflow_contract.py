from pathlib import Path
import unittest


WORKFLOW = Path(__file__).resolve().parents[2] / ".github" / "workflows" / "desktop.yml"


class DesktopCoverageWorkflowContractTest(unittest.TestCase):
    def test_final_manual_and_reusable_runs_always_enforce_coverage(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")

        self.assertNotIn("enforce-kotlin-coverage", workflow)
        self.assertIn(
            'if [[ "$EVENT_NAME" == "workflow_dispatch" || "$EVENT_NAME" == "workflow_call" ]]; then',
            workflow,
        )
        self.assertIn('if: needs.desktop-coverage-scope.outputs.required == \'true\'', workflow)
        self.assertIn('required=true', workflow)
        self.assertIn("echo \"enforce=$enforce\" >> \"$GITHUB_OUTPUT\"", workflow)
        self.assertIn("tasks+=(jacocoTestCoverageVerification)", workflow)

    def test_intermediate_pull_request_and_push_runs_only_report_coverage(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("enforce=false", workflow)
        self.assertIn(
            'if [[ "$EVENT_NAME" == "workflow_dispatch" || "$EVENT_NAME" == "workflow_call" ]]; then',
            workflow,
        )


if __name__ == "__main__":
    unittest.main()
