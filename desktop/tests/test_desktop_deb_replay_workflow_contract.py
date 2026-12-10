from pathlib import Path
import unittest


ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = ROOT / ".github/workflows/desktop-deb-replay.yml"


class DesktopDebReplayWorkflowContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.workflow = WORKFLOW.read_text(encoding="utf-8")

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
        self.assertIn("mapfile -d '' packages", self.workflow)
        self.assertIn('"${#packages[@]}" -ne 1', self.workflow)
        self.assertIn("dpkg-deb --info", self.workflow)

    def test_replay_installs_without_building_and_always_uploads_sanitized_results(self):
        self.assertIn("runs-on: ubuntu-22.04", self.workflow)
        self.assertIn("apt-get install --yes --no-install-recommends xvfb xauth xdotool dbus-x11", self.workflow)
        self.assertIn("desktop/tests/smoke_linux_deb_replay.py", self.workflow)
        self.assertIn("--output-dir", self.workflow)
        self.assertNotIn("./gradlew", self.workflow)
        self.assertIn("if: always()", self.workflow)
        self.assertIn("Upload sanitized replay logs and harness summary", self.workflow)
        self.assertIn("harness/summary.txt", self.workflow)
        self.assertIn("apt-install.raw.log", self.workflow)
        self.assertIn("harness-stdout.raw.log", self.workflow)
        self.assertIn("if timeout 5m sudo apt-get update", self.workflow)
        self.assertIn("if timeout 10m sudo apt-get install", self.workflow)
        self.assertIn("if python3 desktop/tests/smoke_linux_deb_replay.py", self.workflow)
        self.assertIn("REPLAY SUMMARY: ", self.workflow)


if __name__ == "__main__":
    unittest.main()
