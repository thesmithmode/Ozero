import importlib.machinery
import importlib.util
import io
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_hev_diagnostics", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HevStartDiagnosticsTest(unittest.TestCase):
    def test_signal_stack_preflight_accepts_kernel_requirement_within_compiled_limit(self):
        entry = helper.struct.pack("=QQ", helper.AT_MINSIGSTKSZ, 11952)
        terminator = helper.struct.pack("=QQ", 0, 0)
        with mock.patch("builtins.open", mock.mock_open(read_data=entry + terminator)):
            helper.validate_hev_signal_stack_preflight()

    def test_signal_stack_preflight_reports_russian_error_above_compiled_limit(self):
        entry = helper.struct.pack("=QQ", helper.AT_MINSIGSTKSZ, helper.HEV_ALT_STACK_SIZE + 1)
        terminator = helper.struct.pack("=QQ", 0, 0)
        with mock.patch("builtins.open", mock.mock_open(read_data=entry + terminator)):
            with self.assertRaisesRegex(helper.HelperError, "Обновите приложение"):
                helper.validate_hev_signal_stack_preflight()

    def test_signal_stack_preflight_fails_closed_when_kernel_requirement_is_unavailable(self):
        with mock.patch("builtins.open", side_effect=OSError("auxv unavailable")), \
                self.assertRaisesRegex(helper.HelperError, "Не удалось проверить поддержку HEV"):
            helper.validate_hev_signal_stack_preflight()

        terminator = helper.struct.pack("=QQ", 0, 0)
        with mock.patch("builtins.open", mock.mock_open(read_data=terminator)), \
                self.assertRaisesRegex(helper.HelperError, "превышает возможности HEV"):
            helper.validate_hev_signal_stack_preflight()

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
