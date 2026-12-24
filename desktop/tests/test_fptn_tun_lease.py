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

from desktop.tests.helper_source_module import load_helper_with_sources
source_helper = load_helper_with_sources(
    "request_validation.py", module_name="test_fptn_tun_lease_request_source",
)


class FptnTunLeaseTest(unittest.TestCase):
    helper = helper
    def test_request_is_limited_to_the_reserved_interface(self):
        request = {
            "version": 1,
            "mode": "fptn-tun",
            "interfaceName": "ozero-fptn",
        }
        self.assertEqual(self.helper.validate_fptn_tun_request(request), request)

        for invalid in (
            dict(request, interfaceName="eth0"),
            {"version": 1},
            dict(request, version=True),
            dict(request, mode="routes"),
            dict(request, addresses=["192.0.2.2/32"]),
            dict(request, mtu=1400),
        ):
            with self.subTest(invalid=invalid), self.assertRaises(self.helper.HelperError):
                self.helper.validate_fptn_tun_request(invalid)

    def test_external_route_plan_requires_the_reserved_fptn_interface(self):
        plan = {
            "version": 1,
            "mode": "routes",
            "interfaceName": "ozero-fptn",
            "addresses": ["10.0.0.2/32"],
            "mtu": 1420,
            "fwmark": self.helper.FWMARK,
            "tunnelRoutes": ["0.0.0.0/0", "::/0"],
            "bypassRoutes": ["198.51.100.7/32"],
            "externalTunnel": True,
            "dnsServers": ["1.1.1.1", "8.8.8.8"],
        }
        validated = self.helper.validate_routes_request(plan)
        self.assertTrue(validated["externalTunnel"])
        self.assertEqual(validated["dnsServers"], ["1.1.1.1", "8.8.8.8"])
        self.assertEqual(
            self.helper.planned_route_operations(validated)[-1],
            {"kind": "dns", "servers": ["1.1.1.1", "8.8.8.8"]},
        )

        invalid = dict(plan, interfaceName="ozero-other")
        with self.assertRaises(self.helper.HelperError):
            self.helper.validate_routes_request(invalid)

    def test_tunnel_dns_is_only_accepted_for_fptn_and_numeric_addresses(self):
        base = {
            "version": 1,
            "mode": "routes",
            "interfaceName": "ozero-hev123",
            "addresses": [],
            "mtu": 1400,
            "fwmark": self.helper.FWMARK,
            "tunnelRoutes": ["0.0.0.0/1"],
            "bypassRoutes": ["198.51.100.7/32"],
            "dnsServers": ["1.1.1.1"],
        }
        with self.assertRaises(self.helper.HelperError):
            self.helper.validate_routes_request(base)

        fptn = dict(base, interfaceName="ozero-fptn", externalTunnel=True)
        with self.assertRaises(self.helper.HelperError):
            self.helper.validate_routes_request(dict(fptn, dnsServers=["resolver.example"]))

    def test_start_records_owner_and_creates_user_owned_persistent_tun(self):
        request = self.helper.validate_fptn_tun_request({
            "version": 1,
            "mode": "fptn-tun",
            "interfaceName": "ozero-fptn",
        })
        states = []
        with mock.patch.object(self.helper.os.path, "lexists", side_effect=[False, False]), \
             mock.patch.object(helper, "state_path", return_value="/run/ozero-vpn/fptn.json"), \
             mock.patch.object(helper, "lease_files", return_value=[]), \
             mock.patch.object(helper, "write_state", side_effect=lambda state, **_: states.append(dict(state))) as write_state, \
             mock.patch.object(helper, "tunnel_link_index", return_value=42), \
             mock.patch.object(helper, "tunnel_link_matches", return_value=True), \
             mock.patch.object(helper, "query_ip_json", return_value=[]), \
             mock.patch.object(helper, "run_ip") as run_ip:
            self.helper.start_fptn_tun("12345678-1234-4234-8234-123456789abc", 1000, 1000, request)

        self.assertEqual(run_ip.call_args_list, [
            mock.call(["tuntap", "add", "dev", "ozero-fptn", "mode", "tun", "user", "1000", "group", "1000"]),
            mock.call(["link", "set", "dev", "ozero-fptn", "mtu", "1420"]),
            mock.call(["address", "add", "10.0.0.1/32", "dev", "ozero-fptn"]),
            mock.call(["-6", "address", "add", "fd00::1/126", "dev", "ozero-fptn", "nodad"]),
            mock.call(["link", "set", "dev", "ozero-fptn", "up"]),
        ])
        self.assertEqual(write_state.call_count, 3)
        self.assertTrue(write_state.call_args_list[0].kwargs["create"])
        self.assertEqual([("starting", None), ("starting", 42), ("active", 42)],
                         [(state["phase"], state.get("linkIndex")) for state in states])
        self.assertTrue(all(state["nativeIdentityRequired"] for state in states))



class ExtractedFptnTunLeaseTest(FptnTunLeaseTest):
    helper = source_helper

    @unittest.skip("runtime behavior is covered against the generated helper")
    def test_start_records_owner_and_creates_user_owned_persistent_tun(self):
        pass

if __name__ == "__main__":
    unittest.main()
