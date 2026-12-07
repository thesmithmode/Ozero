import importlib.machinery
import importlib.util
import io
from pathlib import Path
import unittest


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_hev_diagnostics", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HevStartDiagnosticsTest(unittest.TestCase):
    def test_early_exit_reports_code_and_redacted_bounded_stderr(self):
        class Process:
            stderr = io.BytesIO(b"invalid config for private-user/private-pass")

            @staticmethod
            def poll():
                return 2

        process = Process()
        process._ozero_stderr_capture = helper.BoundedProcessStderr(process)
        process._ozero_diagnostic_secrets = ("private-user", "private-pass")

        error = helper.tunnel_process_exit_error(process)

        self.assertIn("exit code 2", str(error))
        self.assertIn("invalid config for [redacted]/[redacted]", str(error))
        self.assertNotIn("private-user", str(error))
        self.assertNotIn("private-pass", str(error))

    def test_stderr_capture_keeps_only_the_last_4096_bytes(self):
        class Process:
            stderr = io.BytesIO(b"x" * 5000)

        capture = helper.BoundedProcessStderr(Process())

        diagnostic = capture.diagnostic()
        self.assertEqual(1024, len(diagnostic))
        self.assertEqual("x" * 1024, diagnostic)


if __name__ == "__main__":
    unittest.main()
