from pathlib import Path
import re
import unittest


WORKFLOW = Path(__file__).resolve().parents[2] / ".github/workflows/desktop.yml"


def job(source, name):
    return re.split(r"\n  [^ \n]", source.split(f"\n  {name}:\n", 1)[1], maxsplit=1)[0]


class LinuxDebPolkitCiContract(unittest.TestCase):
    def test_both_runners_test_the_same_installed_candidate_and_gate_the_result(self):
        source = WORKFLOW.read_text(encoding="utf-8")
        old = job(source, "linux-deb")
        modern = job(source, "linux-deb-polkit-noble")
        self.assertIn("runs-on: ubuntu-22.04", old)
        self.assertIn("runs-on: ubuntu-24.04", modern)
        self.assertIn("OZERO_POLKIT_EXPECT_BACKEND=LOCAL", old)
        self.assertIn("OZERO_POLKIT_EXPECT_BACKEND=JS", modern)
        for candidate in (old, modern):
            self.assertIn("needs.linux-deb-build.outputs.candidate_artifact_id", candidate)
            self.assertIn("sha256sum -c SHA256SUMS", candidate)
            self.assertIn("desktop/tests/smoke_linux_deb_polkit.py", candidate)
            step = candidate.split("desktop/tests/smoke_linux_deb_polkit.py", 1)[0].rsplit("      - name:", 1)[-1]
            step += candidate.split("desktop/tests/smoke_linux_deb_polkit.py", 1)[1].split("\n      - ", 1)[0]
            self.assertNotIn("continue-on-error", step)
            if candidate == modern:
                self.assertNotRegex(step, r"(?m)^\s+if:")
            else:
                self.assertIn("steps.installed-deb.outcome == 'success'", step)
            self.assertIn('"$OZERO_INSTALLED_LAUNCHER" .github/scripts/linux-deb-menu-smoke.sh', step)
        self.assertIn("sudo apt-get install", modern)
        for package in ("fontconfig", "libpam-systemd", "polkitd", "procps", "passwd"):
            self.assertRegex(modern, rf"\b{package}\b")
        self.assertIn(".github/scripts/linux-deb-menu-smoke.sh", modern)
        gate = job(source, "desktop-final-gate")
        self.assertIn("- linux-deb-polkit-noble", gate)
        self.assertIn("${{ needs.linux-deb-polkit-noble.result }}", gate)
        self.assertIn('"Debian Polkit on Ubuntu 24.04:$DEBIAN_POLKIT_NOBLE_RESULT"', gate)
        self.assertIn('if [[ "$status" != success ]]; then failed=1; fi', gate)
