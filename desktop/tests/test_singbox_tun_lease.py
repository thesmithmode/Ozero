import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_singbox", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)

from desktop.tests.helper_source_module import load_helper_with_sources
source_helper = load_helper_with_sources(
    "request_validation.py", module_name="test_singbox_tun_lease_request_source",
)


class SingboxTunLeaseTest(unittest.TestCase):
    helper = helper
    def request(self):
        return {
            "version": 1,
            "mode": "singbox-tun",
            "interfaceName": "ozero-sbox",
            "addresses": ["10.89.0.1/30", "fd89::1/126"],
            "mtu": 1280,
            "parentLeaseId": None,
        }

    def test_request_uses_only_the_reserved_device_identity(self):
        request = self.request()
        self.assertEqual(self.helper.validate_singbox_tun_request(request), request)
        for invalid in (
            dict(request, interfaceName="eth0"),
            dict(request, addresses=["10.89.0.5/30", "fd89::1/126"]),
            dict(request, mtu=1500),
            {"version": 1},
            dict(request, version=True),
            dict(request, mode="routes"),
            dict(request, addresses=["10.89.0.1/30", "10.89.0.1/30"]),
            dict(request, addresses=["bad/24"]),
            dict(request, parentLeaseId="bad"),
        ):
            with self.subTest(invalid=invalid), self.assertRaises(self.helper.HelperError):
                self.helper.validate_singbox_tun_request(invalid)

    def test_ipv4_only_request_is_valid_when_ipv6_is_disabled(self):
        request = self.request()
        request["addresses"] = [self.helper.POLICY_TUN_IPV4_ADDRESSES[0]]
        self.assertEqual(self.helper.validate_singbox_tun_request(request), request)

    def test_routes_require_same_uid_active_singbox_device_lease(self):
        state = {
            "version": self.helper.STATE_VERSION,
            "uuid": "12345678-1234-4234-8234-123456789abc",
            "uid": 1000,
            "mode": "singbox-tun",
            "phase": "active",
            "interfaceName": "ozero-sbox",
            "addresses": ["10.89.0.1/30", "fd89::1/126"],
            "mtu": 1280,
            "parentUuid": None,
        }
        with mock.patch.object(helper, "lease_files", return_value=[state["uuid"]]), \
             mock.patch.object(helper, "read_state", return_value=state):
            self.assertEqual(self.helper.find_active_singbox_tun_lease(1000, "ozero-sbox"), state)
        with mock.patch.object(helper, "lease_files", return_value=[state["uuid"]]), \
             mock.patch.object(helper, "read_state", return_value=dict(state, uid=1001)):
            with self.assertRaises(self.helper.HelperError):
                self.helper.find_active_singbox_tun_lease(1000, "ozero-sbox")

    def test_start_journals_owner_bound_fixed_tun_device(self):
        request = self.helper.validate_singbox_tun_request(self.request())
        with mock.patch.object(self.helper.os.path, "lexists", side_effect=[False, False]), \
             mock.patch.object(helper, "state_path", return_value="/run/ozero-vpn/singbox.json"), \
             mock.patch.object(helper, "lease_files", return_value=[]), \
             mock.patch.object(helper, "write_state") as write_state, \
             mock.patch.object(helper, "run_ip") as run_ip, \
             mock.patch.object(helper, "ensure_singbox_tun_interface"):
            self.helper.start_singbox_tun("12345678-1234-4234-8234-123456789abc", 1000, 1000, request)

        calls = [call.args[0] for call in run_ip.call_args_list]
        self.assertEqual(calls[0], [
            "tuntap", "add", "dev", "ozero-sbox", "mode", "tun", "user", "1000", "group", "1000",
        ])
        self.assertIn(["link", "set", "dev", "ozero-sbox", "alias", "Ozero sing-box 12345678-1234-4234-8234-123456789abc"], calls)
        self.assertIn(["link", "set", "dev", "ozero-sbox", "mtu", "1280"], calls)
        self.assertIn(["address", "add", "10.89.0.1/30", "dev", "ozero-sbox"], calls)
        self.assertIn(["address", "add", "fd89::1/126", "dev", "ozero-sbox"], calls)
        self.assertEqual(write_state.call_count, 2)
        self.assertTrue(write_state.call_args_list[0].kwargs["create"])
        self.assertEqual(write_state.call_args_list[1].args[0]["phase"], "active")

    def test_route_activation_checks_interface_alias_and_lease_parameters(self):
        state = {
            "uuid": "12345678-1234-4234-8234-123456789abc",
            "interfaceName": "ozero-sbox",
            "addresses": ["10.89.0.1/30", "fd89::1/126"],
            "mtu": 1280,
        }
        plan = dict(state, tunnelRoutes=["0.0.0.0/1"], addresses=state["addresses"])
        with mock.patch.object(helper, "ensure_tun_interface") as ensure_tun, \
             mock.patch.object(helper, "query_ip_json", return_value=[{"ifalias": "Ozero sing-box " + state["uuid"]}]):
            self.helper.ensure_singbox_tun_interface(state, plan)
        ensure_tun.assert_called_once_with("ozero-sbox", plan)

        with mock.patch.object(helper, "ensure_tun_interface"), \
             mock.patch.object(helper, "query_ip_json", return_value=[{"ifalias": "unowned"}]):
            with self.assertRaises(self.helper.HelperError):
                self.helper.ensure_singbox_tun_interface(state, plan)

    def test_only_one_same_uid_egress_parent_can_coexist(self):
        target_id = "12345678-1234-4234-8234-123456789abc"
        warp = {
            "uuid": target_id,
            "uid": 1000,
            "mode": "warp",
            "phase": "active",
            "plan": {"egressOnly": True},
        }
        with mock.patch.object(helper, "lease_files", return_value=[target_id]), \
             mock.patch.object(helper, "read_state", return_value=warp):
            self.assertEqual(self.helper.validate_singbox_parent_lease(target_id, 1000), target_id)
            with self.assertRaises(self.helper.HelperError):
                self.helper.validate_singbox_parent_lease(None, 1000)
            with self.assertRaises(self.helper.HelperError):
                self.helper.validate_singbox_parent_lease(target_id, 1001)

        full_tunnel_warp = dict(warp, plan={"egressOnly": False})
        with mock.patch.object(helper, "lease_files", return_value=[target_id]), \
             mock.patch.object(helper, "read_state", return_value=full_tunnel_warp):
            with self.assertRaises(self.helper.HelperError):
                self.helper.validate_singbox_parent_lease(target_id, 1000)

    def test_parent_cannot_stop_before_policy_device_and_route_leases(self):
        parent_id = "12345678-1234-4234-8234-123456789abc"
        policy_id = "12345678-1234-4234-8234-123456789abd"
        parent = {"uuid": parent_id, "uid": 1000, "mode": "fptn-tun", "phase": "active"}
        child = {"uuid": policy_id, "uid": 1000, "mode": "singbox-tun", "parentUuid": parent_id}
        with mock.patch.object(helper, "read_state", side_effect=[parent, child]), \
             mock.patch.object(helper, "lease_files", return_value=[parent_id, policy_id]), \
             mock.patch.object(helper, "state_path", return_value="/run/ozero-vpn/parent.json"):
            with self.assertRaises(self.helper.HelperError):
                self.helper.stop_lease(parent_id, 1000)

    def test_stop_keeps_lease_when_persistent_tun_device_is_still_open(self):
        lease_id = "12345678-1234-4234-8234-123456789abc"
        state = {
            "uuid": lease_id,
            "uid": 1000,
            "mode": "singbox-tun",
            "phase": "active",
            "interfaceName": "ozero-sbox",
        }
        with mock.patch.object(helper, "read_state", return_value=state), \
             mock.patch.object(helper, "lease_files", return_value=[]), \
             mock.patch.object(helper, "write_state") as write_state, \
             mock.patch.object(helper, "run_ip") as run_ip, \
             mock.patch.object(self.helper.os.path, "lexists", return_value=True), \
             mock.patch.object(helper, "remove_state") as remove_state:
            with self.assertRaisesRegex(self.helper.HelperError, "still open"):
                self.helper.stop_lease(lease_id, 1000)

        run_ip.assert_called_once_with(
            ["tuntap", "del", "dev", "ozero-sbox", "mode", "tun"],
            allow_missing=True,
        )
        self.assertEqual(write_state.call_args.args[0]["phase"], "stopping")
        remove_state.assert_not_called()

    def test_start_rollback_keeps_lease_when_created_tun_device_is_still_open(self):
        request = self.helper.validate_singbox_tun_request(self.request())
        failure = self.helper.HelperError("interface setup failed")
        with mock.patch.object(self.helper.os.path, "lexists", side_effect=[False, False, True]), \
             mock.patch.object(helper, "lease_files", return_value=[]), \
             mock.patch.object(helper, "write_state") as write_state, \
             mock.patch.object(helper, "run_ip", side_effect=[b"", failure, b""]) as run_ip, \
             mock.patch.object(helper, "remove_state") as remove_state:
            with self.assertRaisesRegex(self.helper.HelperError, "cleanup must be retried"):
                self.helper.start_singbox_tun("12345678-1234-4234-8234-123456789abc", 1000, 1000, request)

        self.assertEqual(
            [call.args[0] for call in run_ip.call_args_list],
            [
                ["tuntap", "add", "dev", "ozero-sbox", "mode", "tun", "user", "1000", "group", "1000"],
                ["link", "set", "dev", "ozero-sbox", "alias", "Ozero sing-box 12345678-1234-4234-8234-123456789abc"],
                ["tuntap", "del", "dev", "ozero-sbox", "mode", "tun"],
            ],
        )
        self.assertEqual(write_state.call_args.args[0]["phase"], "stopping")
        remove_state.assert_not_called()



class ExtractedSingboxTunLeaseTest(SingboxTunLeaseTest):
    helper = source_helper

    @unittest.skip("runtime behavior is covered against the generated helper")
    def test_routes_require_same_uid_active_singbox_device_lease(self):
        pass

    @unittest.skip("runtime behavior is covered against the generated helper")
    def test_start_journals_owner_bound_fixed_tun_device(self):
        pass

    @unittest.skip("runtime behavior is covered against the generated helper")
    def test_route_activation_checks_interface_alias_and_lease_parameters(self):
        pass

    @unittest.skip("runtime behavior is covered against the generated helper")
    def test_only_one_same_uid_egress_parent_can_coexist(self):
        pass

    @unittest.skip("runtime behavior is covered against the generated helper")
    def test_parent_cannot_stop_before_policy_device_and_route_leases(self):
        pass

    @unittest.skip("runtime behavior is covered against the generated helper")
    def test_stop_keeps_lease_when_persistent_tun_device_is_still_open(self):
        pass

    @unittest.skip("runtime behavior is covered against the generated helper")
    def test_start_rollback_keeps_lease_when_created_tun_device_is_still_open(self):
        pass

if __name__ == "__main__":
    unittest.main()
