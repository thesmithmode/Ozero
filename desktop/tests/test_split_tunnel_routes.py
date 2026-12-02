import importlib.machinery
import importlib.util
from pathlib import Path
import subprocess
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_split", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class SplitTunnelRouteTest(unittest.TestCase):
    def test_missing_json_route_table_is_treated_as_empty_only_for_exact_kernel_error(self):
        for family, diagnostic, stdout in (
            ("-4", b"Error: ipv4: FIB table does not exist.\nDump terminated\n", b""),
            ("-4", b"Error: ipv4: FIB table does not exist.\nDump terminated\n", b"["),
            ("-4", b"Error: ipv4: FIB table does not exist.\nDump terminated\n", b"[]\n"),
            ("-6", b"Error: ipv6: FIB table does not exist.\nDump terminated\n", b""),
        ):
            with self.subTest(family=family, stdout=stdout), mock.patch.object(
                helper.subprocess,
                "run",
                return_value=subprocess.CompletedProcess([], 2, stdout, diagnostic),
            ):
                routes = helper.query_ip_json(
                    [family, "route", "show", "table", str(helper.ROUTE_TABLE)],
                    allow_missing=True,
                )
                self.assertEqual(routes, [])

        rejected_responses = (
            (2, b"invalid output", b"Error: ipv4: FIB table does not exist.\nDump terminated\n"),
            (2, b"", b"Error: ipv4: FIB table does not exist.\nUnexpected\n"),
            (1, b"", b"Error: ipv4: FIB table does not exist.\nDump terminated\n"),
        )
        for response in rejected_responses:
            with self.subTest(response=response), mock.patch.object(
                helper.subprocess,
                "run",
                return_value=subprocess.CompletedProcess([], *response),
            ):
                with self.assertRaises(helper.HelperError):
                    helper.query_ip_json(
                        ["-4", "route", "show", "table", str(helper.ROUTE_TABLE)],
                        allow_missing=True,
                    )

    def test_missing_json_route_table_is_not_ignored_for_other_ip_queries(self):
        diagnostic = b"Error: ipv4: FIB table does not exist.\nDump terminated\n"
        with mock.patch.object(
            helper.subprocess,
            "run",
            return_value=subprocess.CompletedProcess([], 2, b"", diagnostic),
        ):
            with self.assertRaises(helper.HelperError):
                helper.query_ip_json(["-4", "rule", "show"], allow_missing=True)
            with self.assertRaises(helper.HelperError):
                helper.query_ip_json(
                    ["-4", "route", "show", "table", str(helper.ROUTE_TABLE)],
                    allow_missing=False,
                )

    def test_route_preflight_rejects_earlier_rule_that_can_route_around_tunnel(self):
        rules = [
            {"priority": 0, "src": "all", "table": "local"},
            {"priority": 1000, "src": "all", "table": "main"},
            {"priority": 32766, "src": "all", "table": "main"},
            {"priority": 32767, "src": "all", "table": "default"},
        ]
        with mock.patch.object(helper.os.path, "exists", return_value=True), \
             mock.patch.object(helper, "query_ip_json", side_effect=[[], rules]):
            with self.assertRaisesRegex(
                helper.HelperError,
                "An earlier routing policy rule can bypass the Ozero tunnel",
            ):
                helper.validate_route_network_state("ozero-sbox")

    def test_route_preflight_preserves_standard_local_main_and_default_rules(self):
        standard_rules = [
            {"priority": 0, "src": "all", "table": "local"},
            {"priority": 32766, "src": "all", "table": "main"},
            {"priority": 32767, "src": "all", "table": "default"},
        ]
        with mock.patch.object(helper.os.path, "exists", return_value=True), \
             mock.patch.object(
                helper,
                "query_ip_json",
                side_effect=[[], standard_rules, [], standard_rules],
             ) as query_ip_json:
            helper.validate_route_network_state("ozero-sbox")
        query_ip_json.assert_any_call(
            ["-4", "route", "show", "table", str(helper.ROUTE_TABLE)],
            allow_missing=True,
        )

    def test_route_preflight_rejects_unknown_or_unsupported_earlier_rules(self):
        earlier_rules = (
            {"priority": 1000, "uidrange": "1000-1000", "table": "main"},
            {"priority": 1000, "fwmark": "0x1", "table": "main"},
            {"priority": "unknown", "table": "main"},
            {"priority": 0, "src": "all", "table": "main"},
        )
        for rule in earlier_rules:
            with self.subTest(rule=rule):
                with mock.patch.object(helper.os.path, "exists", return_value=True), \
                     mock.patch.object(helper, "query_ip_json", side_effect=[[], [rule]]):
                    with self.assertRaises(helper.HelperError):
                        helper.validate_route_network_state("ozero-sbox")

    def test_validated_lan_mode_preserves_full_tunnel_safety_for_public_networks(self):
        plan = {
            "version": helper.PLAN_VERSION,
            "mode": "routes",
            "interfaceName": "ozero123456789",
            "addresses": ["10.0.0.2/32"],
            "mtu": 1400,
            "fwmark": helper.FWMARK,
            "tunnelRoutes": list(helper.LAN_PUBLIC_IPV4),
            "bypassRoutes": ["198.51.100.7/32"],
            "bypassLan": True,
        }
        validated = helper.validate_routes_request(plan)
        operations = helper.planned_route_operations(validated)
        bypasses = [
            op["value"] for op in operations
            if op["kind"] == "bypass_rule" and op["value"] != "198.51.100.7/32"
        ]

        self.assertIn("10.0.0.0/8", bypasses)
        self.assertIn("192.168.0.0/16", bypasses)
        self.assertTrue(all(route not in helper.LAN_PUBLIC_IPV4 for route in bypasses))

    def test_lan_mode_rejects_caller_supplied_route_sets(self):
        plan = {
            "version": helper.PLAN_VERSION,
            "mode": "routes",
            "interfaceName": "ozero123456789",
            "addresses": ["10.0.0.2/32"],
            "mtu": 1400,
            "fwmark": helper.FWMARK,
            "tunnelRoutes": ["0.0.0.0/0"],
            "bypassRoutes": ["198.51.100.7/32"],
            "bypassLan": True,
        }
        with self.assertRaises(helper.HelperError):
            helper.validate_routes_request(plan)


if __name__ == "__main__":
    unittest.main()
