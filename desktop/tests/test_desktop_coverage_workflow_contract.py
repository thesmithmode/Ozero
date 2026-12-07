from pathlib import Path
import unittest


WORKFLOW = Path(__file__).resolve().parents[2] / ".github" / "workflows" / "desktop.yml"


class DesktopCoverageWorkflowContractTest(unittest.TestCase):
    def test_coverage_scope_requires_the_gate_for_manual_and_reusable_runs(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")

        self.assertNotIn("enforce-kotlin-coverage", workflow)
        self.assertIn(
            'if [[ "$EVENT_NAME" == "workflow_dispatch" || "$EVENT_NAME" == "workflow_call" ]]; then',
            workflow,
        )
        self.assertIn('if: needs.desktop-coverage-scope.outputs.required == \'true\'', workflow)
        self.assertIn('required=true', workflow)
        self.assertIn("jacocoTestCoverageVerification)", workflow)
        self.assertIn("ktlintCheck detekt jacocoTestReport", workflow)

    def test_push_and_pull_request_runs_enforce_coverage_when_scope_matches(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn('changed_paths="$(git diff --name-only "$PR_BASE_SHA...$PR_HEAD_SHA")"', workflow)
        self.assertIn('changed_paths="$(git diff --name-only "$PUSH_BEFORE_SHA" "$HEAD_SHA")"', workflow)
        self.assertNotIn("outputs.enforce", workflow)

    def test_linux_helper_coverage_is_measured_with_a_ninety_five_percent_gate(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("coverage==7.6.12", workflow)
        self.assertIn("coverage run --branch --include='desktop/linux/ozero-net-helper'", workflow)
        self.assertIn("coverage report --include='desktop/linux/ozero-net-helper' --fail-under=95", workflow)

    def test_unclassified_coverage_log_tail_is_not_marked_as_an_error(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("::notice title=Desktop Kotlin coverage log tail::", workflow)


if __name__ == "__main__":
    unittest.main()
