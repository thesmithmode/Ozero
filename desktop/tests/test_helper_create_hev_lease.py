import contextlib
import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_create_hev", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperCreateHevLeaseTest(unittest.TestCase):
    lease_id = "12345678-1234-1234-8234-123456789abc"
    request = {"interfaceName": "ozero-hev123"}

    def test_duplicate_or_already_owned_interface_is_rejected(self):
        with mock.patch.object(helper.os.path, "lexists", return_value=True):
            with self.assertRaisesRegex(helper.HelperError, "lease with this ID already exists"):
                helper.create_hev_lease(self.lease_id, 1000, 1000, self.request)

        existing = {"mode": "hev", "interfaceName": self.request["interfaceName"]}
        with mock.patch.object(helper.os.path, "lexists", return_value=False), \
                mock.patch.object(helper, "validate_tun_device_access"), \
                mock.patch.object(helper, "lease_files", return_value=["another"]), \
                mock.patch.object(helper, "read_state", return_value=existing):
            with self.assertRaisesRegex(helper.HelperError, "interface is already leased"):
                helper.create_hev_lease(self.lease_id, 1000, 1000, self.request)

        with mock.patch.object(helper.os.path, "lexists", side_effect=(False, True)), \
                mock.patch.object(helper, "validate_tun_device_access"), \
                mock.patch.object(helper, "lease_files", return_value=[]):
            with self.assertRaisesRegex(helper.HelperError, "interface already exists"):
                helper.create_hev_lease(self.lease_id, 1000, 1000, self.request)

    def test_startup_interruption_and_configuration_failure_remove_state(self):
        with self.patches() as patches:
            patches.create_config.return_value = "/tmp/heavy.yaml"
            patches.stop_requested(True)
            with self.assertRaisesRegex(helper.HelperError, "startup was interrupted"):
                helper.create_hev_lease(self.lease_id, 1000, 1000, self.request)
            patches.remove_config.assert_called_once_with(self.lease_id, 1000)
            patches.remove_state.assert_called_once_with(self.lease_id)

        with self.patches() as patches:
            patches.create_config.side_effect = helper.HelperError("bad config")
            with self.assertRaisesRegex(helper.HelperError, "bad config"):
                helper.create_hev_lease(self.lease_id, 1000, 1000, self.request)
        patches.remove_config.assert_called_once_with(self.lease_id, 1000)
        patches.remove_state.assert_called_once_with(self.lease_id)

    def test_untrackable_child_is_stopped_and_start_errors_are_sanitized(self):
        process = mock.Mock(pid=4242, stderr=mock.Mock())
        with self.patches(process) as patches:
            patches.proc_start_ticks.return_value = None
            with self.assertRaisesRegex(helper.HelperError, "could not be tracked"):
                helper.create_hev_lease(self.lease_id, 1000, 1000, self.request)
        patches.terminate.assert_called_once_with(process)
        patches.remove_config.assert_called_once_with(self.lease_id, 1000)
        patches.remove_state.assert_called_once_with(self.lease_id)

    def test_successful_start_tracks_and_returns_child_process(self):
        process = mock.Mock(pid=4242, stderr=mock.Mock())
        with self.patches(process) as patches:
            started, start_ticks = helper.create_hev_lease(self.lease_id, 1000, 1000, self.request)
        self.assertIs(process, started)
        self.assertEqual(25, start_ticks)
        patches.launch.assert_called_once()
        patches.remove_config.assert_not_called()
        patches.remove_state.assert_not_called()

        with self.patches() as patches:
            patches.launch.side_effect = OSError("private executable path")
            with self.assertRaisesRegex(helper.HelperError, "pinned HEV runtime could not be started") as raised:
                helper.create_hev_lease(self.lease_id, 1000, 1000, self.request)
        self.assertNotIn("private executable path", str(raised.exception))
        patches.remove_config.assert_called_once_with(self.lease_id, 1000)
        patches.remove_state.assert_called_once_with(self.lease_id)

    def patches(self, process=None):
        stack = contextlib.ExitStack()
        stack.enter_context(mock.patch.object(helper.os.path, "lexists", return_value=False))
        stack.enter_context(mock.patch.object(helper, "validate_tun_device_access"))
        stack.enter_context(mock.patch.object(helper, "lease_files", return_value=[]))
        stack.enter_context(mock.patch.object(helper, "write_state"))
        stack.create_config = stack.enter_context(mock.patch.object(helper, "create_hev_config", return_value="/tmp/hev.yaml"))
        stack.remove_config = stack.enter_context(mock.patch.object(helper, "remove_hev_config"))
        stack.remove_state = stack.enter_context(mock.patch.object(helper, "remove_state"))
        stack.launch = stack.enter_context(
            mock.patch.object(helper, "launch_parent_bound_process", return_value=process)
        )
        stack.proc_start_ticks = stack.enter_context(mock.patch.object(helper, "proc_start_ticks", return_value=25))
        stack.terminate = stack.enter_context(mock.patch.object(helper, "terminate_started_process"))
        stack.enter_context(mock.patch.object(helper, "BoundedProcessStderr"))
        stack.stop_requested = lambda value: stack.enter_context(mock.patch.object(helper, "STOP_REQUESTED", value))
        return stack


if __name__ == "__main__":
    unittest.main()
