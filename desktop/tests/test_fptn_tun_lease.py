import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_fptn", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class FptnTunLeaseTest(unittest.TestCase):
    def test_request_is_limited_to_the_reserved_interface(self):
        request = {
            "version": 1,
            "mode": "fptn-tun",
            "interfaceName": "ozero-fptn",
        }
        self.assertEqual(helper.validate_fptn_tun_request(request), request)

        invalid = dict(request, interfaceName="eth0")
        with self.assertRaises(helper.HelperError):
            helper.validate_fptn_tun_request(invalid)

    def test_external_route_plan_requires_the_reserved_fptn_interface(self):
        plan = {
            "version": 1,
            "mode": "routes",
            "interfaceName": "ozero-fptn",
            "addresses": ["10.0.0.2/32"],
            "mtu": 1420,
            "fwmark": helper.FWMARK,
            "tunnelRoutes": ["0.0.0.0/0", "::/0"],
            "bypassRoutes": ["198.51.100.7/32"],
            "externalTunnel": True,
            "dnsServers": ["1.1.1.1", "8.8.8.8"],
        }
        validated = helper.validate_routes_request(plan)
        self.assertTrue(validated["externalTunnel"])
        self.assertEqual(validated["dnsServers"], ["1.1.1.1", "8.8.8.8"])
        self.assertEqual(
            helper.planned_route_operations(validated)[-1],
            {"kind": "dns", "servers": ["1.1.1.1", "8.8.8.8"]},
        )

        invalid = dict(plan, interfaceName="ozero-other")
        with self.assertRaises(helper.HelperError):
            helper.validate_routes_request(invalid)

    def test_tunnel_dns_is_only_accepted_for_fptn_and_numeric_addresses(self):
        base = {
            "version": 1,
            "mode": "routes",
            "interfaceName": "ozero-hev123",
            "addresses": [],
            "mtu": 1400,
            "fwmark": helper.FWMARK,
            "tunnelRoutes": ["0.0.0.0/1"],
            "bypassRoutes": ["198.51.100.7/32"],
            "dnsServers": ["1.1.1.1"],
        }
        with self.assertRaises(helper.HelperError):
            helper.validate_routes_request(base)

        fptn = dict(base, interfaceName="ozero-fptn", externalTunnel=True)
        with self.assertRaises(helper.HelperError):
            helper.validate_routes_request(dict(fptn, dnsServers=["resolver.example"]))

    def test_start_records_owner_and_creates_user_owned_persistent_tun(self):
        request = helper.validate_fptn_tun_request({
            "version": 1,
            "mode": "fptn-tun",
            "interfaceName": "ozero-fptn",
        })
        with mock.patch.object(helper.os.path, "lexists", side_effect=[False, False]), \
             mock.patch.object(helper, "state_path", return_value="/run/ozero-vpn/fptn.json"), \
             mock.patch.object(helper, "lease_files", return_value=[]), \
             mock.patch.object(helper, "write_state") as write_state, \
             mock.patch.object(helper, "run_ip") as run_ip:
            helper.start_fptn_tun("12345678-1234-4234-8234-123456789abc", 1000, 1000, request)

        run_ip.assert_called_once_with([
            "tuntap", "add", "dev", "ozero-fptn", "mode", "tun", "user", "1000", "group", "1000",
        ])
        self.assertEqual(write_state.call_count, 2)
        self.assertTrue(write_state.call_args_list[0].kwargs["create"])
        self.assertEqual(write_state.call_args_list[1].args[0]["phase"], "active")


if __name__ == "__main__":
    unittest.main()
