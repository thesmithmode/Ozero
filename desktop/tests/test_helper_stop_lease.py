import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_stop_lease", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperStopLeaseTest(unittest.TestCase):
    lease_id = "12345678-1234-1234-8234-123456789abc"

    def test_missing_and_foreign_leases_stop_the_started_child(self):
        process = mock.Mock(pid=4242)
        with mock.patch.object(helper, "read_state", return_value=None), \
                mock.patch.object(helper, "terminate_started_child") as terminate, \
                mock.patch.object(helper, "remove_hev_config") as remove_config:
            helper.stop_lease(self.lease_id, 1000, process, "hev", 25)

        terminate.assert_called_once_with(process, 25)
        remove_config.assert_called_once_with(self.lease_id, 1000)

        with mock.patch.object(helper, "read_state", return_value={"uid": 1001}), \
                mock.patch.object(helper, "terminate_started_child") as terminate:
            with self.assertRaisesRegex(helper.HelperError, "belongs to another user"):
                helper.stop_lease(self.lease_id, 1000, process, "hev", 25)
        terminate.assert_called_once_with(process, 25)

    def test_changed_started_process_identity_is_stopped_and_rejected(self):
        state = {"uid": 1000, "mode": "hev", "pid": 9999, "startTicks": 25}
        process = mock.Mock(pid=4242)
        with mock.patch.object(helper, "read_state", return_value=state), \
                mock.patch.object(helper, "terminate_started_child") as terminate:
            with self.assertRaisesRegex(helper.HelperError, "identity changed"):
                helper.stop_lease(self.lease_id, 1000, process, "hev", 25)
        terminate.assert_called_once_with(process, 25)

    def test_route_and_warp_leases_delegate_cleanup_and_protect_dependencies(self):
        route = {"uid": 1000, "mode": "routes", "tunnelUuid": "tunnel"}
        with mock.patch.object(helper, "read_state", return_value=route), \
                mock.patch.object(helper, "rollback_routes") as rollback, \
                mock.patch.object(helper, "cleanup_failed_hev_for_route") as cleanup_hev:
            helper.stop_lease(self.lease_id, 1000)
        rollback.assert_called_once_with(route)
        cleanup_hev.assert_called_once_with(route, 1000)

        warp = {"uid": 1000, "mode": "warp"}
        dependent = {"mode": "singbox-tun", "parentUuid": self.lease_id}
        with mock.patch.object(helper, "read_state", side_effect=[warp, dependent]), \
                mock.patch.object(helper, "lease_files", return_value=["dependent"]), \
                mock.patch.object(helper, "cleanup_warp_state") as cleanup:
            with self.assertRaisesRegex(helper.HelperError, "policy TUN must be stopped"):
                helper.stop_lease(self.lease_id, 1000)
        cleanup.assert_not_called()

        with mock.patch.object(helper, "read_state", side_effect=[warp, None]), \
                mock.patch.object(helper, "lease_files", return_value=["dependent"]), \
                mock.patch.object(helper, "cleanup_warp_state") as cleanup:
            helper.stop_lease(self.lease_id, 1000)
        cleanup.assert_called_once_with(warp)

    def test_tgwss_warp_egress_transitions_to_stopping(self):
        state = {"uid": 1000, "mode": "tgwss-warp-egress", "phase": "active"}
        with mock.patch.object(helper, "read_state", return_value=state), \
                mock.patch.object(helper, "write_state") as write_state:
            result = helper.stop_lease(self.lease_id, 1000)
        self.assertIs(result, state)
        self.assertEqual("stopping", state["phase"])
        write_state.assert_called_once_with(state)

    def test_tun_leases_reject_dependents_then_remove_the_interface(self):
        state = {"uid": 1000, "mode": "fptn-tun", "interfaceName": "ozero-tun1"}
        route = {
            "uid": 1000,
            "mode": "routes",
            "tunnelUuid": self.lease_id,
            "plan": {"interfaceName": "ozero-tun1"},
        }
        with mock.patch.object(helper, "read_state", side_effect=[state, route]), \
                mock.patch.object(helper, "lease_files", return_value=["route"]), \
                mock.patch.object(helper, "remove_persistent_tun") as remove_tun:
            with self.assertRaisesRegex(helper.HelperError, "Tunnel routes must be removed"):
                helper.stop_lease(self.lease_id, 1000)
        remove_tun.assert_not_called()

        with mock.patch.object(helper, "read_state", side_effect=[state, None]), \
                mock.patch.object(helper, "lease_files", return_value=["route"]), \
                mock.patch.object(helper, "write_state") as write_state, \
                mock.patch.object(helper, "remove_persistent_tun") as remove_tun, \
                mock.patch.object(helper, "remove_state") as remove_state:
            helper.stop_lease(self.lease_id, 1000)
        self.assertEqual("stopping", state["phase"])
        write_state.assert_called_once_with(state)
        remove_tun.assert_called_once_with("ozero-tun1")
        remove_state.assert_called_once_with(self.lease_id)

    def test_bydpi_lease_stops_owned_process_and_removes_state(self):
        state = {"uid": 1000, "mode": "byedpi", "phase": "active", "pid": 4242}
        with mock.patch.object(helper, "read_state", return_value=state), \
                mock.patch.object(helper, "write_state") as write_state, \
                mock.patch.object(helper, "terminate_owned_process") as terminate, \
                mock.patch.object(helper, "remove_state") as remove_state:
            helper.stop_lease(self.lease_id, 1000)
        self.assertEqual("stopping", state["phase"])
        write_state.assert_called_once_with(state)
        terminate.assert_called_once_with(state)
        remove_state.assert_called_once_with(self.lease_id)

    def test_failed_dependent_cleanup_retries_same_stopped_hev_parent_before_removing_journal(self):
        dependent_id = "22345678-1234-4234-8234-123456789abc"
        state = {"uid": 1000, "mode": "hev", "interfaceName": "ozero-hev1", "phase": "active"}
        dependent = {"uid": 1000, "mode": "routes", "tunnelUuid": self.lease_id,
                     "plan": {"interfaceName": "ozero-hev1"}}
        states = {self.lease_id: state, dependent_id: dependent}
        attempts = []
        typed = helper.ResolverInspectionError("controlled resolver cleanup failure")

        def rollback(value):
            self.assertIs(dependent, value)
            attempts.append(value)
            if len(attempts) == 1:
                raise typed
            del states[dependent_id]

        with mock.patch.object(helper, "read_state", side_effect=states.get), \
                mock.patch.object(helper, "lease_files", side_effect=lambda: list(states)), \
                mock.patch.object(helper, "write_state"), \
                mock.patch.object(helper, "terminate_owned_process") as terminate, \
                mock.patch.object(helper, "rollback_routes", side_effect=rollback), \
                mock.patch.object(helper, "remove_hev_config") as remove_config, \
                mock.patch.object(helper, "remove_state", side_effect=states.pop) as removal:
            with self.assertRaisesRegex(helper.HelperError, "dependent route lease could not be fully removed") as failure:
                helper.stop_lease(self.lease_id, 1000)
            self.assertIs(typed, failure.exception.__cause__)
            self.assertEqual("stopping", states[self.lease_id]["phase"])
            self.assertIn(dependent_id, states)
            remove_config.assert_not_called()
            removal.assert_not_called()
            helper.stop_lease(self.lease_id, 1000)
        self.assertEqual(2, len(attempts))
        self.assertEqual(2, terminate.call_count)
        remove_config.assert_called_once_with(self.lease_id, 1000)
        removal.assert_called_once_with(self.lease_id)
        self.assertEqual({}, states)

    def test_hev_cleans_dependent_routes_and_reports_incomplete_cleanup(self):
        state = {"uid": 1000, "mode": "hev", "interfaceName": "ozero-hev1"}
        dependent = {
            "uid": 1000,
            "mode": "routes",
            "tunnelUuid": self.lease_id,
            "plan": {"interfaceName": "ozero-hev1"},
        }
        with mock.patch.object(helper, "read_state", side_effect=[state, dependent]), \
                mock.patch.object(helper, "lease_files", return_value=["dependent"]), \
                mock.patch.object(helper, "write_state"), \
                mock.patch.object(helper, "terminate_owned_process"), \
                mock.patch.object(helper, "rollback_routes") as rollback, \
                mock.patch.object(helper, "remove_hev_config") as remove_config, \
                mock.patch.object(helper, "remove_state") as remove_state:
            helper.stop_lease(self.lease_id, 1000)
        rollback.assert_called_once_with(dependent)
        remove_config.assert_called_once_with(self.lease_id, 1000)
        remove_state.assert_called_once_with(self.lease_id)

        with mock.patch.object(helper, "read_state", return_value=state), \
                mock.patch.object(helper, "lease_files", side_effect=helper.HelperError("state read failed")), \
                mock.patch.object(helper, "write_state"), \
                mock.patch.object(helper, "terminate_owned_process"), \
                mock.patch.object(helper, "remove_hev_config") as remove_config, \
                mock.patch.object(helper, "remove_state") as remove_state:
            with self.assertRaisesRegex(helper.HelperError, "dependent route lease could not be fully removed"):
                helper.stop_lease(self.lease_id, 1000)
            remove_config.assert_not_called()
            remove_state.assert_not_called()


if __name__ == "__main__":
    unittest.main()
