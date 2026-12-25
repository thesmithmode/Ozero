import pathlib
import re
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch


ROOT = pathlib.Path(__file__).resolve().parents[2]
SCRIPT = ROOT / ".github/scripts/linux-deb-distro-smoke.sh"
KOTLIN = ROOT / "desktop/src/smoke/kotlin/ru/ozero/desktop/DesktopLinuxPackageSmoke.kt"


def policy_for(uid):
    script = SCRIPT.read_text()
    start = script.index("smoke_sudo_policy()")
    end = script.index("\n}", start) + len("\n}")
    return subprocess.check_output(
        ["bash", "-c", script[start:end] + '\nsmoke_sudo_policy "$1"', "policy", uid],
        text=True,
    )


def find_visudo():
    return shutil.which("visudo.ws") or shutil.which("visudo")


class LinuxDebSmokeSudoPolicyTest(unittest.TestCase):
    def setUp(self):
        self.policy = policy_for("1000")
        self.rules = {}
        for line in self.policy.splitlines():
            prefix = "ozero-ci ALL=(root) NOPASSWD: "
            self.assertTrue(line.startswith(prefix))
            command, pattern = line[len(prefix):].split(" ", 1)
            self.assertTrue(pattern.startswith("^") and pattern.endswith("$"))
            self.assertNotIn("*", pattern)
            self.rules[command] = re.compile(pattern)

    def test_allowed_and_rejected_arguments(self):
        cases = {
            "/usr/bin/env": (
                ["PKEXEC_UID=1000 /usr/libexec/ozero/ozero-net-helper session"],
                ["PKEXEC_UID=0 /usr/libexec/ozero/ozero-net-helper session",
                 "PKEXEC_UID=1000 /bin/sh", "PKEXEC_UID=1000 /usr/libexec/ozero/ozero-net-helper other"],
            ),
            "/usr/bin/mktemp": (
                ["-d -- /tmp/ozero-pkexec-smoke.XXXXXX"],
                ["-d -- /tmp/other.XXXXXX", "-d -- /tmp/ozero-pkexec-smoke.XXXXXX extra"],
            ),
            "/usr/bin/install": (
                ["-o root -g root -m 0755 /tmp/ozero-pkexec-smoke-123/pkexec /tmp/ozero-pkexec-smoke.aB1234/pkexec"],
                ["-o root -g root -m 0755 /tmp/ozero-pkexec-smoke.123/pkexec /tmp/ozero-pkexec-smoke.aB1234/pkexec",
                 "-o root -g root -m 0755 /tmp/ozero-pkexec-smoke-123/pkexec /etc/passwd",
                 "-o root -g root -m 0755 /tmp/ozero-pkexec-smoke-123/pkexec extra /tmp/ozero-pkexec-smoke.aB1234/pkexec"],
            ),
            "/usr/bin/chmod": (
                ["0755 /tmp/ozero-pkexec-smoke.aB1234"],
                ["0755 /tmp/ozero-pkexec-smoke-123", "0755 /tmp/ozero-pkexec-smoke.aB1234 /etc"],
            ),
            "/usr/bin/rm": (
                ["-rf -- /tmp/ozero-pkexec-smoke.aB1234"],
                ["-rf -- /tmp/ozero-pkexec-smoke.aB1234/extra", "-rf -- /tmp/ozero-pkexec-smoke-123",
                 "-rf -- /tmp/ozero-pkexec-smoke.aB1234 /", "-rf -- /tmp/ozero-pkexec-smoke.*"],
            ),
        }
        self.assertEqual(set(self.rules), set(cases))
        for command, (allowed, rejected) in cases.items():
            for arguments in allowed:
                with self.subTest(command=command, arguments=arguments):
                    self.assertIsNotNone(self.rules[command].fullmatch(arguments))
            for arguments in rejected:
                with self.subTest(command=command, arguments=arguments):
                    self.assertIsNone(self.rules[command].fullmatch(arguments))

    def test_policy_uid_is_numeric_and_exact(self):
        self.assertIn("PKEXEC_UID[=]12345 ", policy_for("12345"))
        with self.assertRaises(subprocess.CalledProcessError):
            policy_for("1000.*")

    def test_matches_kotlin_temp_paths_and_commands(self):
        kotlin = KOTLIN.read_text()
        for fragment in (
            'Files.createTempDirectory("ozero-pkexec-smoke-")',
            'Regex("ozero-pkexec-smoke[.][a-zA-Z0-9]+")',
            '"mktemp", "-d", "--", "/tmp/ozero-pkexec-smoke.XXXXXX"',
            '"-o",\n                    "root",\n                    "-g",\n                    "root",\n                    "-m",\n                    "0755"',
            '"chmod", "0755", createdHelperDirectory.toString()',
            '"rm", "-rf", "--", directory.toString()',
            '"env", "PKEXEC_UID=$uid", helperPath, "session"',
        ):
            self.assertIn(fragment, kotlin)

    def test_container_setup_validates_policy_and_command_permissions(self):
        script = SCRIPT.read_text()
        setup = script[script.index('if [[ "$(id -u)" -eq 0 ]]; then', script.index("cmp -s")):]
        self.assertIn('if [[ "${OZERO_INSIDE_CONTAINER:-}" == 1 ]]; then', setup)
        self.assertIn("visudo -cf", setup)
        self.assertIn("runuser -u ozero-ci -- sudo -n -l --", setup)
        self.assertIn("check_sudo_command /usr/bin/install", setup)
        self.assertIn("if check_sudo_command /usr/bin/env", setup)

    def test_visudo_prefers_classic_sudo_for_regex_policy(self):
        with patch("shutil.which", side_effect=lambda name: {
            "visudo.ws": "/usr/sbin/visudo.ws",
            "visudo": "/usr/sbin/visudo",
        }.get(name)):
            self.assertEqual(find_visudo(), "/usr/sbin/visudo.ws")
        with patch("shutil.which", side_effect=lambda name: {
            "visudo": "/usr/sbin/visudo",
        }.get(name)):
            self.assertEqual(find_visudo(), "/usr/sbin/visudo")

    def test_visudo_accepts_policy_when_available(self):
        visudo = find_visudo()
        if not visudo:
            self.skipTest("visudo is unavailable")
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8") as policy_file:
            policy_file.write(self.policy)
            policy_file.flush()
            result = subprocess.run([visudo, "-cf", policy_file.name], capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, f"{visudo}: {result.stdout}\n{result.stderr}")
