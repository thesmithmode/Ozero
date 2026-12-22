import importlib.machinery
import importlib.util
import io
from pathlib import Path
import signal
import subprocess
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_cleanup", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperProcessCleanupTest(unittest.TestCase):
    def test_managed_child_is_reaped_after_stopping_its_owned_lease(self):
        process = mock.Mock()
        with mock.patch.object(helper, "stop_owned_lease") as stop:
            helper.stop_managed_child_lease("lease", 1000, process, "byedpi", 42)
        stop.assert_called_once_with("lease", 1000, process, "byedpi", 42)
        process.wait.assert_called_once_with(timeout=helper.HEV_STOP_TIMEOUT_SECONDS)

    def test_managed_child_reaping_timeout_keeps_cleanup_retryable(self):
        process = mock.Mock()
        process.wait.side_effect = subprocess.TimeoutExpired("child", 1)
        with mock.patch.object(helper, "stop_owned_lease"), \
                self.assertRaisesRegex(helper.HelperError, "did not stop"):
            helper.stop_managed_child_lease("lease", 1000, process, "byedpi", 42)

    def test_recovery_stops_remaining_leases_until_the_state_directory_is_empty(self):
        state = {"uid": 1000}
        with mock.patch.object(helper, "lease_files", side_effect=[["lease-a"], [], []]), \
                mock.patch.object(helper, "read_state", return_value=state), \
                mock.patch.object(helper, "stop_owned_lease") as stop:
            helper.recover_remaining_lease_state()
        stop.assert_called_once_with("lease-a", 1000)

        with mock.patch.object(helper, "lease_files", return_value=[]), \
                mock.patch.object(helper, "stop_owned_lease") as stop:
            helper.recover_remaining_lease_state()
        stop.assert_not_called()

    def test_recovery_skips_missing_or_failed_lease_and_fails_if_state_remains(self):
        with mock.patch.object(helper, "lease_files", side_effect=[["lease-a"], ["lease-a"]]), \
                mock.patch.object(helper, "read_state", return_value=None), \
                self.assertRaisesRegex(helper.HelperError, "could not be fully removed"):
            helper.recover_remaining_lease_state()

        with mock.patch.object(helper, "lease_files", side_effect=[["lease-a"], ["lease-a"]]), \
                mock.patch.object(helper, "read_state", return_value={"uid": 1000}), \
                mock.patch.object(helper, "stop_owned_lease", side_effect=helper.HelperError("busy")), \
                self.assertRaisesRegex(helper.HelperError, "could not be fully removed"):
            helper.recover_remaining_lease_state()

    def test_send_broker_sigterm_checks_identity_pidfd_races_and_errors(self):
        with mock.patch.object(helper, "proc_start_ticks", return_value=10):
            self.assertIsNone(helper.send_broker_sigterm(42, 11))

        with mock.patch.object(helper, "proc_start_ticks", return_value=10), \
                mock.patch.object(helper.os, "pidfd_open", side_effect=ProcessLookupError):
            self.assertIsNone(helper.send_broker_sigterm(42, 10))

        with mock.patch.object(helper, "proc_start_ticks", return_value=10), \
                mock.patch.object(helper.os, "pidfd_open", side_effect=OSError("denied")), \
                self.assertRaisesRegex(helper.HelperError, "could not be inspected"):
            helper.send_broker_sigterm(42, 10)

        with mock.patch.object(helper, "proc_start_ticks", side_effect=[10, 11]), \
                mock.patch.object(helper.os, "pidfd_open", return_value=7), \
                mock.patch.object(helper.os, "close") as close:
            self.assertIsNone(helper.send_broker_sigterm(42, 10))
        close.assert_called_once_with(7)

        with mock.patch.object(helper, "proc_start_ticks", return_value=10), \
                mock.patch.object(helper.os, "pidfd_open", return_value=7), \
                mock.patch.object(helper.signal, "pidfd_send_signal", side_effect=ProcessLookupError), \
                mock.patch.object(helper.os, "close") as close:
            self.assertIsNone(helper.send_broker_sigterm(42, 10))
        close.assert_called_once_with(7)

        with mock.patch.object(helper, "proc_start_ticks", return_value=10), \
                mock.patch.object(helper.os, "pidfd_open", return_value=7), \
                mock.patch.object(helper.signal, "pidfd_send_signal", side_effect=OSError("denied")), \
                mock.patch.object(helper.os, "close") as close, \
                self.assertRaisesRegex(helper.HelperError, "could not be stopped"):
            helper.send_broker_sigterm(42, 10)
        close.assert_called_once_with(7)

        with mock.patch.object(helper, "proc_start_ticks", return_value=10), \
                mock.patch.object(helper.os, "pidfd_open", return_value=7), \
                mock.patch.object(helper.signal, "pidfd_send_signal") as send:
            self.assertEqual(7, helper.send_broker_sigterm(42, 10))
        send.assert_called_once_with(7, signal.SIGTERM, None, 0)

    def test_send_broker_sigterm_requires_safe_kernel_primitives(self):
        with mock.patch.object(helper, "proc_start_ticks", return_value=10), \
                mock.patch.object(helper, "os", object()), \
                self.assertRaisesRegex(helper.HelperError, "Safe helper shutdown is unavailable"):
            helper.send_broker_sigterm(42, 10)

    def test_terminate_owned_process_uses_pidfd_and_escalates_after_timeout(self):
        state = {"pid": 42, "startTicks": 100}
        helper.terminate_owned_process({"pid": None, "startTicks": None})

        with mock.patch.object(helper, "os", object()), \
                self.assertRaisesRegex(helper.HelperError, "cannot safely stop"):
            helper.terminate_owned_process(state)

        with mock.patch.object(helper.os, "pidfd_open", side_effect=ProcessLookupError):
            helper.terminate_owned_process(state)
        with mock.patch.object(helper.os, "pidfd_open", side_effect=OSError("denied")), \
                self.assertRaisesRegex(helper.HelperError, "could not be safely stopped"):
            helper.terminate_owned_process(state)

        with mock.patch.object(helper.os, "pidfd_open", return_value=9), \
                mock.patch.object(helper, "proc_start_ticks", return_value=101), \
                mock.patch.object(helper.os, "close") as close:
            helper.terminate_owned_process(state)
        close.assert_called_once_with(9)

        with mock.patch.object(helper.os, "pidfd_open", return_value=9), \
                mock.patch.object(helper, "proc_start_ticks", return_value=100), \
                mock.patch.object(helper.signal, "pidfd_send_signal", side_effect=ProcessLookupError), \
                mock.patch.object(helper.os, "close") as close:
            helper.terminate_owned_process(state)
        close.assert_called_once_with(9)

        with mock.patch.object(helper.os, "pidfd_open", return_value=9), \
                mock.patch.object(helper, "proc_start_ticks", return_value=100), \
                mock.patch.object(helper.signal, "pidfd_send_signal", side_effect=OSError("denied")), \
                mock.patch.object(helper.os, "close") as close, \
                self.assertRaisesRegex(helper.HelperError, "could not be safely stopped"):
            helper.terminate_owned_process(state)
        close.assert_called_once_with(9)

        with mock.patch.object(helper.os, "pidfd_open", return_value=9), \
                mock.patch.object(helper, "proc_start_ticks", return_value=100), \
                mock.patch.object(helper, "wait_pidfd", return_value=True), \
                mock.patch.object(helper.signal, "pidfd_send_signal") as send, \
                mock.patch.object(helper.os, "close"):
            helper.terminate_owned_process(state)
        send.assert_called_once_with(9, signal.SIGTERM)

        with mock.patch.object(helper.os, "pidfd_open", return_value=9), \
                mock.patch.object(helper, "proc_start_ticks", return_value=100), \
                mock.patch.object(helper, "wait_pidfd", side_effect=[False, True]), \
                mock.patch.object(helper.signal, "pidfd_send_signal") as send, \
                mock.patch.object(helper.os, "close"):
            helper.terminate_owned_process(state)
        self.assertEqual([mock.call(9, signal.SIGTERM), mock.call(9, signal.SIGKILL)], send.call_args_list)

        with mock.patch.object(helper.os, "pidfd_open", return_value=9), \
                mock.patch.object(helper, "proc_start_ticks", return_value=100), \
                mock.patch.object(helper, "wait_pidfd", return_value=False), \
                mock.patch.object(helper.signal, "pidfd_send_signal"), \
                mock.patch.object(helper.os, "close") as close, \
                self.assertRaisesRegex(helper.HelperError, "did not stop"):
            helper.terminate_owned_process(state)
        close.assert_called_once_with(9)

    def test_pidfd_wait_and_close_handle_failures_are_bounded(self):
        poller = mock.Mock()
        poller.poll.return_value = [(9, helper.select.POLLIN)]
        with mock.patch.object(helper.select, "poll", return_value=poller):
            self.assertTrue(helper.wait_pidfd(9, 0.1))
        poller.register.assert_called_once_with(9, helper.select.POLLIN | helper.select.POLLHUP | helper.select.POLLERR)
        poller.poll.assert_called_once_with(100)

        poller.poll.return_value = []
        with mock.patch.object(helper.select, "poll", return_value=poller):
            self.assertFalse(helper.wait_pidfd(9, 0))
        poller.poll.assert_called_with(0)

        with mock.patch.object(helper.os, "close", side_effect=OSError("already closed")):
            helper.close_process_handle(9)

    def test_process_status_parser_handles_valid_missing_large_and_invalid_data(self):
        with mock.patch("builtins.open", return_value=io.BytesIO(b"Uid:\t1000\t1000\nGroups:\nNoColon\n")):
            self.assertEqual({"Uid": ["1000", "1000"], "Groups": []}, helper.proc_status_fields(42))
        with mock.patch("builtins.open", side_effect=OSError("missing")):
            self.assertIsNone(helper.proc_status_fields(42))
        with mock.patch("builtins.open", return_value=io.BytesIO(b"x" * (helper.MAX_PROC_STATUS_BYTES + 1))), \
                self.assertRaisesRegex(helper.HelperError, "status is too large"):
            helper.proc_status_fields(42)
        with mock.patch("builtins.open", return_value=io.BytesIO(b"\xff")), \
                self.assertRaisesRegex(helper.HelperError, "status is invalid"):
            helper.proc_status_fields(42)


if __name__ == "__main__":
    unittest.main()
