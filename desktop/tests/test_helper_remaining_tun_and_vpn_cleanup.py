import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_tun_vpn_cleanup", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)
LEASE_ID = "01234567-89ab-cdef-0123-456789abcdef"


class HelperExternalTunStartTest(unittest.TestCase):
    def run_start(self, mode, lexists, ip_failure=None, cleanup_failure=None, occupied=False,
                  link_exists=False, identity_matches=True):
        function = helper.start_fptn_tun if mode == "fptn" else helper.start_urnetwork_tun
        request = {"interfaceName": "ozero-fptn"} if mode == "fptn" else {
            "interfaceName": "ozero-urnet", "addresses": ["100.64.0.2/32"], "mtu": 1400,
        }
        with mock.patch.object(helper.os.path, "lexists", side_effect=lexists), \
                mock.patch.object(helper, "lease_files", return_value=["other"] if occupied else []), \
                mock.patch.object(helper, "read_state", return_value={"uid": 1000} if occupied else None), \
                mock.patch.object(helper, "write_state") as write, \
                mock.patch.object(helper, "run_ip", side_effect=ip_failure), \
                mock.patch.object(helper, "tunnel_link_index", return_value=42), \
                mock.patch.object(helper, "tunnel_link_matches", return_value=identity_matches), \
                mock.patch.object(helper, "legacy_link_exists", return_value=link_exists), \
                mock.patch.object(helper, "remove_persistent_tun", side_effect=cleanup_failure) as remove_tun, \
                mock.patch.object(helper, "remove_state") as remove:
            try:
                function(LEASE_ID, 1000, 1001, request)
                failure = None
            except helper.HelperError as error:
                failure = error
        if link_exists and ip_failure and isinstance(ip_failure, Exception):
            remove_tun.assert_not_called()
        return failure, write, remove

    def test_native_cleanup_requires_original_link_and_keeps_replacement_untouched(self):
        for mode, name in (("fptn-tun", "ozero-fptn"), ("urnetwork-tun", "ozero-urnet")):
            for known, current in ((None, None), (None, 99), (42, None), (42, 99), (42, 42)):
                state = {"mode": mode, "interfaceName": name, "nativeIdentityRequired": True}
                if known is not None:
                    state["linkIndex"] = known
                with self.subTest(mode=mode, known=known, current=current), \
                        mock.patch.object(helper, "tunnel_link_matches",
                                          side_effect=lambda _, index: index == current), \
                        mock.patch.object(helper, "legacy_link_exists", return_value=current is not None), \
                        mock.patch.object(helper, "remove_persistent_tun") as remove:
                    if current is not None and known != current:
                        with self.assertRaisesRegex(helper.HelperError, "identity changed"):
                            helper.remove_owned_native_tun(state)
                    else:
                        helper.remove_owned_native_tun(state)
                    if known == current == 42:
                        remove.assert_called_once_with(name)
                    else:
                        remove.assert_not_called()
            with mock.patch.object(helper, "remove_persistent_tun") as remove:
                helper.remove_owned_native_tun({"mode": mode, "interfaceName": name})
            remove.assert_called_once_with(name)

    def test_fptn_start_conflicts_success_and_cleanup_retry(self):
        failure, _, _ = self.run_start("fptn", [True])
        self.assertIn("lease with this ID already exists", str(failure))
        failure, _, _ = self.run_start("fptn", [False], occupied=True)
        self.assertIn("Another Ozero tunnel", str(failure))
        failure, _, _ = self.run_start("fptn", [False, True])
        self.assertIn("interface is already in use", str(failure))

        failure, write, remove = self.run_start("fptn", [False, False])
        self.assertIsNone(failure)
        self.assertEqual("active", write.call_args.args[0]["phase"])
        remove.assert_not_called()

        failure, write, _ = self.run_start(
            "fptn", [False, False], ip_failure=helper.HelperError("ip failed"),
            cleanup_failure=helper.HelperError("cleanup failed"), link_exists=True,
        )
        self.assertIn("cleanup must be retried", str(failure))
        self.assertEqual("stopping", write.call_args.args[0]["phase"])

    def test_urnetwork_start_configures_addresses_and_cleans_partial_failure(self):
        failure, _, _ = self.run_start("urnet", [True])
        self.assertIn("lease with this ID already exists", str(failure))
        failure, _, _ = self.run_start("urnet", [False], occupied=True)
        self.assertIn("Another Ozero tunnel", str(failure))
        failure, _, _ = self.run_start("urnet", [False, True])
        self.assertIn("interface is already in use", str(failure))

        failure, write, _ = self.run_start("urnet", [False, False])
        self.assertIsNone(failure)
        self.assertEqual("active", write.call_args.args[0]["phase"])

        failure, _, remove = self.run_start(
            "urnet", [False, False], ip_failure=[None, helper.HelperError("address failed")],
        )
        self.assertIn("address failed", str(failure))
        remove.assert_called_once_with(LEASE_ID)

        failure, write, _ = self.run_start(
            "urnet", [False, False], ip_failure=helper.HelperError("ip failed"),
            cleanup_failure=helper.HelperError("cleanup failed"), link_exists=True,
        )
        self.assertIn("cleanup must be retried", str(failure))
        self.assertEqual("stopping", write.call_args.args[0]["phase"])


class HelperManagedVpnRestoreTest(unittest.TestCase):
    def setUp(self):
        selected = mock.patch.object(helper, "selected_full_tunnel_devices", return_value=set())
        selected.start()
        self.addCleanup(selected.stop)

    def test_empty_and_openvpn_journal_restore_paths(self):
        state = {"uid": 1000, "handoffConnections": []}
        with mock.patch.object(helper, "validate_handoff_connections", return_value=[]), \
                mock.patch.object(helper, "restore_network_manager_vpns") as restore:
            helper.restore_managed_vpns(state)
        restore.assert_called_once_with(state)

        connection = {"unit": "openvpn-client@work.service", "device": "tun9"}
        state = {"uid": 1000, "handoffConnections": [connection]}
        properties = {"ActiveState": "inactive"}
        with mock.patch.object(helper, "validate_handoff_connections", return_value=[connection]), \
                mock.patch.object(helper, "vpn_unit_properties", return_value=properties), \
                mock.patch.object(helper.os.path, "exists", return_value=False), \
                mock.patch.object(helper, "run_systemctl") as systemctl, \
                mock.patch.object(helper, "openvpn_unit_for_device", return_value=(connection, (1, 0, "openvpn", 2))), \
                mock.patch.object(helper, "write_state") as write:
            helper.restore_managed_vpns(state)
        systemctl.assert_called_once_with(["start", "--", connection["unit"]])
        self.assertEqual([], state["handoffConnections"])
        write.assert_called_once_with(state)

        with mock.patch.object(helper, "validate_handoff_connections", return_value=[connection]), \
                mock.patch.object(helper, "vpn_unit_properties", return_value={"ActiveState": "active"}), \
                mock.patch.object(helper, "openvpn_unit_for_device", return_value=None), \
                self.assertRaisesRegex(helper.HelperError, "could not be restored"):
            helper.restore_managed_vpns({"uid": 1000, "handoffConnections": [connection]})

    def test_openvpn_and_wireguard_restore_refuse_interface_or_identity_conflicts(self):
        openvpn = {"unit": "openvpn-client@work.service", "device": "tun9"}
        with mock.patch.object(helper, "validate_handoff_connections", return_value=[openvpn]), \
                mock.patch.object(helper, "vpn_unit_properties", return_value={"ActiveState": "failed"}), \
                mock.patch.object(helper.os.path, "exists", return_value=True), \
                self.assertRaisesRegex(helper.HelperError, "Another tunnel now owns"):
            helper.restore_managed_vpns({"uid": 1000, "handoffConnections": [openvpn]})

        wireguard = {"unit": "wg-quick@wg0.service", "device": "wg0"}
        with mock.patch.object(helper, "validate_handoff_connections", return_value=[wireguard]), \
                mock.patch.object(helper, "vpn_unit_properties", return_value={"ActiveState": "inactive"}), \
                mock.patch.object(helper, "wireguard_interfaces", return_value=set()), \
                mock.patch.object(helper.os.path, "exists", return_value=False), \
                mock.patch.object(helper, "run_systemctl") as systemctl, \
                mock.patch.object(helper, "wgquick_unit_for_device", return_value=None), \
                self.assertRaisesRegex(helper.HelperError, "could not be restored"):
            helper.restore_managed_vpns({"uid": 1000, "handoffConnections": [wireguard]})
        systemctl.assert_called_once_with(["start", "--", wireguard["unit"]])

        with mock.patch.object(helper, "validate_handoff_connections", return_value=[wireguard]), \
                mock.patch.object(helper, "vpn_unit_properties", return_value={"ActiveState": "active"}), \
                mock.patch.object(helper, "wireguard_interfaces", return_value={"wg0"}), \
                mock.patch.object(helper, "wgquick_unit_for_device", return_value=wireguard), \
                mock.patch.object(helper.os.path, "exists", return_value=False), \
                self.assertRaisesRegex(helper.HelperError, "interface is unavailable"):
            helper.restore_managed_vpns({"uid": 1000, "handoffConnections": [wireguard]})


if __name__ == "__main__":
    unittest.main()
