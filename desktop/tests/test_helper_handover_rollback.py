import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
LOADER = importlib.machinery.SourceFileLoader("ozero_handover_rollback", str(PATH))
SPEC = importlib.util.spec_from_loader(LOADER.name, LOADER)
helper = importlib.util.module_from_spec(SPEC)
LOADER.exec_module(helper)


class HandoverRollbackTest(unittest.TestCase):
    def state(self):
        return {
            "uuid": "lease", "phase": "active", "linkIndex": 42, "dnsBackend": "resolved",
            "plan": {"interfaceName": "ozero-sbox"},
            "applied": [{"kind": "tunnel_rule", "family": 6}, {"kind": "dns"}],
        }

    def test_dns_failure_keeps_all_operations_and_never_restores_foreign_vpn(self):
        state = self.state()
        with (
            mock.patch.object(helper, "write_state"),
            mock.patch.object(helper, "revert_warp_dns", side_effect=helper.HelperError("dns failed")),
            mock.patch.object(helper, "run_ip") as route,
            mock.patch.object(helper, "restore_managed_vpns") as restore,
            mock.patch.object(helper, "remove_state") as remove,
        ):
            with self.assertRaisesRegex(helper.HelperError, "dns failed"):
                helper.rollback_routes(state)
            self.assertEqual("stopping", state["phase"])
            self.assertEqual([{"kind": "tunnel_rule", "family": 6}, {"kind": "dns"}], state["applied"])
            route.assert_not_called()
            restore.assert_not_called()
            remove.assert_not_called()

    def test_route_failure_retries_only_remaining_work_before_restoring_vpn(self):
        state = self.state()
        events = []

        def persist(current):
            events.append(("persist", current["phase"], len(current["applied"])))

        def route(arguments, allow_missing):
            self.assertTrue(allow_missing)
            self.assertEqual(["-6", "rule", "del", "lookup", str(helper.ROUTE_TABLE),
                              "priority", str(helper.TUNNEL_PRIORITY)], arguments)
            events.append(("route",))
            if events.count(("route",)) == 1:
                raise helper.HelperError("route failed")

        with (
            mock.patch.object(helper, "write_state", side_effect=persist),
            mock.patch.object(helper, "revert_warp_dns", side_effect=lambda *args: events.append(("dns", args))),
            mock.patch.object(helper, "run_ip", side_effect=route),
            mock.patch.object(helper, "restore_managed_vpns", side_effect=lambda _, **_kwargs: events.append(("restore",))),
            mock.patch.object(helper, "remove_state", side_effect=lambda _: events.append(("remove",))),
        ):
            with self.assertRaisesRegex(helper.HelperError, "route failed"):
                helper.rollback_routes(state)
            self.assertEqual([{"kind": "tunnel_rule", "family": 6}], state["applied"])
            self.assertNotIn(("restore",), events)
            helper.rollback_routes(state)
        self.assertEqual([
            ("persist", "stopping", 2), ("dns", ("ozero-sbox", "resolved", 42, "lease")),
            ("persist", "stopping", 1), ("route",), ("persist", "stopping", 1),
            ("route",), ("persist", "stopping", 0), ("restore",), ("remove",),
        ], events)

    def test_restore_failure_preserves_lease_and_does_not_repeat_network_cleanup(self):
        state = self.state()
        with (
            mock.patch.object(helper, "write_state"),
            mock.patch.object(helper, "revert_warp_dns") as dns,
            mock.patch.object(helper, "run_ip") as route,
            mock.patch.object(helper, "restore_managed_vpns",
                              side_effect=[helper.HelperError("restore failed"), None]) as restore,
            mock.patch.object(helper, "remove_state") as remove,
        ):
            with self.assertRaisesRegex(helper.HelperError, "restore failed"):
                helper.rollback_routes(state)
            self.assertEqual([], state["applied"])
            remove.assert_not_called()
            helper.rollback_routes(state)
            self.assertEqual(2, restore.call_count)
            self.assertEqual([False, False], [call.kwargs["preserve_on_conflict"] for call in restore.call_args_list])
            dns.assert_called_once_with("ozero-sbox", "resolved", 42, "lease")
            route.assert_called_once()
            remove.assert_called_once_with("lease")
