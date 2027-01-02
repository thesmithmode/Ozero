from pathlib import Path
import unittest


WORKFLOW = Path(__file__).resolve().parents[2] / ".github" / "workflows" / "desktop.yml"
GRADLE_BUILD = WORKFLOW.parents[2] / "desktop" / "build.gradle.kts"


class DesktopCoverageWorkflowContractTest(unittest.TestCase):
    def test_pc_coverage_does_not_skip_pushes_with_an_open_pr_or_desktop_only_changes(self):
        workflow = (WORKFLOW.parents[2] / ".github" / "workflows" / "ci.yml").read_text(encoding="utf-8")

        self.assertIn("const isPcValidation =", workflow)
        self.assertIn("context.ref === 'refs/heads/PC'", workflow)
        self.assertIn("context.payload.pull_request?.base?.ref === 'PC'", workflow)
        self.assertRegex(workflow, r"const runCi\s*=\s*\n\s*isPcValidation\s*\|\|")
        self.assertIn("((isPullRequestToProtectedBase || (isNonMainNonPullRequest && !skipPush)) && !desktopOnly)", workflow)

    def test_every_run_enforces_the_full_final_gate(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")

        self.assertIn('if [[ -n "$COVERAGE_MODE" && "$COVERAGE_MODE" != "final" ]]; then', workflow)
        self.assertIn('if [[ -z "$DESKTOP_REF" || -z "$PACKAGE_VERSION" ]]; then', workflow)
        self.assertIn("needs.desktop-coverage-scope.outputs.required == 'true'", workflow)
        self.assertIn("needs.native-artifact-reuse.outputs.reuse == 'true'", workflow)
        self.assertIn('echo "required=true" >> "$GITHUB_OUTPUT"', workflow)
        self.assertIn("Generate and verify desktop JaCoCo report from completed tests", workflow)
        self.assertNotIn("Enforce interim Kotlin no-regression baseline", workflow)
        self.assertNotIn("if: github.event_name == 'workflow_dispatch' || inputs.coverage-mode", workflow)
        self.assertIn("jacocoTestReport jacocoTestCoverageVerification -x test -x :shared-routing-ui:jvmTest", workflow)
        self.assertIn("--console=plain", workflow)
        self.assertIn("desktop-ref:\n        description: Commit SHA from the desktop branch to build\n        required: true", workflow)
        self.assertIn("package-version:\n        description: Release version to use for desktop installer metadata\n        required: true", workflow)
        self.assertIn("coverage-mode:\n        description: Reusable workflow validation mode; must remain final\n        required: false\n        type: string\n        default: final", workflow)
        self.assertIn("tasks=(test :shared-routing-ui:jvmTest)", workflow)
        self.assertIn("Generate and verify desktop JaCoCo report from completed tests", workflow)

    def test_repository_coverage_runs_for_the_same_repo_dot2_and_dot3_validation_pr(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        scope = workflow.split("  OZERO_REPOSITORY_COVERAGE: >-", 1)[1].split("\njobs:", 1)[0]
        scope = " ".join(scope.split()).removeprefix("${{ ").removesuffix(" }}")
        native = workflow.split("  repository-native-coverage:", 1)[1].split("    uses:", 1)[0]
        self.assertEqual(scope, " ".join(native.split("if: >-", 1)[1].split()))
        self.assertIn("github.event_name == 'push'", scope)
        for branch in ("PC", "PC-grok-bot", "dot"):
            self.assertIn(f"github.ref == 'refs/heads/{branch}'", scope)
        self.assertIn(
            "(github.event_name == 'pull_request' && github.event.pull_request.base.ref == 'PC' && "
            "github.event.pull_request.head.repo.full_name == github.repository && (github.event.pull_request.head.ref == 'dot2' || github.event.pull_request.head.ref == 'dot3'))",
            scope,
        )
        for label in ("Inspect Python coverage", "Upload Python coverage", "Inspect repository Desktop", "Upload repository Desktop"):
            step = workflow.split("- name: " + label, 1)[1].split("- name:", 1)[0]
            self.assertIn("if: always() && env.OZERO_REPOSITORY_COVERAGE == 'true'", step)
        final_scope = workflow.split("          REPOSITORY_COVERAGE_REQUIRED: ${{ ", 1)[1].split(" }}", 1)[0]
        self.assertEqual(scope, final_scope)
        whole = workflow.split("  whole-repository-coverage:", 1)[1].split("    needs:", 1)[0]
        whole_if = " ".join(whole.split("if: >-", 1)[1].split())
        self.assertEqual("always() && !cancelled() && ( " + scope + ")", whole_if)

    def test_final_gate_keeps_exact_line_and_branch_thresholds_and_scope(self):
        build = GRADLE_BUILD.read_text(encoding="utf-8")

        self.assertIn("sourceDirectories.setFrom(desktopCoverageSources)", build)
        self.assertIn("classDirectories.setFrom(desktopCoverageClasses)", build)
        self.assertIn('layout.buildDirectory.dir("classes/java/main")', build)
        self.assertIn('sharedRoutingUi.layout.buildDirectory.dir("classes/java/jvm/main")', build)
        self.assertIn('counter = "LINE"', build)
        self.assertIn('counter = "BRANCH"', build)
        self.assertEqual(2, build.count('minimum = BigDecimal("0.95")'))

    def test_push_and_pull_request_runs_enforce_the_final_gate(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        self.assertNotIn("changed_paths=", workflow)
        self.assertNotIn("coverage_scope.py)", workflow)
        self.assertIn("jacocoTestReport jacocoTestCoverageVerification -x test -x :shared-routing-ui:jvmTest", workflow)
        self.assertIn("--console=plain", workflow)
        self.assertNotIn("verify_coverage_baseline.py", workflow)
        self.assertIn("tasks=(test :shared-routing-ui:jvmTest)", workflow)
        self.assertIn("Generate and verify desktop JaCoCo report from completed tests", workflow)

    def test_linux_helper_coverage_is_measured_with_a_ninety_five_percent_gate(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("coverage==7.6.12", workflow)
        measured_sources = "desktop/linux/ozero-net-helper,desktop/linux/helper-src/protocol.py,desktop/linux/helper-src/lease_state.py,desktop/linux/helper-src/singbox_validation.py,desktop/linux/helper-src/request_validation.py,desktop/linux/helper-src/process_request_validation.py,desktop/linux/helper-src/warp_validation.py,desktop/src/main/resources/linux_policy_probe.py"
        self.assertIn(f"coverage run --branch --include='{measured_sources}'", workflow)
        self.assertIn(f"coverage report --include='{measured_sources}' --fail-under=95", workflow)
        self.assertLess(
            workflow.index("Check assembled root helper sources"),
            workflow.index("Run desktop network helper tests with coverage"),
        )

    def test_unclassified_coverage_log_tail_is_not_marked_as_an_error(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("::notice title=Desktop Kotlin coverage log tail::", workflow)
        self.assertIn("log.stat().st_size - 65536", workflow)
        self.assertIn("jacocoTestReport|jacocoTestCoverageVerification", workflow)

    def test_partial_inputs_are_preserved_but_cannot_pass_the_gate(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("Verify complete Linux test results", workflow)
        self.assertIn('steps.linux-test-completeness.outcome }}" == success', workflow)
        self.assertIn("linux-completed.txt", workflow)
        self.assertIn("Keep matching execution data for diagnostics", workflow)
        self.assertIn('raise SystemExit("Incomplete JaCoCo inputs: "', workflow)
        self.assertIn("Require successful Linux and Windows test jobs", workflow)
        self.assertIn("Kotlin test jobs did not pass", workflow)

    def test_diagnostic_report_requires_data_without_recompiling(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("Determine whether a diagnostic JaCoCo report is possible", workflow)
        self.assertIn("Require diagnostic report inputs", workflow)
        self.assertIn("steps.report-inputs.outputs.ready != 'true'", workflow)
        self.assertIn("steps.report-inputs.outputs.ready == 'true'", workflow)
        self.assertIn("-x :compileKotlin -x :compileJava -x :shared-routing-ui:compileKotlinJvm", workflow)


if __name__ == "__main__":
    unittest.main()
