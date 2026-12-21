import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock
from desktop.tests.helper_source_module import pin_systemd_resolved_dns_backend, pin_tunnel_link_index


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_route_ops", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


PLAN = {"interfaceName": "ozero123456789", "bridgeRouteTables": [helper.BRIDGE_TABLE_INDEX_BASE]}
OPERATION_KINDS = (
    "tgwss_guard_route",
    "tgwss_target_route",
    "tgwss_mark_rule",
    "guard_route",
    "tunnel_route",
    "bypass_rule",
    "mark_rule",
    "tunnel_rule",
)


class HelperRouteOperationTest(unittest.TestCase):
    def setUp(self):
        pin_systemd_resolved_dns_backend(self, helper)
        pin_tunnel_link_index(self, helper)

    def test_add_route_operation_maps_each_lease_kind_to_narrow_ip_arguments(self):
        with mock.patch.object(helper, "apply_warp_dns") as apply_dns, \
                mock.patch.object(helper, "run_ip") as run_ip:
            helper.add_route_operation({"kind": "dns", "servers": ["9.9.9.9"]}, PLAN, "resolved", 42, "lease")
            helper.add_route_operation({"kind": "bridge_route_table", "value": helper.BRIDGE_TABLE_INDEX_BASE}, PLAN)
        apply_dns.assert_called_once_with("ozero123456789", ["9.9.9.9"], "resolved", 42, "lease")
        run_ip.assert_not_called()

        with self.assertRaisesRegex(helper.HelperError, "Bridge route table lease is invalid"):
            helper.add_route_operation({"kind": "bridge_route_table", "value": 1}, PLAN)

        for kind in OPERATION_KINDS:
            with self.subTest(kind=kind), mock.patch.object(helper, "run_ip") as run_ip:
                helper.add_route_operation(
                    {"kind": kind, "family": 6, "value": "2001:db8::/32"}, PLAN, "resolved", 42, "lease",
                )
            arguments = run_ip.call_args.args[0]
            self.assertEqual("-6", arguments[0])
            self.assertIn("route" if "route" in kind else "rule", arguments)
            self.assertIn("add", arguments)

        with self.assertRaisesRegex(helper.HelperError, "route lease operation is invalid"):
            helper.add_route_operation({"kind": "unknown", "family": 4}, PLAN)

    def test_remove_route_operation_reverts_owned_dns_and_bridge_table(self):
        operation = {"kind": "dns"}
        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "revert_warp_dns") as revert:
            helper.remove_route_operation(operation, PLAN, "resolved", 42, "lease")
        revert.assert_called_once_with("ozero123456789", "resolved", 42, "lease")

        with mock.patch.object(helper.os.path, "exists", return_value=False), \
                mock.patch.object(helper, "revert_warp_dns") as revert:
            helper.remove_route_operation(operation, PLAN, "resolved", 42, "lease")
        revert.assert_called_once_with("ozero123456789", "resolved", 42, "lease")

        with mock.patch.object(helper, "cleanup_bridge_route_table") as cleanup:
            helper.remove_route_operation(
                {"kind": "bridge_route_table", "value": helper.BRIDGE_TABLE_INDEX_BASE}, PLAN, link_index=42,
            )
        cleanup.assert_called_once_with(helper.BRIDGE_TABLE_INDEX_BASE)
        with self.assertRaisesRegex(helper.HelperError, "Bridge route table lease is invalid"):
            helper.remove_route_operation({"kind": "bridge_route_table", "value": 1}, PLAN)

    def test_remove_route_operation_maps_all_kinds_and_rejects_unknown_operation(self):
        for kind in OPERATION_KINDS:
            with self.subTest(kind=kind), mock.patch.object(helper, "run_ip") as run_ip:
                helper.remove_route_operation(
                    {"kind": kind, "family": 4, "value": "198.51.100.0/24"}, PLAN, "resolved", 42, "lease",
                )
            arguments = run_ip.call_args.args[0]
            self.assertEqual("-4", arguments[0])
            self.assertEqual("del", arguments[2])

        with self.assertRaisesRegex(helper.HelperError, "route lease operation is invalid"):
            helper.remove_route_operation({"kind": "unknown", "family": 4}, PLAN)

    def test_bridge_route_cleanup_arguments_accept_only_owned_route_shapes(self):
        table = helper.BRIDGE_TABLE_INDEX_BASE
        cases = (
            ({"dst": "default", "dev": "ozero123456789", "gateway": "192.0.2.1", "metric": 5}, 4),
            ({"dst": "198.51.100.7/24", "dev": "ozbh0001", "table": str(table)}, 4),
            ({"dst": "default", "type": "blackhole"}, 6),
            ({"dst": "default", "type": "blackhole", "dev": "lo", "metric": 10}, 4),
        )
        for route, family in cases:
            with self.subTest(route=route):
                result = helper.bridge_route_delete_arguments(route, table, family)
                self.assertIsNotNone(result)
                self.assertEqual("-" + str(family), result[0])
                self.assertIn("del", result)

        invalid = (
            None,
            {"dst": "default", "dev": "eth0"},
            {"dst": "default", "dev": "ozero0", "unknown": True},
            {"dst": "default", "dev": "ozero0", "table": 100},
            {"dst": "default", "dev": "ozero0", "gateway": "2001:db8::1"},
            {"dst": "198.51.100.0/24", "dev": "ozero0", "gateway": "192.0.2.1"},
            {"dst": "not-a-network", "dev": "ozero0"},
            {"dst": "default", "type": "blackhole", "gateway": "192.0.2.1"},
            {"dst": "198.51.100.0/24", "type": "blackhole"},
            {"dst": "default", "type": "unreachable", "dev": "ozero0"},
            {"dst": "default", "dev": "ozero0", "metric": True},
        )
        for route in invalid:
            with self.subTest(route=route):
                self.assertIsNone(helper.bridge_route_delete_arguments(route, table, 4))


if __name__ == "__main__":
    unittest.main()
