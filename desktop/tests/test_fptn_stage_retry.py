import sys
import unittest
from pathlib import Path
from unittest import mock


STAGER_DIRECTORY = (
    Path(__file__).resolve().parents[1] / "scripts" / "native" / "fptn"
)
sys.path.insert(0, str(STAGER_DIRECTORY))

import stage


class FptnStageRetryTest(unittest.TestCase):
    @mock.patch.object(stage, "run")
    def test_retries_archive_integrity_failure_once(self, run):
        run.side_effect = [RuntimeError("SHA256 signature failed"), "installed"]

        stage.run_conan_install(["conan", "install"], {})

        self.assertEqual(run.call_count, 2)

    @mock.patch.object(stage, "run")
    def test_does_not_retry_other_install_failures(self, run):
        run.side_effect = RuntimeError("package build failed")

        with self.assertRaisesRegex(RuntimeError, "package build failed"):
            stage.run_conan_install(["conan", "install"], {})

        run.assert_called_once()

    @mock.patch.object(stage, "run")
    def test_stops_after_second_integrity_failure(self, run):
        run.side_effect = RuntimeError("SHA256 signature failed")

        with self.assertRaisesRegex(RuntimeError, "SHA256 signature failed"):
            stage.run_conan_install(["conan", "install"], {})

        self.assertEqual(run.call_count, 2)


if __name__ == "__main__":
    unittest.main()
