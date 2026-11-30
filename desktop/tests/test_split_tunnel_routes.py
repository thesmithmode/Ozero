import importlib.machinery
import importlib.util
from pathlib import Path
import unittest


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_split", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class SplitTunnelRouteTest(unittest.TestCase):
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
