from pathlib import Path
import unittest
import re

WORKFLOW = Path(__file__).resolve().parents[2] / ".github/workflows/desktop.yml"


class DebianParallelContract(unittest.TestCase):
    def test_packaging_refreshes_only_needed_indexes_before_installing_tools(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        build = workflow.split("\n  linux-deb-build:\n", 1)[1].split("\n  linux-deb:", 1)[0]
        install = build.split("      - name: Install Debian packaging tools\n", 1)[1].split("      - name:", 1)[0]
        commands = [line.strip() for line in install.split("run: |", 1)[1].splitlines() if line.strip()]
        self.assertEqual("timeout 8m sudo apt-get update -o Acquire::Languages=none -o Acquire::Retries=2", commands[0])
        self.assertIn("sudo apt-get install -y fakeroot", commands[1])

    def test_fast_compression_is_limited_to_pc_dot_and_pull_request_validation(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        build = workflow.split("\n  linux-deb-build:\n", 1)[1].split("\n  linux-deb:", 1)[0]
        step = build.split("      - name: Repack Linux package with root-owned network helper\n", 1)[1]
        step = step.split("      - name:", 1)[0]
        self.assertIn(
            "OZERO_DEB_FAST_COMPRESSION: ${{ inputs.desktop-ref == '' && "
            "(github.event_name == 'pull_request' || (github.event_name == 'push' && "
            "(github.ref == 'refs/heads/PC' || github.ref == 'refs/heads/dot'))) && '1' || '0' }}",
            step,
        )
        self.assertIn("run: bash desktop/scripts/package/repack-linux-deb.sh", step)
        self.assertEqual(1, workflow.count("OZERO_DEB_FAST_COMPRESSION:"))

    def test_consumers_share_verified_build(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        def job(name):
            return re.split(r"\n  [^ \n]", workflow.split(f"\n  {name}:\n", 1)[1], maxsplit=1)[0]
        build = job("linux-deb-build")
        self.assertIn("repack-linux-deb.sh", build)
        self.assertIn("sha256sum", build)
        for name in ("linux-deb", "linux-deb-replay", "linux-deb-distro-matrix",
                     "debian-trixie-first-launch", "linux-mint-xia-userspace"):
            with self.subTest(name=name):
                consumer = job(name)
                self.assertIn("needs: [linux-deb-build]", consumer)
                self.assertIn("needs.linux-deb-build.outputs.candidate_artifact_id", consumer)
                self.assertIn("merge-multiple: true", consumer)
                self.assertIn("sha256sum", consumer)
        self.assertIn("linux-deb-build", job("desktop-final-gate"))

    def test_mint_and_debian_first_launch_run_for_explicit_pc_and_dot_candidates(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        for name in ("linux-mint-xia-userspace", "debian-trixie-first-launch"):
            with self.subTest(name=name):
                job = re.split(r"\n  [^ \n]", workflow.split(f"\n  {name}:\n", 1)[1], maxsplit=1)[0]
                self.assertIn("always() && !cancelled() && needs.linux-deb-build.result == 'success'", job)
                self.assertIn("github.event_name == 'push'", job)
                self.assertIn("(github.ref == 'refs/heads/PC' || github.ref == 'refs/heads/dot')", job)
                self.assertIn("contains(github.event.head_commit.message, '[mint22]')", job)
                self.assertIn("github.event_name == 'pull_request'", job)
                self.assertIn("github.event.pull_request.base.ref == 'PC'", job)
                self.assertIn("github.event.pull_request.head.repo.full_name == github.repository", job)
                self.assertIn("contains(github.event.pull_request.title, '[mint22]')", job)
                self.assertNotIn("continue-on-error", job)
                if name == "linux-mint-xia-userspace":
                    self.assertIn("actions/checkout@", job)
                    self.assertIn("persist-credentials: false", job)

    def test_install_runs_after_skipped_optional_native_reuse(self):
        consumer = WORKFLOW.read_text(encoding="utf-8").split("\n  linux-deb:\n", 1)[1].split("\n  linux-deb-replay:", 1)[0]
        self.assertIn("always() && !cancelled() && needs.linux-deb-build.result == 'success'", consumer)
        self.assertIn("actions/setup-python@", consumer)
        self.assertLess(consumer.index("sudo apt-get update"), consumer.index("sudo apt-get install"))
