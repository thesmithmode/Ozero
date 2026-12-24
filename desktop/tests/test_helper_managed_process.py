import contextlib
import importlib.machinery
import importlib.util
from pathlib import Path
import threading
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_managed", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class StopAfterOneWait:
    def __init__(self):
        self.waited = False

    def is_set(self):
        return self.waited

    def wait(self, _seconds):
        self.waited = True
        return True


class HelperManagedProcessTest(unittest.TestCase):
    def test_ready_wait_marks_a_byedpi_lease_active_and_returns_its_pid(self):
        state = {"uid": 1000, "mode": "byedpi", "phase": "starting"}
        process = mock.Mock(pid=42)
        process.poll.return_value = None
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper.time, "monotonic", side_effect=[0.0, 0.0]), \
                mock.patch.object(helper, "bydpi_listener_state", return_value="owned"), \
                mock.patch.object(helper, "verify_bydpi_process_privileges", return_value=True), \
                mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                mock.patch.object(helper, "read_state", return_value=state), \
                mock.patch.object(helper, "write_state") as write_state:
            result = helper.wait_for_managed_process_ready(
                "lease-a", 1000, 1000, process, 7, "byedpi", 1080, threading.Event(),
            )
        self.assertEqual("READY 42", result)
        self.assertEqual("active", state["phase"])
        write_state.assert_called_once_with(state)

    def test_ready_wait_handles_hev_readiness_and_interruption_cases(self):
        process = mock.Mock(pid=42)
        process.poll.return_value = None
        state = {"uid": 1000, "mode": "hev", "phase": "starting"}
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper.time, "monotonic", side_effect=[0.0, 0.0]), \
                mock.patch.object(helper, "verify_hev_process_privileges", return_value=True), \
                mock.patch.object(helper, "active_interface", return_value=True), \
                mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                mock.patch.object(helper, "read_state", return_value=state), \
                mock.patch.object(helper, "write_state"):
            result = helper.wait_for_managed_process_ready(
                "lease-a", 1000, 1000, process, 7, "hev", "ozero0", threading.Event(),
            )
        self.assertEqual("READY", result)

        with mock.patch.object(helper, "STOP_REQUESTED", True), \
                self.assertRaisesRegex(helper.HelperError, "Start cancelled"):
            helper.wait_for_managed_process_ready(
                "lease-a", 1000, 1000, process, 7, "hev", "ozero0", threading.Event(),
            )

        cancelled = threading.Event()
        cancelled.set()
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                self.assertRaisesRegex(helper.HelperError, "Start cancelled"):
            helper.wait_for_managed_process_ready(
                "lease-a", 1000, 1000, process, 7, "hev", "ozero0", cancelled,
            )

        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper.time, "monotonic", side_effect=[0, 0]), \
                mock.patch.object(helper, "bydpi_listener_state", return_value="occupied"), \
                self.assertRaises(helper.ByeDpiPortUnavailable):
            helper.wait_for_managed_process_ready(
                "lease-a", 1000, 1000, process, 7, "byedpi", 1080, threading.Event(),
            )

        process.poll.return_value = 1
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper.time, "monotonic", side_effect=[0, 0]), \
                mock.patch.object(helper, "tunnel_process_exit_error", return_value=helper.HelperError("exited")), \
                self.assertRaisesRegex(helper.HelperError, "exited"):
            helper.wait_for_managed_process_ready(
                "lease-a", 1000, 1000, process, 7, "hev", "ozero0", threading.Event(),
            )

    def test_ready_wait_fails_if_lease_disappears_or_process_never_becomes_ready(self):
        process = mock.Mock(pid=42)
        process.poll.return_value = None
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper.time, "monotonic", side_effect=[0.0, 0.0]), \
                mock.patch.object(helper, "bydpi_listener_state", return_value="owned"), \
                mock.patch.object(helper, "verify_bydpi_process_privileges", return_value=True), \
                mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                mock.patch.object(helper, "read_state", return_value=None), \
                self.assertRaisesRegex(helper.HelperError, "lease disappeared"):
            helper.wait_for_managed_process_ready(
                "lease-a", 1000, 1000, process, 7, "byedpi", 1080, threading.Event(),
            )

        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper, "HEV_STARTUP_TIMEOUT_SECONDS", 1), \
                mock.patch.object(helper.time, "monotonic", side_effect=[0, 0, 2]), \
                mock.patch.object(helper, "bydpi_listener_state", return_value="owned"), \
                mock.patch.object(helper, "verify_bydpi_process_privileges", return_value=False), \
                mock.patch.object(helper.time, "sleep"), \
                self.assertRaisesRegex(helper.HelperError, "did not become ready"):
            helper.wait_for_managed_process_ready(
                "lease-a", 1000, 1000, process, 7, "byedpi", 1080, threading.Event(),
            )

    def test_monitor_records_exit_and_retains_hev_guard_when_its_interface_disappears(self):
        state = {"uid": 1000, "phase": "active"}
        process = mock.Mock()
        process.poll.return_value = 3
        on_exit = mock.Mock()
        with mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                mock.patch.object(helper, "read_state", return_value=state), \
                mock.patch.object(helper, "write_state") as write_state:
            monitor = helper.monitor_managed_process("lease-a", 1000, process, "byedpi")
            monitor(on_exit, threading.Event())
        self.assertEqual("failed", state["phase"])
        write_state.assert_called_once_with(state)
        on_exit.assert_called_once_with(3)

        process.poll.return_value = None
        on_exit.reset_mock()
        stop_requested = StopAfterOneWait()
        state["phase"] = "active"
        with mock.patch.object(helper.time, "monotonic", return_value=2), \
                mock.patch.object(helper, "HEV_HEALTH_CHECK_INTERVAL_SECONDS", 0), \
                mock.patch.object(helper, "active_interface", return_value=False), \
                mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                mock.patch.object(helper, "read_state", return_value=state), \
                mock.patch.object(helper, "write_state") as write_state, \
                mock.patch.object(helper, "stop_owned_lease") as stop:
            monitor = helper.monitor_managed_process("lease-a", 1000, process, "hev", "ozero0")
            monitor(on_exit, stop_requested)
        stop.assert_not_called()
        self.assertEqual("failed", state["phase"])
        write_state.assert_called_once_with(state)
        on_exit.assert_called_once_with(1)

    def test_monitor_reports_failure_even_when_the_state_journal_cannot_be_written(self):
        for code in (17, None):
            with self.subTest(code=code):
                process = mock.Mock()
                process.poll.return_value = code
                state = {"uid": 1000, "phase": "active"}
                on_exit = mock.Mock()
                with mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                        mock.patch.object(helper, "read_state", return_value=state), \
                        mock.patch.object(helper, "write_state", side_effect=OSError("private path")), \
                        mock.patch.object(helper, "active_interface", return_value=False), \
                        mock.patch.object(helper, "HEV_HEALTH_CHECK_INTERVAL_SECONDS", 0), \
                        mock.patch.object(helper.time, "monotonic", return_value=2), \
                        mock.patch.object(helper, "stop_owned_lease") as stop, \
                        mock.patch.object(helper.sys, "stderr") as stderr:
                    helper.monitor_managed_process("lease-a", 1000, process, "hev", "ozero0")(
                        on_exit, StopAfterOneWait(),
                    )
                on_exit.assert_called_once_with(17 if code is not None else 1)
                stop.assert_not_called()
                self.assertIn("protection retained", stderr.write.call_args.args[0])
                self.assertNotIn("private path", stderr.write.call_args.args[0])

    def test_monitor_checks_healthy_hev_and_does_not_rewrite_stopping_lease(self):
        process = mock.Mock()
        process.poll.return_value = None
        stop_requested = StopAfterOneWait()
        with mock.patch.object(helper.time, "monotonic", return_value=2), \
                mock.patch.object(helper, "HEV_HEALTH_CHECK_INTERVAL_SECONDS", 0), \
                mock.patch.object(helper, "active_interface", return_value=True), \
                mock.patch.object(helper, "stop_owned_lease") as stop:
            monitor = helper.monitor_managed_process("lease-a", 1000, process, "hev", "ozero0")
            monitor(mock.Mock(), stop_requested)
        stop.assert_not_called()

        process.poll.return_value = 0
        stopping = {"uid": 1000, "phase": "stopping"}
        with mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                mock.patch.object(helper, "read_state", return_value=stopping), \
                mock.patch.object(helper, "write_state") as write_state:
            monitor = helper.monitor_managed_process("lease-a", 1000, process, "byedpi")
            monitor(mock.Mock(), threading.Event())
        write_state.assert_not_called()

    def test_broker_stop_owner_accepts_missing_owner_and_rejects_another_user(self):
        with mock.patch.object(helper, "read_state", return_value=None):
            helper.validate_broker_stop_owner("lease-a", 1000)
        with mock.patch.object(helper, "read_state", return_value={"uid": 1000}):
            helper.validate_broker_stop_owner("lease-a", 1000)
        with mock.patch.object(helper, "read_state", return_value={"uid": 1001}), \
                self.assertRaisesRegex(helper.HelperError, "belongs to another user"):
            helper.validate_broker_stop_owner("lease-a", 1000)


if __name__ == "__main__":
    unittest.main()
