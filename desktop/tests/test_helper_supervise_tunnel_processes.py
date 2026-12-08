import contextlib
import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_supervise", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperSuperviseTunnelProcessesTest(unittest.TestCase):
    lease_id = "12345678-1234-1234-8234-123456789abc"

    def test_bydpi_readiness_then_exit_marks_lease_failed(self):
        process = mock.Mock(pid=4242)
        process.poll.side_effect = [None, 7]
        state = self.state("byedpi", process)
        with self.patches("byedpi", process, state) as patches:
            result = helper.supervise_bydpi(self.lease_id, 1000, 1000, process, 25)

        self.assertEqual(7, result)
        self.assertEqual("active", patches.write_state.call_args.args[0]["phase"])
        patches.mark_failed.assert_called_once_with(self.lease_id, 1000)
        self.assertIn("READY 4242\n", patches.stdout.getvalue())

    def test_bydpi_stop_pipe_eof_and_unexpected_input_paths(self):
        process = mock.Mock(pid=4242)
        state = self.state("byedpi", process)
        with self.patches("byedpi", process, state, stop_requested=True) as patches:
            self.assertEqual(0, helper.supervise_bydpi(self.lease_id, 1000, 1000, process, 25))
            patches.stop.assert_called_once()

        process.poll.side_effect = [None]
        with self.patches("byedpi", process, state, readable=True, read_data=b"") as patches:
            self.assertEqual(0, helper.supervise_bydpi(self.lease_id, 1000, 1000, process, 25))
            patches.stop.assert_called_once()

        process.poll.side_effect = [None]
        with self.patches("byedpi", process, state, readable=True, read_data=b"unexpected") as patches:
            with self.assertRaisesRegex(helper.HelperError, "control input contains unexpected data"):
                helper.supervise_bydpi(self.lease_id, 1000, 1000, process, 25)
            patches.stop.assert_called_once()

    def test_bydpi_rejects_dead_child_bad_identity_and_ready_output_failure(self):
        process = mock.Mock(pid=4242)
        state = self.state("byedpi", process)
        process.poll.return_value = 0
        with self.patches("byedpi", process, state) as patches:
            self.assertEqual(1, helper.supervise_bydpi(self.lease_id, 1000, 1000, process, 25))
            patches.stop.assert_called_once()

        process.poll.return_value = None
        with self.patches("byedpi", process, None) as patches:
            self.assertEqual(1, helper.supervise_bydpi(self.lease_id, 1000, 1000, process, 25))
            patches.stop.assert_called_once()

        with self.patches("byedpi", process, state, stdout_error=True) as patches:
            self.assertEqual(1, helper.supervise_bydpi(self.lease_id, 1000, 1000, process, 25))
            patches.stop.assert_called_once()

    def test_bydpi_privilege_error_and_readiness_timeout_trigger_cleanup(self):
        process = mock.Mock(pid=4242)
        process.poll.return_value = None
        state = self.state("byedpi", process)
        failure = helper.HelperError("identity verification failed")
        with self.patches("byedpi", process, state, identity_error=failure) as patches:
            with self.assertRaisesRegex(helper.HelperError, "identity verification failed"):
                helper.supervise_bydpi(self.lease_id, 1000, 1000, process, 25)
            patches.cleanup.assert_called_once()

        with self.patches(
            "byedpi",
            process,
            state,
            identity_verified=False,
            monotonic_values=[0, helper.HEV_STARTUP_TIMEOUT_SECONDS + 1],
        ) as patches:
            with self.assertRaisesRegex(helper.HelperError, "did not become ready"):
                helper.supervise_bydpi(self.lease_id, 1000, 1000, process, 25)
            patches.cleanup.assert_called_once()

    def test_bydpi_stops_after_readiness_on_shutdown_or_control_eof(self):
        process = mock.Mock(pid=4242)
        process.poll.side_effect = [None]
        state = self.state("byedpi", process)
        with self.patches("byedpi", process, state) as patches, \
                mock.patch.object(helper, "STOP_REQUESTED", _StopFlag([False, True])):
            self.assertEqual(0, helper.supervise_bydpi(self.lease_id, 1000, 1000, process, 25))
            patches.stop.assert_called_once()

        process.poll.side_effect = [None, None]
        with self.patches("byedpi", process, state) as patches:
            helper.select.select.side_effect = [([], [], []), ([0], [], [])]
            helper.os.read.return_value = b""
            self.assertEqual(0, helper.supervise_bydpi(self.lease_id, 1000, 1000, process, 25))
            patches.stop.assert_called_once()

    def test_bydpi_rejects_control_data_after_readiness(self):
        process = mock.Mock(pid=4242)
        process.poll.side_effect = [None, None]
        state = self.state("byedpi", process)
        with self.patches("byedpi", process, state) as patches:
            helper.select.select.side_effect = [([], [], []), ([0], [], [])]
            helper.os.read.return_value = b"unexpected"
            with self.assertRaisesRegex(helper.HelperError, "control input contains unexpected data"):
                helper.supervise_bydpi(self.lease_id, 1000, 1000, process, 25)
            patches.stop.assert_called_once()

    def test_hev_readiness_then_health_check_failure_marks_lease_failed(self):
        process = mock.Mock(pid=4242)
        process.poll.side_effect = [None, None]
        state = self.state("hev", process)
        with self.patches(
            "hev",
            process,
            state,
            monotonic_values=[0, 0, helper.HEV_HEALTH_CHECK_INTERVAL_SECONDS + 1],
            interface_values=[True, False],
        ) as patches:
            result = helper.supervise_hev(
                self.lease_id, 1000, 1000, process, 25, "ozero-hev123",
            )

        self.assertEqual(1, result)
        self.assertEqual("active", patches.write_state.call_args.args[0]["phase"])
        patches.mark_failed.assert_called_once_with(self.lease_id, 1000)
        self.assertEqual("READY\n", patches.stdout.getvalue())

    def test_hev_stop_pipe_eof_and_unexpected_input_paths(self):
        process = mock.Mock(pid=4242)
        state = self.state("hev", process)
        with self.patches("hev", process, state, stop_requested=True) as patches:
            self.assertEqual(
                0,
                helper.supervise_hev(self.lease_id, 1000, 1000, process, 25, "ozero-hev123"),
            )
            patches.stop.assert_called_once()

        process.poll.side_effect = [None]
        with self.patches("hev", process, state, readable=True, read_data=b"") as patches:
            self.assertEqual(
                0,
                helper.supervise_hev(self.lease_id, 1000, 1000, process, 25, "ozero-hev123"),
            )
            patches.stop.assert_called_once()

        process.poll.side_effect = [None]
        with self.patches("hev", process, state, readable=True, read_data=b"unexpected") as patches:
            with self.assertRaisesRegex(helper.HelperError, "control input contains unexpected data"):
                helper.supervise_hev(self.lease_id, 1000, 1000, process, 25, "ozero-hev123")
            patches.stop.assert_called_once()

    def test_hev_startup_exit_identity_failure_and_timeout(self):
        process = mock.Mock(pid=4242)
        state = self.state("hev", process)
        process.poll.return_value = 0
        with self.patches("hev", process, state) as patches:
            self.assertEqual(
                1,
                helper.supervise_hev(self.lease_id, 1000, 1000, process, 25, "ozero-hev123"),
            )
            patches.stop.assert_called_once()

        process.poll.return_value = None
        with self.patches("hev", process, None) as patches:
            self.assertEqual(
                1,
                helper.supervise_hev(self.lease_id, 1000, 1000, process, 25, "ozero-hev123"),
            )
            patches.stop.assert_called_once()

        failure = helper.HelperError("HEV privileges failed")
        with self.patches("hev", process, state, identity_error=failure) as patches:
            with self.assertRaisesRegex(helper.HelperError, "HEV privileges failed"):
                helper.supervise_hev(self.lease_id, 1000, 1000, process, 25, "ozero-hev123")
            patches.cleanup.assert_called_once()

        with self.patches(
            "hev",
            process,
            state,
            interface_values=[False],
            monotonic_values=[0, helper.HEV_STARTUP_TIMEOUT_SECONDS + 1],
        ) as patches:
            with self.assertRaisesRegex(helper.HelperError, "interface did not become ready"):
                helper.supervise_hev(self.lease_id, 1000, 1000, process, 25, "ozero-hev123")
            patches.cleanup.assert_called_once()

    def state(self, mode, process):
        return {
            "mode": mode,
            "uid": 1000,
            "pid": process.pid,
            "startTicks": 25,
            "phase": "starting",
        }

    def patches(
        self,
        mode,
        process,
        state,
        stop_requested=False,
        readable=False,
        read_data=b"",
        identity_verified=True,
        identity_error=None,
        stdout_error=False,
        monotonic_values=None,
        interface_values=None,
    ):
        stack = _Patches()
        stack.enter_context(mock.patch.object(helper, "STOP_REQUESTED", stop_requested))
        stack.enter_context(mock.patch.object(helper.signal, "signal"))
        stack.enter_context(mock.patch.object(helper.sys.stdin, "fileno", return_value=0))
        stack.stdout = _Stdout()
        if stdout_error:
            stack.stdout.write = mock.Mock(side_effect=OSError("pipe closed"))
        stack.enter_context(mock.patch.object(helper.sys, "stdout", stack.stdout))
        stack.enter_context(
            mock.patch.object(helper.select, "select", return_value=([0], [], []) if readable else ([], [], []))
        )
        stack.enter_context(mock.patch.object(helper.os, "read", return_value=read_data))
        stack.enter_context(mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()))
        stack.enter_context(mock.patch.object(helper, "read_state", return_value=state))
        stack.write_state = stack.enter_context(mock.patch.object(helper, "write_state"))
        stop_name = "stop_current_bydpi" if mode == "byedpi" else "stop_current_hev"
        stack.stop = stack.enter_context(mock.patch.object(helper, stop_name))
        mark_name = "mark_bydpi_failed" if mode == "byedpi" else "mark_hev_failed"
        stack.mark_failed = stack.enter_context(mock.patch.object(helper, mark_name))
        stack.cleanup = stack.enter_context(mock.patch.object(helper, "cleanup_started_tunnel_after_failure"))
        privilege_name = "verify_bydpi_process_privileges" if mode == "byedpi" else "verify_hev_process_privileges"
        stack.enter_context(
            mock.patch.object(
                helper,
                privilege_name,
                side_effect=identity_error or (lambda *_args: identity_verified),
            )
        )
        if mode == "hev":
            values = interface_values or [True]
            stack.enter_context(mock.patch.object(helper, "active_interface", side_effect=values))
        if monotonic_values is None:
            stack.enter_context(mock.patch.object(helper.time, "monotonic", return_value=0))
        else:
            stack.enter_context(mock.patch.object(helper.time, "monotonic", side_effect=monotonic_values))
        return stack


class _Stdout:
    def __init__(self):
        self.value = ""

    def write(self, value):
        self.value += value
        return len(value)

    def flush(self):
        return None

    def getvalue(self):
        return self.value


class _Patches(contextlib.ExitStack):
    pass


class _StopFlag:
    def __init__(self, values):
        self.values = iter(values)

    def __bool__(self):
        return next(self.values)


if __name__ == "__main__":
    unittest.main()
