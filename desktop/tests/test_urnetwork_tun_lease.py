import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_urnetwork", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)

from desktop.tests.helper_source_module import load_helper_with_sources
source_helper = load_helper_with_sources(
    "request_validation.py", module_name="test_urnetwork_tun_lease_request_source",
)


class UrnetworkTunLeaseTest(unittest.TestCase):
    helper = helper
    def test_request_is_limited_to_the_owned_interface_and_numeric_addresses(self):
        request = {
            "version": 1,
            "mode": "urnetwork-tun",
            "interfaceName": "ozero-urnet",
            "addresses": ["10.88.0.2/32", "fd88::2/128"],
            "mtu": 1500,
        }
        self.assertEqual(self.helper.validate_urnetwork_tun_request(request), request)

        with self.assertRaises(self.helper.HelperError):
            self.helper.validate_urnetwork_tun_request(dict(request, interfaceName="eth0"))
        invalid_values = (
            dict(request, interfaceName="eth0"),
            dict(request, addresses=["resolver.example/32", "fd88::2/128"]),
            {"version": 1},
            dict(request, version=True),
            dict(request, mode="routes"),
            dict(request, mtu=100),
            dict(request, addresses=["10.88.0.2/32", "10.88.0.2/32"]),
        )
        for invalid in invalid_values:
            with self.subTest(invalid=invalid), self.assertRaises(self.helper.HelperError):
                self.helper.validate_urnetwork_tun_request(invalid)

    def test_routes_require_the_active_owned_urnetwork_tun_lease(self):
        state = {
            "version": self.helper.STATE_VERSION,
            "uuid": "12345678-1234-4234-8234-123456789abc",
            "uid": 1000,
            "mode": "urnetwork-tun",
            "phase": "active",
            "interfaceName": "ozero-urnet",
            "addresses": ["10.88.0.2/32", "fd88::2/128"],
            "mtu": 1500,
        }
        with mock.patch.object(helper, "lease_files", return_value=[state["uuid"]]), \
             mock.patch.object(helper, "read_state", return_value=state):
            self.assertEqual(self.helper.find_active_urnetwork_tun_lease(1000, "ozero-urnet"), state)

        with mock.patch.object(helper, "lease_files", return_value=[state["uuid"]]), \
             mock.patch.object(helper, "read_state", return_value=dict(state, uid=1001)):
            with self.assertRaises(self.helper.HelperError):
                self.helper.find_active_urnetwork_tun_lease(1000, "ozero-urnet")

    def test_start_creates_persistent_owner_bound_tun_with_requested_address_and_mtu(self):
        request = self.helper.validate_urnetwork_tun_request({
            "version": 1,
            "mode": "urnetwork-tun",
            "interfaceName": "ozero-urnet",
            "addresses": ["10.88.0.2/32", "fd88::2/128"],
            "mtu": 1500,
        })
        states = []
        with mock.patch.object(self.helper.os.path, "lexists", side_effect=[False, False]), \
             mock.patch.object(helper, "state_path", return_value="/run/ozero-vpn/urnetwork.json"), \
             mock.patch.object(helper, "lease_files", return_value=[]), \
             mock.patch.object(helper, "write_state", side_effect=lambda state, **_: states.append(dict(state))) as write_state, \
             mock.patch.object(helper, "tunnel_link_index", return_value=42), \
             mock.patch.object(helper, "run_ip") as run_ip:
            self.helper.start_urnetwork_tun("12345678-1234-4234-8234-123456789abc", 1000, 1000, request)

        self.assertEqual(run_ip.call_args_list[0].args[0], [
            "tuntap", "add", "dev", "ozero-urnet", "mode", "tun", "user", "1000", "group", "1000",
        ])
        self.assertIn(["link", "set", "dev", "ozero-urnet", "mtu", "1500"], [call.args[0] for call in run_ip.call_args_list])
        self.assertIn(["address", "add", "10.88.0.2/32", "dev", "ozero-urnet"], [call.args[0] for call in run_ip.call_args_list])
        self.assertIn(["address", "add", "fd88::2/128", "dev", "ozero-urnet"], [call.args[0] for call in run_ip.call_args_list])
        self.assertEqual(write_state.call_count, 3)
        self.assertTrue(write_state.call_args_list[0].kwargs["create"])
        self.assertEqual([("starting", None), ("starting", 42), ("active", 42)],
                         [(state["phase"], state.get("linkIndex")) for state in states])
        self.assertTrue(all(state["nativeIdentityRequired"] for state in states))



class ExtractedUrnetworkTunLeaseTest(UrnetworkTunLeaseTest):
    helper = source_helper

    @unittest.skip("runtime behavior is covered against the generated helper")
    def test_routes_require_the_active_owned_urnetwork_tun_lease(self):
        pass

    @unittest.skip("runtime behavior is covered against the generated helper")
    def test_start_creates_persistent_owner_bound_tun_with_requested_address_and_mtu(self):
        pass

if __name__ == "__main__":
    unittest.main()
