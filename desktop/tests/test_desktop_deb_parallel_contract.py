from pathlib import Path
import unittest
import re

WORKFLOW = Path(__file__).resolve().parents[2] / ".github/workflows/desktop.yml"


class DebianParallelContract(unittest.TestCase):
    def test_consumers_share_verified_build(self):
        workflow = WORKFLOW.read_text()
        def job(name):
            return re.split(r"\n  [^ \n]", workflow.split(f"\n  {name}:\n", 1)[1], maxsplit=1)[0]
        build = job("linux-deb-build")
        self.assertIn("repack-linux-deb.sh", build)
        self.assertIn("sha256sum", build)
        for name in ("linux-deb", "linux-deb-replay", "linux-deb-distro-matrix"):
            with self.subTest(name=name):
                consumer = job(name)
                self.assertIn("needs: [linux-deb-build]", consumer)
                self.assertIn("needs.linux-deb-build.outputs.candidate_artifact_id", consumer)
                self.assertIn("merge-multiple: true", consumer)
                self.assertIn("sha256sum", consumer)
        self.assertIn("linux-deb-build", job("desktop-final-gate"))
