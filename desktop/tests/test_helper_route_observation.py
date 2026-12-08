import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_route_observation", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


UUID = "12345678-1234-4234-8234-123456789abc"


class HelperRouteObservationTest(unittest.TestCase):
    def test_fakeip_overlap_ignores_owned_and_unrelated_links_and_reports_foreign_tunnel(self):
        addresses = [
            None,
            {"ifname": "ozero0", "addr_info": [{"family": "inet", "local": "198.18.0.1"}]},
            {"ifname": "eth0", "addr_info": "invalid"},
            {"ifname": "tun0", "addr_info": [None, {"family": "inet6", "local": "198.18.0.1"}]},
            {"ifname": "tun1", "addr_info": [{"family": "inet", "local": "bad"}]},
            {"ifname": "tun2", "addr_info": [{"family": "inet", "local": "203.0.113.1"}]},
            {"ifname": "tun3", "addr_info": [{"family": "inet", "local": "198.18.4.1"}]},
        ]
        with mock.patch.object(helper, "query_ip_json", return_value=addresses), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=None) as describe:
            self.assertIsNone(helper.describe_fakeip_address_conflict("ozero0"))
        describe.assert_called_once_with("FakeIP", "tun3")

        conflict = ("main", "tun3", "wireguard")
        with mock.patch.object(helper, "query_ip_json", return_value=[
            {"ifname": "tun3", "addr_info": [{"family": "inet", "local": "198.19.0.1"}]},
        ]), mock.patch.object(helper, "describe_tunnel_device", return_value=conflict):
            self.assertEqual(conflict, helper.describe_fakeip_address_conflict("ozero0"))

        with mock.patch.object(helper, "query_ip_json", return_value=None), \
                self.assertRaisesRegex(helper.HelperError, "Interface addresses could not be inspected"):
            helper.describe_fakeip_address_conflict("ozero0")

    def test_main_route_conflict_ignores_current_device_and_requires_a_known_tunnel(self):
        routes = [
            None,
            {"dev": "ozero0", "dst": "default"},
            {"dev": "eth0", "dst": "192.0.2.0/24"},
            {"dev": "tun0", "dst": "default"},
        ]
        conflict = ("main", "tun0", "owner")
        with mock.patch.object(helper, "route_matches_competing_tunnel_destination", side_effect=[False, True]), \
                mock.patch.object(helper, "describe_tunnel_route", return_value=conflict):
            self.assertEqual(conflict, helper.describe_main_route_conflict(routes, 4, "ozero0"))

        with mock.patch.object(helper, "route_matches_competing_tunnel_destination", return_value=True), \
                mock.patch.object(helper, "describe_tunnel_route", return_value=None):
            self.assertIsNone(helper.describe_main_route_conflict([{"dev": "tun0", "dst": "default"}], 4, "ozero0"))

    def test_active_interface_requires_an_up_tun_and_fails_closed(self):
        valid = [{"linkinfo": {"info_kind": "tun"}, "flags": ["UP", "LOWER_UP"]}]
        with mock.patch.object(helper, "query_ip_json", return_value=valid):
            self.assertTrue(helper.active_interface("ozero0"))

        for entries in (
            None,
            [],
            [{"linkinfo": {"info_kind": "tun"}, "flags": []}],
            [{"linkinfo": {"info_kind": "ether"}, "flags": ["UP"]}],
            [{"linkinfo": None, "flags": ["UP"]}],
            [{"linkinfo": {"info_kind": "tun"}, "flags": "UP"}],
            [{"linkinfo": {"info_kind": "tun"}, "flags": ["UP"]}, {"linkinfo": {}, "flags": []}],
        ):
            with self.subTest(entries=entries), mock.patch.object(helper, "query_ip_json", return_value=entries):
                self.assertFalse(helper.active_interface("ozero0"))
        with mock.patch.object(helper, "query_ip_json", side_effect=helper.HelperError("ip failed")):
            self.assertFalse(helper.active_interface("ozero0"))

    def assert_active_lease(self, function, mode, interface_name, extra=None):
        state = {"uuid": UUID, "uid": 1000, "mode": mode, "phase": "active", "interfaceName": interface_name}
        state.update(extra or {})
        with mock.patch.object(helper, "lease_files", return_value=[UUID]), \
                mock.patch.object(helper, "read_state", return_value=state), \
                mock.patch.object(helper, "active_interface", return_value=True):
            self.assertEqual(state, function(1000, interface_name) if mode != "warp" else function(1000))

    def test_active_lease_finders_require_exactly_one_matching_user_interface_lease(self):
        self.assert_active_lease(helper.find_active_hev_lease, "hev", "ozero0")
        self.assert_active_lease(helper.find_active_fptn_tun_lease, "fptn-tun", "ozero-fptn")
        self.assert_active_lease(helper.find_active_urnetwork_tun_lease, "urnetwork-tun", "ozero-urnet")
        self.assert_active_lease(helper.find_active_singbox_tun_lease, "singbox-tun", "ozero-sbox")
        self.assert_active_lease(
            helper.find_active_warp_egress_lease, "warp", "awg0", {"plan": {"egressOnly": True}},
        )

        for function, state in (
            (helper.find_active_hev_lease, {"uuid": UUID, "uid": 1000, "mode": "hev", "phase": "starting", "interfaceName": "ozero0"}),
            (helper.find_active_fptn_tun_lease, {"uuid": UUID, "uid": 1001, "mode": "fptn-tun", "phase": "active", "interfaceName": "ozero-fptn"}),
            (helper.find_active_urnetwork_tun_lease, None),
            (helper.find_active_singbox_tun_lease, {"uuid": UUID, "uid": 1000, "mode": "singbox-tun", "phase": "active", "interfaceName": "wrong"}),
        ):
            with self.subTest(function=function.__name__), \
                    mock.patch.object(helper, "lease_files", return_value=[UUID]), \
                    mock.patch.object(helper, "read_state", return_value=state), \
                    self.assertRaises(helper.HelperError):
                function(1000, "ozero0")

        with mock.patch.object(helper, "lease_files", return_value=[UUID, UUID]), \
                mock.patch.object(helper, "read_state", return_value={
                    "uuid": UUID, "uid": 1000, "mode": "hev", "phase": "active", "interfaceName": "ozero0",
                }), self.assertRaises(helper.HelperError):
            helper.find_active_hev_lease(1000, "ozero0")

        with mock.patch.object(helper, "lease_files", return_value=[UUID]), \
                mock.patch.object(helper, "read_state", return_value={
                    "uid": 1000, "mode": "warp", "phase": "active", "plan": {"egressOnly": True},
                    "interfaceName": "awg0",
                }), mock.patch.object(helper, "active_interface", return_value=False), \
                self.assertRaises(helper.HelperError):
            helper.find_active_warp_egress_lease(1000)

    def test_singbox_parent_lease_allows_only_one_active_egress_target(self):
        with mock.patch.object(helper, "lease_files", return_value=[]):
            self.assertIsNone(helper.validate_singbox_parent_lease(None, 1000))
            with self.assertRaises(helper.HelperError):
                helper.validate_singbox_parent_lease(UUID, 1000)

        warp = {"uuid": UUID, "uid": 1000, "phase": "active", "mode": "warp", "plan": {"egressOnly": True}}
        with mock.patch.object(helper, "lease_files", return_value=[UUID]), \
                mock.patch.object(helper, "read_state", return_value=warp):
            self.assertEqual(UUID, helper.validate_singbox_parent_lease(UUID, 1000))

        for parent in (
            {"uuid": UUID, "uid": 1001, "phase": "active", "mode": "fptn-tun"},
            {"uuid": UUID, "uid": 1000, "phase": "starting", "mode": "urnetwork-tun"},
            {"uuid": UUID, "uid": 1000, "phase": "active", "mode": "routes"},
            {"uuid": UUID, "uid": 1000, "phase": "active", "mode": "warp", "plan": {"egressOnly": False}},
        ):
            with self.subTest(parent=parent), \
                    mock.patch.object(helper, "lease_files", return_value=[UUID]), \
                    mock.patch.object(helper, "read_state", return_value=parent), \
                    self.assertRaises(helper.HelperError):
                helper.validate_singbox_parent_lease(UUID, 1000)

        fptn = {"uuid": UUID, "uid": 1000, "phase": "active", "mode": "fptn-tun"}
        child = {"uuid": "12345678-1234-4234-8234-123456789abd", "mode": "tgwss-warp-egress",
                 "uid": 1000, "parentUuid": UUID}
        with mock.patch.object(helper, "lease_files", return_value=[UUID, child["uuid"]]), \
                mock.patch.object(helper, "read_state", side_effect=[fptn, child]):
            self.assertEqual(UUID, helper.validate_singbox_parent_lease(UUID, 1000))

        for extra in (
            {"uuid": "other", "mode": "routes", "tunnelUuid": UUID},
            {"uuid": "other", "mode": "hev", "uid": 1000},
        ):
            with self.subTest(extra=extra), \
                    mock.patch.object(helper, "lease_files", return_value=[UUID, "other"]), \
                    mock.patch.object(helper, "read_state", side_effect=[fptn, extra]), \
                    self.assertRaises(helper.HelperError):
                helper.validate_singbox_parent_lease(UUID, 1000)


if __name__ == "__main__":
    unittest.main()
