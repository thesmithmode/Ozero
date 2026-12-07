import contextlib
import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_supervise_warp", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperSuperviseWarpTest(unittest.TestCase):
    lease_id = "12345678-1234-1234-8234-123456789abc"

    def test_readiness_and_unexpected_child_exit_marks_the_lease_failed(self):
        process = mock.Mock()
        process.poll.side_effect = [None, 7]
        with self.patches(process) as patches:
            result = helper.supervise_warp(self.lease_id, 1000, process)
        self.assertEqual(7, result)
        self.assertEqual("READY\n", patches.stdout.getvalue())
        patches.mark_failed.assert_called_once_with(self.lease_id, 1000)

        process.poll.side_effect = None
        process.poll.return_value = 0
        with self.patches(process) as patches:
            self.assertEqual(1, helper.supervise_warp(self.lease_id, 1000, process))
            patches.mark_failed.assert_called_once_with(self.lease_id, 1000)

    def test_stop_request_and_control_pipe_eof_stop_the_child(self):
        process = mock.Mock()
        process.poll.return_value = None
        with self.patches(process, stop_requested=True) as patches:
            self.assertEqual(0, helper.supervise_warp(self.lease_id, 1000, process))
        patches.stop.assert_called_once_with(self.lease_id, 1000)
        process.wait.assert_called_once_with(timeout=helper.AWG_STOP_TIMEOUT_SECONDS)

        process.wait.reset_mock()
        with self.patches(process, readable=True, read_data=b"") as patches:
            self.assertEqual(0, helper.supervise_warp(self.lease_id, 1000, process))
        patches.stop.assert_called_once_with(self.lease_id, 1000)
        process.wait.assert_called_once_with(timeout=helper.AWG_STOP_TIMEOUT_SECONDS)

    def test_unexpected_control_data_and_closed_stdout_clean_up_the_child(self):
        process = mock.Mock()
        process.poll.return_value = None
        with self.patches(process, readable=True, read_data=b"unexpected") as patches:
            with self.assertRaisesRegex(helper.HelperError, "control input contains unexpected data"):
                helper.supervise_warp(self.lease_id, 1000, process)
        patches.stop.assert_called_once_with(self.lease_id, 1000)
        process.wait.assert_called_once_with(timeout=helper.AWG_STOP_TIMEOUT_SECONDS)

        with self.patches(process, stdout_error=True) as patches:
            self.assertEqual(1, helper.supervise_warp(self.lease_id, 1000, process))
        patches.stop.assert_called_once_with(self.lease_id, 1000)

    def patches(self, process, stop_requested=False, readable=False, read_data=b"", stdout_error=False):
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
        stack.stop = stack.enter_context(mock.patch.object(helper, "stop_current_warp"))
        stack.mark_failed = stack.enter_context(mock.patch.object(helper, "mark_warp_failed"))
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


if __name__ == "__main__":
    unittest.main()
