import re
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]


class DesktopCiProcessTest(unittest.TestCase):
    def setUp(self):
        self.desktop_workflow = (ROOT / ".github/workflows/desktop.yml").read_text()
        self.wrapper_workflow = (ROOT / ".github/workflows/gradle-wrapper-validation.yml").read_text()
        self.ci_workflow = (ROOT / ".github/workflows/ci.yml").read_text()

    def branches_for(self, workflow, event):
        match = re.search(
            rf"(?ms)^  {event}:\n    branches:\n(?P<branches>(?:      - [^\n]+\n)+)",
            workflow,
        )
        self.assertIsNotNone(match, f"workflow is missing {event}.branches")
        return {line.removeprefix("      - ").strip("'\"") for line in match["branches"].splitlines()}

    def job_block(self, name):
        match = re.search(rf"(?m)^  {re.escape(name)}:\n", self.desktop_workflow)
        self.assertIsNotNone(match, f"Desktop workflow is missing required job {name}")
        next_job = re.search(r"(?m)^  [A-Za-z0-9_-]+:\n", self.desktop_workflow[match.end() :])
        end = match.end() + next_job.start() if next_job else len(self.desktop_workflow)
        return self.desktop_workflow[match.start() : end]

    def test_kotlin_jobs_survive_failures_but_release_cancelled_runs(self):
        for job in ("desktop-kotlin-tests", "desktop-kotlin-lint", "desktop-kotlin-coverage"):
            with self.subTest(job=job):
                header = self.job_block(job).split("    steps:", 1)[0]
                condition = re.search(r"(?m)^    if: >-\n((?:      .+\n)+)", header)
                self.assertIsNotNone(condition)
                self.assertEqual(
                    " ".join(condition.group(1).split()),
                    "always() && !cancelled() && needs.desktop-coverage-scope.outputs.required == 'true'",
                )

    def test_screenshot_comparison_requires_finished_producers_and_is_a_desktop_gate(self):
        comparison = self.job_block("compare-ui")
        self.assertIn("needs: [android-ci, desktop-kotlin-tests, windows-tests]", comparison)
        self.assertIn("uses: ./.github/workflows/compare-ui.yml", comparison)
        gate = self.job_block("desktop-final-gate")
        self.assertIn("- compare-ui", gate)
        self.assertIn("needs.compare-ui.result", gate)
        self.assertIn('"$UI_COMPARISON_REQUIRED" == true && "$UI_COMPARISON_RESULT" != success', gate)
        self.assertIn("uses: ./.github/workflows/compare-ui.yml", self.ci_workflow)
        for platform in ("android", "desktop"):
            self.assertIn(f"compare_{platform}_run:", self.ci_workflow)
            self.assertIn(f"inputs.compare_{platform}_run", self.ci_workflow)

    def test_child_branch_pushes_do_not_duplicate_pull_request_checks(self):
        for workflow in (self.desktop_workflow, self.wrapper_workflow, self.ci_workflow):
            self.assertNotIn("pc/**", self.branches_for(workflow, "push"))
        for workflow in (self.desktop_workflow, self.wrapper_workflow):
            self.assertIn("PC", self.branches_for(workflow, "pull_request"))

        self.assertEqual({"main", "dev"}, self.branches_for(self.ci_workflow, "pull_request"))
        self.assertIn("PC", self.branches_for(self.desktop_workflow, "push"))
        self.assertIn("PC", self.branches_for(self.wrapper_workflow, "push"))
        self.assertNotIn("PC", self.branches_for(self.ci_workflow, "push"))
        self.assertRegex(self.ci_workflow, r"(?m)^  workflow_call:")
        self.assertIn("uses: ./.github/workflows/ci.yml", self.job_block("android-ci"))
        self.assertIn("dev", self.branches_for(self.ci_workflow, "push"))

    def test_dot_checks_the_installed_package_and_protected_base_suites_without_a_pr(self):
        for workflow in (self.desktop_workflow, self.wrapper_workflow):
            self.assertIn("dot", self.branches_for(workflow, "push"))
        self.assertNotIn("dot", self.branches_for(self.ci_workflow, "push"))
        self.assertIn("context.ref === 'refs/heads/dot'", self.ci_workflow)
        for job in ("android-ci", "repository-native-coverage", "whole-repository-coverage",
                    "linux-engine-contract-ci", "linux-deb-replay", "linux-deb-acceptance", "desktop-final-gate"):
            with self.subTest(job=job):
                self.assertIn("refs/heads/dot", self.job_block(job).split("steps:", 1)[0])
        gate = self.job_block("desktop-final-gate")
        for flag in ("ENGINE_CONTRACT_REQUIRED", "DEBIAN_ACCEPTANCE_REQUIRED", "DEBIAN_REPLAY_REQUIRED",
                     "REPOSITORY_COVERAGE_REQUIRED", "WARP_HTTPS_REQUIRED"):
            self.assertRegex(gate, rf"(?m)^ +{flag}:.*refs/heads/dot")

    def test_desktop_manual_and_reusable_entry_points_remain_available(self):
        self.assertRegex(self.desktop_workflow, r"(?m)^  workflow_dispatch:")
        self.assertRegex(self.desktop_workflow, r"(?m)^  workflow_call:")

    def test_pc_final_gate_requires_every_runtime_package_and_coverage_result(self):
        final_gate = self.job_block("desktop-final-gate")

        self.assertIn("always()", final_gate)
        self.assertIn("github.ref == 'refs/heads/PC'", final_gate)
        self.assertIn("github.event.pull_request.base.ref == 'PC'", final_gate)
        self.assertIn("desktop-kotlin-coverage", final_gate)
        self.assertIn("actions/download-artifact", final_gate)
        self.assertIn("desktop/scripts/verify_desktop_coverage_report.py", final_gate)
        self.assertIn("ENGINE_CONTRACT_REQUIRED", final_gate)
        self.assertIn("DEBIAN_REPLAY_REQUIRED", final_gate)
        for required_job in (
            "desktop-linux-helper-tests",
            "desktop-coverage-scope",
            "desktop-kotlin-coverage",
            "linux-route-preflight",
            "native-linux",
            "native-linux-test-runtimes",
            "native-linux-fptn",
            "native-windows",
            "native-windows-fptn",
            "linux-routing-smokes",
            "linux-functional-smokes",
            "linux-engine-contract-ci",
            "linux-deb-build",
            "linux-deb",
            "linux-deb-replay",
            "windows-routing-smokes",
            "windows-functional-smokes",
            "windows-tests",
            "android-ci",
            "repository-native-coverage",
            "whole-repository-coverage",
            "windows-service-package-contract",
            "windows-package",
            "windows-exe",
        ):
            with self.subTest(job=required_job):
                self.assertIn(f"needs.{required_job}.result", final_gate)

        for marker in ("REPOSITORY_COVERAGE_REQUIRED", "refs/heads/PC-grok-bot", "inputs.desktop-ref == ''"):
            self.assertIn(marker, final_gate)
        whole = self.job_block("whole-repository-coverage")
        for dependency in ("android-ci", "repository-native-coverage", "desktop-kotlin-coverage"):
            self.assertIn(dependency, whole)
        self.assertIn("--android-shards", whole)

    def test_each_required_desktop_block_records_its_checked_sha(self):
        jobs = (
            "desktop-linux-helper-tests",
            "desktop-coverage-scope",
            "desktop-kotlin-coverage",
            "linux-route-preflight",
            "native-linux",
            "native-linux-test-runtimes",
            "native-windows",
            "linux-routing-smokes",
            "linux-functional-smokes",
            "linux-deb-build",
            "linux-deb",
            "windows-routing-smokes",
            "windows-functional-smokes",
            "windows-tests",
            "windows-test-compile",
            "windows-service-package-contract",
            "windows-package",
            "windows-exe",
        )
        for name in jobs:
            with self.subTest(job=name):
                block = self.job_block(name)
                if name == "native-linux":
                    self.assertIn("steps: *native-linux-steps", block)
                    block = self.job_block("native-linux-test-runtimes")
                    self.assertIn("steps: &native-linux-steps", block)
                self.assertIn("uses: ./.github/actions/record-desktop-validation-sha", block)
                self.assertIn("block_sha:", block)
                self.assertIn("checkout_sha:", block)

    def test_sha_action_rejects_mutable_or_malformed_refs_and_records_summary(self):
        action = (ROOT / ".github/actions/record-desktop-validation-sha/action.yml").read_text()
        self.assertIn('"$BLOCK_SHA" =~ ^[0-9a-f]{40}$', action)
        self.assertIn('"$CHECKOUT_SHA" =~ ^[0-9a-f]{40}$', action)
        self.assertIn("[0-9a-f]{40}$", action)
        self.assertIn("$GITHUB_STEP_SUMMARY", action)
        self.assertIn("Block/source SHA:", action)
        self.assertIn("Checked tree SHA:", action)


if __name__ == "__main__":
    unittest.main()
