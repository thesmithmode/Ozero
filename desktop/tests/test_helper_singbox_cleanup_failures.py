import contextlib
import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock

from test_singbox_run_mode import run_request, socks_config

HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_singbox_cleanup_helper", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
CLASSIFIER_ID = "12345678-1234-4234-8234-123456789abc"
POLICY_ID = "01234567-89ab-cdef-0123-456789abcdef"
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperSingboxCleanupFailuresTest(unittest.TestCase):
    def make_lease(self, stack, process):
        stack.enter_context(mock.patch.object(helper, "validate_installation"))
        stack.enter_context(mock.patch.object(helper, "lease_lock", side_effect=contextlib.nullcontext))
        stack.enter_context(mock.patch.object(helper, "validate_singbox_run_leases", return_value={"uuid": POLICY_ID}))
        stack.enter_context(mock.patch.object(helper, "write_state"))
        stack.enter_context(mock.patch.object(helper, "start_singbox_process", return_value=(process, 123)))
        stack.enter_context(mock.patch.object(helper, "wait_for_singbox_process_privileges", return_value=True))
        stack.enter_context(mock.patch.object(helper, "monitor_managed_process"))
        request = helper.validate_singbox_run_request(run_request(socks_config()))
        return helper.start_singbox_run_lease(CLASSIFIER_ID, 1000, 1000, request, None)

    def test_policy_cleanup_failure_is_reported_after_process_exit(self):
        process = mock.Mock(pid=42)
        process.poll.return_value = 0
        with contextlib.ExitStack() as stack:
            lease = self.make_lease(stack, process)
            stack.enter_context(mock.patch.object(helper, "terminate_started_process"))
            cleanup = stack.enter_context(mock.patch.object(
                helper, "cleanup_singbox_policy_tun", side_effect=helper.HelperError("policy failure")))
            with self.assertRaisesRegex(helper.HelperError, "policy failure"):
                lease.stop()
            cleanup.assert_called_once_with(POLICY_ID, 1000, CLASSIFIER_ID)

    def test_process_failure_keeps_policy_failure_as_context(self):
        process = mock.Mock(pid=42)
        process.poll.return_value = 0
        class LegacyPythonError(helper.HelperError):
            add_note = None  # packaged Ubuntu 22.04 Python 3.10 has no BaseException.add_note

        failure = LegacyPythonError("process failure")
        with contextlib.ExitStack() as stack:
            lease = self.make_lease(stack, process)
            stack.enter_context(mock.patch.object(helper, "terminate_started_process", side_effect=failure))
            stack.enter_context(mock.patch.object(
                helper, "cleanup_singbox_policy_tun", side_effect=helper.HelperError("policy failure")))
            with self.assertRaisesRegex(helper.HelperError, "process failure") as raised:
                lease.stop()
        self.assertIn("Policy TUN cleanup also failed", raised.exception.__notes__)
        self.assertEqual("policy failure", str(raised.exception.__context__))

    def test_live_process_does_not_remove_policy_tun(self):
        process = mock.Mock(pid=42)
        process.poll.return_value = None
        with contextlib.ExitStack() as stack:
            lease = self.make_lease(stack, process)
            stack.enter_context(mock.patch.object(helper, "terminate_started_process"))
            cleanup = stack.enter_context(mock.patch.object(helper, "cleanup_singbox_policy_tun"))
            lease.stop()
            cleanup.assert_not_called()


if __name__ == "__main__":
    unittest.main()
