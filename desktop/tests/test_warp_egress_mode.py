import importlib.machinery
import importlib.util
from pathlib import Path
import unittest


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_warp_egress", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class WarpEgressModeTest(unittest.TestCase):
    def test_egress_plan_does_not_install_policy_routes_or_endpoint_bypasses(self):
        plan = helper.validate_routes_request({
            "version": 1,
            "mode": "routes",
            "interfaceName": "ozero123456789",
            "addresses": [],
            "mtu": 1280,
            "fwmark": helper.FWMARK,
            "tunnelRoutes": [],
            "bypassRoutes": ["198.51.100.8/32"],
            "egressOnly": True,
        }, allow_egress_only=True)

        self.assertEqual(helper.planned_route_operations(plan), [])

    def test_egress_plan_rejects_system_routes_and_dns_ownership(self):
        request = {
            "version": 1,
            "mode": "routes",
            "interfaceName": "ozero123456789",
            "addresses": [],
            "mtu": 1280,
            "fwmark": helper.FWMARK,
            "tunnelRoutes": ["0.0.0.0/1"],
            "bypassRoutes": ["198.51.100.8/32"],
            "egressOnly": True,
        }

        with self.assertRaisesRegex(helper.HelperError, "cannot own tunnel routes"):
            helper.validate_routes_request(request, allow_egress_only=True)

    def test_generic_route_lease_rejects_egress_only_mode(self):
        request = {
            "version": 1,
            "mode": "routes",
            "interfaceName": "ozero123456789",
            "addresses": [],
            "mtu": 1280,
            "fwmark": helper.FWMARK,
            "tunnelRoutes": [],
            "bypassRoutes": ["198.51.100.8/32"],
            "egressOnly": True,
        }

        with self.assertRaisesRegex(helper.HelperError, "Egress-only route plans are not allowed"):
            helper.validate_routes_request(request)

if __name__ == "__main__":
    unittest.main()
