import pathlib
import subprocess
import unittest


SCRIPT = pathlib.Path(__file__).resolve().parents[2] / ".github/scripts/linux-deb-distro-smoke.sh"


class LinuxDebSmokeSudoPolicyTest(unittest.TestCase):
    def test_policy_covers_only_installed_smoke_commands(self):
        script = SCRIPT.read_text()
        start = script.index("smoke_sudo_policy()")
        end = script.index("\n}", start) + len("\n}")
        policy = subprocess.check_output(
            ["bash", "-c", script[start:end] + "\nsmoke_sudo_policy"], text=True
        )
        self.assertIn("ozero-ci ALL=(root) NOPASSWD:", policy)
        for command in (
            "/usr/bin/env PKEXEC_UID=* /usr/libexec/ozero/ozero-net-helper session",
            "/usr/bin/mktemp -d -- /tmp/ozero-pkexec-smoke.XXXXXX",
            "/usr/bin/install -o root -g root -m 0755 /tmp/ozero-pkexec-smoke-*/pkexec /tmp/ozero-pkexec-smoke.*/pkexec",
            "/usr/bin/chmod 0755 /tmp/ozero-pkexec-smoke.*",
            "/usr/bin/rm -rf -- /tmp/ozero-pkexec-smoke.*",
        ):
            self.assertIn(command, policy)
        self.assertNotIn("NOPASSWD: ALL", policy)

    def test_policy_is_installed_only_in_container_root_setup(self):
        script = SCRIPT.read_text()
        setup = script[script.index('if [[ "$(id -u)" -eq 0 ]]; then', script.index("cmp -s")):]
        self.assertIn('if [[ "${OZERO_INSIDE_CONTAINER:-}" == 1 ]]; then', setup)
        self.assertIn("visudo -cf", setup)
        self.assertIn("runuser -u ozero-ci -- sudo -n", setup)
