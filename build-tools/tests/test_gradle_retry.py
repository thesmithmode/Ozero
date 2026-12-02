import os
import subprocess
import tempfile
import unittest
from pathlib import Path


REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
RETRY_SCRIPT = REPOSITORY_ROOT / ".github/scripts/gradle-retry.sh"


class GradleRetryTest(unittest.TestCase):
    def run_fake_gradle(self, mode):
        with tempfile.TemporaryDirectory() as temporary_directory:
            temporary_path = Path(temporary_directory)
            fake_gradle = temporary_path / "fake-gradle"
            counter_file = temporary_path / "invocations"
            fake_gradle.write_text(
                "#!/usr/bin/env bash\n"
                "set -eu\n"
                "count=0\n"
                "if [[ -f \"$INVOCATION_COUNT_FILE\" ]]; then\n"
                "  read -r count < \"$INVOCATION_COUNT_FILE\"\n"
                "fi\n"
                "count=$((count + 1))\n"
                "printf '%s\\n' \"$count\" > \"$INVOCATION_COUNT_FILE\"\n"
                "case \"$RESPONSE_MODE\" in\n"
                "  recover)\n"
                "    if [[ $count -lt 3 ]]; then\n"
                "      echo \"Could not GET 'https://repo.maven.apache.org/maven2/example.pom'. Received status code 429 from server: Too Many Requests\"\n"
                "      exit 1\n"
                "    fi\n"
                "    echo 'BUILD SUCCESSFUL'\n"
                "    exit 0\n"
                "    ;;\n"
                "  exhaust)\n"
                "    echo \"Could not GET 'https://repo.maven.apache.org/maven2/example.pom'. Received status code 429 from server: Too Many Requests\"\n"
                "    exit 1\n"
                "    ;;\n"
                "  test-failure)\n"
                "    echo 'There were failing tests'\n"
                "    exit 7\n"
                "    ;;\n"
                "esac\n",
                encoding="utf-8",
            )
            fake_gradle.chmod(0o755)
            fake_sleep = temporary_path / "sleep"
            fake_sleep.write_text("#!/usr/bin/env bash\nexit 0\n", encoding="utf-8")
            fake_sleep.chmod(0o755)
            environment = os.environ.copy()
            environment["PATH"] = f"{temporary_path}{os.pathsep}{environment['PATH']}"
            environment["INVOCATION_COUNT_FILE"] = str(counter_file)
            environment["RESPONSE_MODE"] = mode

            result = subprocess.run(
                ["bash", str(RETRY_SCRIPT), str(fake_gradle)],
                cwd=REPOSITORY_ROOT,
                env=environment,
                capture_output=True,
                text=True,
                timeout=10,
                check=False,
            )
            invocations = int(counter_file.read_text(encoding="utf-8").strip())
            return result, invocations

    def test_retries_transient_429_until_gradle_succeeds(self):
        result, invocations = self.run_fake_gradle("recover")

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(3, invocations)
        self.assertIn("Transient Gradle repository failure", result.stdout)

    def test_does_not_retry_test_failure(self):
        result, invocations = self.run_fake_gradle("test-failure")

        self.assertEqual(7, result.returncode, result.stdout + result.stderr)
        self.assertEqual(1, invocations)

    def test_stops_after_five_transient_failures(self):
        result, invocations = self.run_fake_gradle("exhaust")

        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertEqual(5, invocations)


if __name__ == "__main__":
    unittest.main()
