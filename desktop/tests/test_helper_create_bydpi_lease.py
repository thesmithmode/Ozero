import importlib.machinery
import importlib.util
import contextlib
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_create_bydpi", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperCreateByeDpiLeaseTest(unittest.TestCase):
    lease_id = "12345678-1234-1234-8234-123456789abc"

    def test_creates_owner_bound_process_and_persists_identity(self):
        process = mock.Mock(pid=4242)
        states = []
        with self.start_patches(process, states):
            started = helper.create_bydpi_lease(self.lease_id, 1000, 1000, request())

        self.assertEqual((process, 25), started)
        self.assertEqual("starting", states[0]["phase"])
        self.assertEqual((4242, 25), (states[-1]["pid"], states[-1]["startTicks"]))
        self.assertTrue(states[0]["create"])

    def test_rejects_duplicate_lease_and_active_same_user_port(self):
        with mock.patch.object(helper.os.path, "lexists", return_value=True):
            with self.assertRaisesRegex(helper.HelperError, "lease with this ID already exists"):
                helper.create_bydpi_lease(self.lease_id, 1000, 1000, request())

        existing = {
            "mode": "byedpi",
            "uid": 1000,
            "listenPort": 1080,
            "phase": "active",
        }
        with mock.patch.object(helper.os.path, "lexists", return_value=False), \
                mock.patch.object(helper, "lease_files", return_value=["other"]), \
                mock.patch.object(helper, "read_state", return_value=existing):
            with self.assertRaisesRegex(helper.ByeDpiPortUnavailable, "already in use"):
                helper.create_bydpi_lease(self.lease_id, 1000, 1000, request())

    def test_stopping_or_foreign_lease_does_not_block_same_port(self):
        process = mock.Mock(pid=4242)
        existing_states = (
            {"mode": "byedpi", "uid": 1000, "listenPort": 1080, "phase": "stopping"},
            {"mode": "byedpi", "uid": 1001, "listenPort": 1080, "phase": "active"},
            {"mode": "hev", "uid": 1000, "listenPort": 1080, "phase": "active"},
        )
        for state in existing_states:
            with self.subTest(state=state), self.start_patches(process, []) as patches:
                patches.read_state.return_value = state
                self.assertEqual(
                    (process, 25),
                    helper.create_bydpi_lease(self.lease_id, 1000, 1000, request()),
                )

    def test_interrupted_or_untrackable_start_removes_lease_and_stops_child(self):
        states = []
        with self.start_patches(mock.Mock(pid=4242), states) as patches:
            patches.stop_requested(True)
            with self.assertRaisesRegex(helper.HelperError, "startup was interrupted"):
                helper.create_bydpi_lease(self.lease_id, 1000, 1000, request())
            patches.remove_state.assert_called_once_with(self.lease_id)

        process = mock.Mock(pid=4343)
        with self.start_patches(process, []) as patches:
            patches.proc_start_ticks.return_value = None
            with self.assertRaisesRegex(helper.HelperError, "could not be tracked"):
                helper.create_bydpi_lease(self.lease_id, 1000, 1000, request())
        patches.terminate.assert_called_once_with(process)
        patches.remove_state.assert_called_once_with(self.lease_id)

    def test_launch_and_state_write_failures_clean_up_child_and_state(self):
        with self.start_patches(mock.Mock(), []) as patches:
            patches.launch.side_effect = OSError("exec failed")
            with self.assertRaisesRegex(helper.HelperError, "runtime could not be started"):
                helper.create_bydpi_lease(self.lease_id, 1000, 1000, request())
            patches.remove_state.assert_called_once_with(self.lease_id)

        process = mock.Mock(pid=4444)
        with self.start_patches(process, [], write_side_effect=[None, helper.HelperError("disk error")]) as patches:
            with self.assertRaisesRegex(helper.HelperError, "disk error"):
                helper.create_bydpi_lease(self.lease_id, 1000, 1000, request())
        patches.terminate.assert_called_once_with(process)
        patches.remove_state.assert_called_once_with(self.lease_id)

    def start_patches(self, process, states, write_side_effect=None):
        stack = _PatchStack()
        stack.enter_context(mock.patch.object(helper.os.path, "lexists", return_value=False))
        stack.enter_context(mock.patch.object(helper, "STOP_REQUESTED", False))
        stack.enter_context(mock.patch.object(helper, "lease_files", return_value=[]))
        stack.read_state = stack.enter_context(mock.patch.object(helper, "read_state", return_value=None))
        stack.remove_state = stack.enter_context(mock.patch.object(helper, "remove_state"))
        stack.terminate = stack.enter_context(mock.patch.object(helper, "terminate_started_process"))
        stack.launch = stack.enter_context(
            mock.patch.object(helper, "launch_parent_bound_process", return_value=process)
        )
        stack.proc_start_ticks = stack.enter_context(mock.patch.object(helper, "proc_start_ticks", return_value=25))
        stack.enter_context(mock.patch.object(
            helper,
            "write_state",
            side_effect=write_side_effect or (lambda state, create=False: states.append({**state, "create": create})),
        ))
        stack.stop_requested = lambda value: stack.enter_context(mock.patch.object(helper, "STOP_REQUESTED", value))
        return stack


class _PatchStack(contextlib.ExitStack):
    pass


def request():
    return {"listenPort": 1080, "arguments": ["--fake-sni", "example.org"]}


if __name__ == "__main__":
    unittest.main()
