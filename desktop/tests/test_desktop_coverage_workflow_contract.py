from pathlib import Path
import unittest


WORKFLOW = Path(__file__).resolve().parents[2] / ".github" / "workflows" / "desktop.yml"
GRADLE_BUILD = WORKFLOW.parents[2] / "desktop" / "build.gradle.kts"


class DesktopCoverageWorkflowContractTest(unittest.TestCase):
    def test_manual_and_reusable_runs_enforce_the_full_final_gate(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")

        self.assertIn(
            'if [[ "$EVENT_NAME" == "workflow_dispatch" ]]; then',
            workflow,
        )
        self.assertIn(
            'elif [[ -n "$COVERAGE_MODE" || -n "$DESKTOP_REF" || -n "$PACKAGE_VERSION" ]]; then',
            workflow,
        )
        self.assertIn('if [[ -n "$COVERAGE_MODE" && "$COVERAGE_MODE" != "final" ]]; then', workflow)
        self.assertIn('if [[ -z "$DESKTOP_REF" || -z "$PACKAGE_VERSION" ]]; then', workflow)
        self.assertIn('if: needs.desktop-coverage-scope.outputs.required == \'true\'', workflow)
        self.assertIn('required=true', workflow)
        self.assertIn("Enforce final Kotlin coverage gate", workflow)
        self.assertIn(
            "if: github.event_name == 'workflow_dispatch' || inputs.coverage-mode != '' || inputs.desktop-ref != '' || inputs.package-version != ''",
            workflow,
        )
        self.assertIn("jacocoTestCoverageVerification --console=plain", workflow)
        self.assertIn("desktop-ref:\n        description: Commit SHA from the desktop branch to build\n        required: true", workflow)
        self.assertIn("package-version:\n        description: Release version to use for desktop installer metadata\n        required: true", workflow)
        self.assertIn("coverage-mode:\n        description: Reusable workflow validation mode; must remain final\n        required: false\n        type: string\n        default: final", workflow)
        self.assertIn("ktlintCheck detekt jacocoTestReport", workflow)

    def test_final_gate_keeps_exact_line_and_branch_thresholds_and_scope(self):
        build = GRADLE_BUILD.read_text(encoding="utf-8")

        self.assertIn("sourceDirectories.setFrom(desktopCoverageSources)", build)
        self.assertIn("classDirectories.setFrom(desktopCoverageClasses)", build)
        self.assertIn('counter = "LINE"', build)
        self.assertIn('counter = "BRANCH"', build)
        self.assertEqual(2, build.count('minimum = BigDecimal("0.95")'))

    def test_push_and_pull_request_runs_enforce_the_measured_baseline(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn('changed_paths="$(git diff --name-only "$PR_BASE_SHA...$PR_HEAD_SHA")"', workflow)
        self.assertIn('changed_paths="$(git diff --name-only "$PUSH_BEFORE_SHA" "$HEAD_SHA")"', workflow)
        self.assertNotIn("outputs.enforce", workflow)
        self.assertIn(
            "verify_coverage_baseline.py desktop/build/reports/jacoco/test/jacocoTestReport.xml",
            workflow,
        )
        self.assertIn(
            "if: github.event_name != 'workflow_dispatch' && inputs.coverage-mode == '' && inputs.desktop-ref == '' && inputs.package-version == ''",
            workflow,
        )
        self.assertIn("test :shared-routing-ui:jvmTest ktlintCheck detekt jacocoTestReport", workflow)

    def test_linux_helper_coverage_is_measured_with_a_ninety_five_percent_gate(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("coverage==7.6.12", workflow)
        measured_sources = "desktop/linux/ozero-net-helper,desktop/linux/helper-src/protocol.py,desktop/linux/helper-src/lease_state.py,desktop/linux/helper-src/singbox_validation.py,desktop/linux/helper-src/request_validation.py,desktop/linux/helper-src/process_request_validation.py,desktop/linux/helper-src/warp_validation.py"
        self.assertIn(f"coverage run --branch --include='{measured_sources}'", workflow)
        self.assertIn(f"coverage report --include='{measured_sources}' --fail-under=95", workflow)
        self.assertLess(
            workflow.index("Check assembled root helper sources"),
            workflow.index("Run desktop network helper tests with coverage"),
        )

    def test_unclassified_coverage_log_tail_is_not_marked_as_an_error(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("::notice title=Desktop Kotlin coverage log tail::", workflow)


if __name__ == "__main__":
    unittest.main()
