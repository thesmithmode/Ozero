from pathlib import Path
import unittest


ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = ROOT / ".github/workflows/desktop-deb-replay.yml"
DESKTOP_WORKFLOW = ROOT / ".github/workflows/desktop.yml"
REPLAY_SCRIPT = ROOT / ".github/scripts/replay-linux-deb.sh"


class DesktopDebReplayWorkflowContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.workflow = WORKFLOW.read_text(encoding="utf-8")
        cls.desktop_workflow = DESKTOP_WORKFLOW.read_text(encoding="utf-8")
        cls.replay_script = REPLAY_SCRIPT.read_text(encoding="utf-8")

    def test_replay_is_selected_by_non_release_tag_or_manual_run(self):
        self.assertIn("  push:\n    tags:\n      - 'deb-replay/*'", self.workflow)
        self.assertIn("  workflow_dispatch:", self.workflow)
        self.assertIn("source-run-id:", self.workflow)
        self.assertNotIn("v*.*.*", self.workflow)

    def test_source_run_is_same_repository_pc_or_deb_build_desktop_run_with_successful_package_job(self):
        for requirement in (
            '".github/workflows/desktop.yml"',
            '.head_branch == "PC"',
            '(.head_branch | startswith("deb-build/"))',
            '.event == "push"',
            '(.status == "in_progress" or .status == "completed")',
            '.head_repository.full_name == $repository',
            '.name == "linux-deb" and .conclusion == "success"',
            '.name == "ozero-linux-deb"',
            '.workflow_run.id == $run_id',
            ".expired == false",
        ):
            with self.subTest(requirement=requirement):
                self.assertIn(requirement, self.workflow)

    def test_only_the_selected_artifact_is_downloaded_and_one_deb_is_required(self):
        self.assertIn("artifact-ids: ${{ steps.provenance.outputs.artifact_id }}", self.workflow)
        self.assertIn("run-id: ${{ steps.provenance.outputs.source_run_id }}", self.workflow)
        self.assertIn("github-token: ${{ github.token }}", self.workflow)
        self.assertIn("mapfile -d '' packages", self.replay_script)
        self.assertIn('"${#packages[@]}" -eq 1', self.replay_script)
        self.assertIn("dpkg-deb --info", self.replay_script)

    def test_replay_installs_without_building_and_always_uploads_sanitized_results(self):
        self.assertIn("runs-on: ubuntu-22.04", self.workflow)
        self.assertIn("bash .github/scripts/replay-linux-deb.sh", self.workflow)
        self.assertIn("bash .github/scripts/replay-linux-deb.sh", self.desktop_workflow)
        self.assertIn("apt-get install --yes --no-install-recommends xvfb xauth xdotool dbus-x11", self.replay_script)
        self.assertIn("desktop/tests/smoke_linux_deb_replay.py", self.replay_script)
        self.assertIn("--output-dir", self.replay_script)
        self.assertNotIn("./gradlew", self.workflow)
        self.assertIn("if: always()", self.workflow)
        self.assertIn("Upload sanitized replay logs and harness summary", self.workflow)
        self.assertIn("diagnostics/apt-install.log", self.replay_script)
        self.assertIn("diagnostics/harness-stdout.log", self.replay_script)
        self.assertIn("timeout 5m sudo apt-get update", self.replay_script)
        self.assertIn("timeout 10m sudo apt-get install", self.replay_script)
        self.assertIn("if python3 desktop/tests/smoke_linux_deb_replay.py", self.replay_script)
        self.assertIn("REPLAY SUMMARY: ", self.replay_script)

    def test_pc_package_candidate_replay_is_independent_of_later_smokes(self):
        workflow = self.desktop_workflow
        candidate = workflow.index("name: Upload Linux Debian replay candidate")
        installed_smoke = workflow.index("name: Install Debian package and verify its launcher opens")
        replay_job = workflow.index("  linux-deb-replay:")
        self.assertLess(candidate, installed_smoke)
        self.assertIn("candidate_artifact_id: ${{ steps.upload-linux-deb-candidate.outputs.artifact-id }}", workflow)
        self.assertIn("needs: [linux-deb]", workflow[replay_job:])
        self.assertIn("always()", workflow[replay_job:])
        self.assertIn("needs.linux-deb.outputs.candidate_artifact_id != ''", workflow[replay_job:])
        self.assertIn("github.ref == 'refs/heads/PC'", workflow[candidate - 120:installed_smoke])
        self.assertIn("github.event.pull_request.base.ref == 'PC'", workflow[candidate - 120:installed_smoke])
        self.assertIn("name: ozero-linux-deb-candidate", workflow[candidate:installed_smoke])
        self.assertIn("run: bash .github/scripts/replay-linux-deb.sh", workflow[replay_job:])
        self.assertIn("Upload Linux Debian replay diagnostics", workflow[replay_job:])
        self.assertNotIn("./gradlew", workflow[replay_job:])


if __name__ == "__main__":
    unittest.main()
