import contextlib
import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock
from desktop.tests.helper_source_module import pin_tunnel_link_index


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_start_tgwss_routes", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperStartTgwssUnderlayRoutesTest(unittest.TestCase):
    lease_id = "12345678-1234-1234-8234-123456789abc"
    parent_id = "87654321-4321-4321-8234-cba987654321"
    interface_name = "ozero-warp123"

    def setUp(self):
        pin_tunnel_link_index(self, helper)

    def test_rejects_duplicate_lease_mismatched_parent_and_existing_route_lease(self):
        with mock.patch.object(helper.os.path, "lexists", return_value=True):
            with self.assertRaisesRegex(helper.HelperError, "lease with this ID already exists"):
                helper.start_tgwss_underlay_routes(self.lease_id, 1000, self.parent_id, self.interface_name)

        with self.preflight() as patches:
            patches.parent.return_value = {"uuid": "other", "interfaceName": self.interface_name}
            with self.assertRaisesRegex(helper.HelperError, "does not match its active egress target"):
                helper.start_tgwss_underlay_routes(self.lease_id, 1000, self.parent_id, self.interface_name)

        with self.preflight() as patches:
            patches.states.return_value = ["active"]
            patches.read_state.return_value = {
                "mode": "tgwss-warp-egress",
                "uid": 1000,
            }
            with self.assertRaisesRegex(helper.HelperError, "route lease is already active"):
                helper.start_tgwss_underlay_routes(self.lease_id, 1000, self.parent_id, self.interface_name)
        patches.validate_network.assert_not_called()

    def test_rejects_missing_and_partial_routed_families_before_writing_routes(self):
        for full, ipv6, families, expected in (
            (False, False, None, "IPv4"), (True, False, [6], "IPv4"),
            (True, True, [4], "IPv6"), (True, True, [4, 6], None),
            (False, False, [4], None), (True, False, [4], None),
        ):
            with self.subTest(full=full, ipv6=ipv6, families=families), self.preflight() as patches:
                parent = {"uuid": self.parent_id, "interfaceName": self.interface_name, "linkIndex": 42}
                if families is not None:
                    parent["egressFamilies"] = families
                patches.parent.return_value = parent
                if expected is not None:
                    with self.assertRaisesRegex(helper.HelperError, "full " + expected + " peer route"):
                        helper.start_tgwss_underlay_routes(self.lease_id, 1000, self.parent_id, self.interface_name,
                                                          full, ipv6)
                    patches.validate_network.assert_not_called()
                    patches.write_state.assert_not_called()
                    patches.add_route.assert_not_called()
                else:
                    state = helper.start_tgwss_underlay_routes(self.lease_id, 1000, self.parent_id, self.interface_name,
                                                               full, ipv6)
                    self.assertEqual("active", state["phase"])
                    self.assertEqual(full, state.get("fullFallback", False))
                    self.assertEqual(ipv6, state.get("ipv6Enabled", False))

    def test_rejects_replaced_warp_link_before_installing_any_underlay(self):
        for index in (None, 43):
            with self.subTest(index=index), self.preflight() as patches:
                patches.parent.return_value["linkIndex"] = index
                with self.assertRaisesRegex(helper.HelperError, "parent link identity changed"):
                    helper.start_tgwss_underlay_routes(self.lease_id, 1000, self.parent_id, self.interface_name)
                patches.validate_network.assert_not_called()
                patches.write_state.assert_not_called()
                patches.add_route.assert_not_called()

    def test_requires_process_identity_and_journals_each_route_operation(self):
        with self.preflight(ticks=None) as patches:
            with self.assertRaisesRegex(helper.HelperError, "helper process could not be identified"):
                helper.start_tgwss_underlay_routes(self.lease_id, 1000, self.parent_id, self.interface_name)
        patches.write_state.assert_not_called()

        with self.preflight() as patches:
            state = helper.start_tgwss_underlay_routes(
                self.lease_id,
                1000,
                self.parent_id,
                self.interface_name,
            )

        self.assertEqual("active", state["phase"])
        self.assertEqual(self.lease_id, state["uuid"])
        self.assertEqual(self.parent_id, state["parentUuid"])
        self.assertEqual(4242, state["pid"])
        self.assertEqual(25, state["startTicks"])
        self.assertEqual([{"id": 1}, {"id": 2}], state["applied"])
        self.assertEqual(4, patches.write_state.call_count)
        self.assertEqual(2, patches.add_route.call_count)
        self.assertEqual(42, state["linkIndex"])
        self.assertEqual([
            mock.call({"id": index}, {"interfaceName": self.interface_name}, link_index=42)
            for index in (1, 2)
        ], patches.add_route.call_args_list)
        self.assertTrue(patches.write_state.call_args_list[0].kwargs["create"])

    def test_route_failure_rolls_back_and_incomplete_rollback_is_reported(self):
        with self.preflight() as patches:
            patches.add_route.side_effect = helper.HelperError("route rejected")
            with self.assertRaisesRegex(helper.HelperError, "route rejected"):
                helper.start_tgwss_underlay_routes(
                    self.lease_id,
                    1000,
                    self.parent_id,
                    self.interface_name,
                )
        patches.rollback.assert_called_once()

        with self.preflight() as patches:
            patches.add_route.side_effect = helper.HelperError("route rejected")
            patches.rollback.side_effect = helper.HelperError("rollback rejected")
            with self.assertRaisesRegex(helper.HelperError, "cleanup must be retried"):
                helper.start_tgwss_underlay_routes(
                    self.lease_id,
                    1000,
                    self.parent_id,
                    self.interface_name,
                )

    def preflight(self, ticks=25):
        parent = {"uuid": self.parent_id, "interfaceName": self.interface_name,
                  "egressFamilies": [4], "linkIndex": 42}
        stack = _Patches()
        stack.enter_context(mock.patch.object(helper.os.path, "lexists", return_value=False))
        stack.enter_context(mock.patch.object(helper, "state_path", return_value="/run/lease"))
        stack.parent = stack.enter_context(mock.patch.object(helper, "find_active_warp_egress_lease", return_value=parent))
        stack.states = stack.enter_context(mock.patch.object(helper, "lease_files", return_value=[]))
        stack.read_state = stack.enter_context(mock.patch.object(helper, "read_state", return_value=None))
        stack.validate_network = stack.enter_context(mock.patch.object(helper, "validate_tgwss_route_network_state"))
        stack.proc_ticks = stack.enter_context(mock.patch.object(helper, "proc_start_ticks", return_value=ticks))
        stack.enter_context(mock.patch.object(helper.os, "getpid", return_value=4242))
        stack.enter_context(mock.patch.object(helper, "planned_tgwss_route_operations", return_value=[{"id": 1}, {"id": 2}]))
        stack.write_state = stack.enter_context(mock.patch.object(helper, "write_state"))
        stack.add_route = stack.enter_context(mock.patch.object(helper, "add_route_operation"))
        stack.rollback = stack.enter_context(mock.patch.object(helper, "rollback_tgwss_underlay_routes"))
        return stack


class _Patches(contextlib.ExitStack):
    pass


if __name__ == "__main__":
    unittest.main()
