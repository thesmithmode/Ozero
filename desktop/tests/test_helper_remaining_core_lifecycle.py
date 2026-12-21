import contextlib
import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_core_lifecycle", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)

LEASE_ID = "01234567-89ab-cdef-0123-456789abcdef"
UID = 1000


class HelperFailedLeaseMarkerTest(unittest.TestCase):
    def test_failed_markers_ignore_missing_foreign_and_other_mode_leases(self):
        for mark, mode in (
            (helper.mark_hev_failed, "hev"),
            (helper.mark_warp_failed, "warp"),
            (helper.mark_bydpi_failed, "byedpi"),
        ):
            for state in (None, {"mode": "routes", "uid": UID}, {"mode": mode, "uid": UID + 1}):
                with self.subTest(mark=mark.__name__, state=state), \
                        mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                        mock.patch.object(helper, "read_state", return_value=state), \
                        mock.patch.object(helper, "write_state") as write:
                    mark(LEASE_ID, UID)
                write.assert_not_called()

    def test_failed_markers_persist_matching_lease_phase(self):
        for mark, mode in (
            (helper.mark_hev_failed, "hev"),
            (helper.mark_warp_failed, "warp"),
            (helper.mark_bydpi_failed, "byedpi"),
        ):
            state = {"mode": mode, "uid": UID, "phase": "active"}
            with self.subTest(mark=mark.__name__), \
                    mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                    mock.patch.object(helper, "read_state", return_value=state), \
                    mock.patch.object(helper, "write_state") as write:
                mark(LEASE_ID, UID)
            self.assertEqual("failed", state["phase"])
            write.assert_called_once_with(state)


class HelperFailedHevCleanupTest(unittest.TestCase):
    def test_only_matching_failed_hev_is_terminated_and_removed(self):
        route = {"hevUuid": LEASE_ID, "plan": {"interfaceName": "ozero-hev0"}}
        invalid_states = (
            None,
            {"mode": "warp", "phase": "failed", "uid": UID, "interfaceName": "ozero-hev0"},
            {"mode": "hev", "phase": "active", "uid": UID, "interfaceName": "ozero-hev0"},
            {"mode": "hev", "phase": "failed", "uid": UID + 1, "interfaceName": "ozero-hev0"},
            {"mode": "hev", "phase": "failed", "uid": UID, "interfaceName": "ozero-hev1"},
        )
        for state in invalid_states:
            with self.subTest(state=state), \
                    mock.patch.object(helper, "read_state", return_value=state), \
                    mock.patch.object(helper, "terminate_owned_process") as terminate, \
                    mock.patch.object(helper, "remove_hev_config") as remove_config, \
                    mock.patch.object(helper, "remove_state") as remove_state:
                helper.cleanup_failed_hev_for_route(route, UID)
            terminate.assert_not_called()
            remove_config.assert_not_called()
            remove_state.assert_not_called()

        state = {"mode": "hev", "phase": "failed", "uid": UID, "interfaceName": "ozero-hev0"}
        with mock.patch.object(helper, "read_state", return_value=state), \
                mock.patch.object(helper, "terminate_owned_process") as terminate, \
                mock.patch.object(helper, "remove_hev_config") as remove_config, \
                mock.patch.object(helper, "remove_state") as remove_state:
            helper.cleanup_failed_hev_for_route(route, UID)
        terminate.assert_called_once_with(state)
        remove_config.assert_called_once_with(LEASE_ID, UID)
        remove_state.assert_called_once_with(LEASE_ID)


class HelperStateRemovalTest(unittest.TestCase):
    def test_remove_state_syncs_success_and_tolerates_missing_state(self):
        with mock.patch.object(helper, "state_path", return_value="/run/lease.json"), \
                mock.patch.object(helper.os, "unlink") as unlink, \
                mock.patch.object(helper, "fsync_state_directory") as sync:
            helper.remove_state(LEASE_ID)
        unlink.assert_called_once_with("/run/lease.json")
        sync.assert_called_once_with()

        with mock.patch.object(helper, "state_path", return_value="/run/missing.json"), \
                mock.patch.object(helper.os, "unlink", side_effect=FileNotFoundError), \
                mock.patch.object(helper, "fsync_state_directory") as sync:
            helper.remove_state(LEASE_ID)
        sync.assert_not_called()

    def test_remove_state_reports_unlink_and_directory_sync_failures(self):
        for unlink_error, sync_error in ((PermissionError, None), (None, OSError)):
            with self.subTest(unlink_error=unlink_error, sync_error=sync_error), \
                    mock.patch.object(helper, "state_path", return_value="/run/lease.json"), \
                    mock.patch.object(helper.os, "unlink", side_effect=unlink_error or None), \
                    mock.patch.object(helper, "fsync_state_directory", side_effect=sync_error or None), \
                    self.assertRaisesRegex(helper.HelperError, "could not be removed"):
                helper.remove_state(LEASE_ID)


class HelperWarpRouteRollbackTest(unittest.TestCase):
    def test_route_rollback_removes_operations_in_reverse_order_and_persists_each_step(self):
        operations = [{"kind": "route", "dst": "192.0.2.0/24"}, {"kind": "rule", "priority": 12}]
        state = {"uuid": LEASE_ID, "linkIndex": 42, "phase": "active",
                 "applied": list(operations), "plan": {"interfaceName": "ozero0"}}
        removed = []
        with mock.patch.object(helper, "write_state") as write, \
                mock.patch.object(helper, "remove_route_operation") as remove:
            remove.side_effect = lambda operation, _plan, _backend, _index, _owner: removed.append(operation)
            helper.rollback_warp_routes(state)
        self.assertEqual(remove.call_args_list, [
            mock.call(operation, {"interfaceName": "ozero0"}, None, 42, LEASE_ID)
            for operation in reversed(operations)
        ])
        self.assertEqual(list(reversed(operations)), removed)
        self.assertEqual([], state["applied"])
        self.assertEqual(3, write.call_count)


if __name__ == "__main__":
    unittest.main()
