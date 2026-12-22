import importlib.machinery
import importlib.util
from pathlib import Path
import subprocess
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_child_recovery", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class ChildLaunchRecoveryTest(unittest.TestCase):
    lease = "12345678-1234-4234-8234-123456789abc"

    def setUp(self):
        def patch(target, name, **options):
            return self.enterContext(mock.patch.object(target, name, **options))

        self.child = mock.Mock(pid=4242)
        self.child.poll.return_value = None
        self.child.wait.side_effect = subprocess.TimeoutExpired("child", 1)
        self.record = None
        self.fail_writes = False
        self.enterContext(mock.patch.dict(helper.FAILED_START_CLEANUPS, clear=True))
        patch(helper.os.path, "lexists", return_value=False)
        patch(helper, "lease_lock")
        patch(helper, "lease_files", return_value=[])
        patch(helper, "validate_tun_device_access")
        patch(helper, "create_hev_config", return_value="/unused")
        patch(helper, "BoundedProcessStderr")
        patch(helper, "attach_engine_log")
        patch(helper, "launch_parent_bound_process", return_value=self.child)
        self.ticks = patch(helper, "proc_start_ticks", return_value=25)
        patch(helper, "write_state", side_effect=self.persist)
        patch(helper, "read_state", side_effect=lambda _: dict(self.record))
        self.remove = patch(helper, "remove_state")
        self.config = patch(helper, "remove_hev_config")
        patch(helper.os, "pidfd_open", return_value=91)
        patch(helper.os, "close")
        self.signal = patch(helper.signal, "pidfd_send_signal")
        self.exited = patch(helper, "wait_pidfd", return_value=False)

    def persist(self, state, create=False):
        if not create and (self.fail_writes or state["phase"] == "starting"):
            raise helper.HelperError("journal full")
        validator = helper.validate_hev_state if state["mode"] == "hev" else helper.validate_bydpi_state
        validator(state, self.lease)
        self.record = dict(state)

    def launch(self, mode, error="did not stop"):
        with self.assertRaisesRegex(helper.HelperError, error):
            if mode == "hev":
                helper.create_hev_lease(self.lease, 1000, 1000, {"interfaceName": "ozero-hev123"})
            else:
                helper.create_bydpi_lease(self.lease, 1000, 1000, {"listenPort": 1080, "arguments": []})
        self.remove.assert_not_called()
        self.config.assert_not_called()
        self.assertEqual((1000, mode, self.child, self.ticks.return_value), helper.FAILED_START_CLEANUPS[self.lease])

    def retry(self):
        helper.stop_session_lease(self.lease, 1000, None)
        self.remove.assert_called_once_with(self.lease)
        self.assertNotIn(self.lease, helper.FAILED_START_CLEANUPS)

    def test_hev_keeps_config_and_identity_until_confirmed_exit(self):
        self.launch("hev")
        self.child.kill.assert_called_once_with()
        self.assertEqual(("failed", 4242, 25), tuple(self.record[k] for k in ("phase", "pid", "startTicks")))
        with self.assertRaisesRegex(helper.HelperError, "did not stop"):
            helper.stop_session_lease(self.lease, 1000, None)
        self.config.assert_not_called()
        self.remove.assert_not_called()
        self.assertIn(self.lease, helper.FAILED_START_CLEANUPS)
        self.exited.return_value = True
        self.retry()
        self.config.assert_called_once_with(self.lease, 1000)

    def test_byedpi_does_not_signal_reused_pid(self):
        self.child.kill.side_effect = OSError("kill failed")
        self.launch("byedpi")
        self.ticks.return_value = 26
        self.retry()
        self.signal.assert_not_called()
        self.config.assert_not_called()

    def test_untracked_child_needs_original_process_or_confirmed_exit(self):
        self.ticks.return_value = None
        self.child.terminate.side_effect = OSError("denied")
        self.launch("hev")
        self.assertEqual("untracked", self.record["phase"])
        for change in ({"pid": None}, {"startTicks": 25}):
            with self.assertRaises(helper.HelperError):
                helper.validate_hev_state({**self.record, **change}, self.lease)
        with self.assertRaisesRegex(helper.HelperError, "identity could not be verified"):
            helper.stop_lease(self.lease, 1000)
        self.signal.assert_not_called()
        self.remove.assert_not_called()
        self.child.terminate.side_effect = None
        self.child.poll.side_effect = [None, None, 0]
        self.child.wait.side_effect = None
        self.retry()

    def test_untracked_byedpi_refuses_foreign_process_and_cleans_exited_child(self):
        self.ticks.return_value = None
        self.launch("byedpi")
        for change in ({"pid": None}, {"startTicks": 25}):
            with self.assertRaises(helper.HelperError):
                helper.validate_bydpi_state({**self.record, **change}, self.lease)
        with self.assertRaisesRegex(helper.HelperError, "identity changed"):
            helper.stop_lease(self.lease, 1000, mock.Mock(pid=4243), "byedpi")
        self.remove.assert_not_called()
        self.exited.return_value = True
        helper.stop_lease(self.lease, 1000)
        self.signal.assert_not_called()
        self.remove.assert_called_once_with(self.lease)

    def test_broker_retries_exact_child_even_if_recovery_write_failed(self):
        self.fail_writes = True
        self.launch("byedpi", "journal full")
        self.assertIsNone(self.record["pid"])
        self.child.poll.return_value = 0
        self.retry()
        self.signal.assert_not_called()

    def test_exit_racing_terminate_is_success(self):
        self.child.terminate.side_effect = ProcessLookupError()
        self.child.poll.side_effect = [None, 0]
        helper.terminate_started_process(self.child)
        self.child.kill.assert_not_called()
