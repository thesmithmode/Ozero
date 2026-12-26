import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_systemd_units", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperSystemdVpnUnitDiscoveryTest(unittest.TestCase):
    owner = (42, 0, "openvpn", 77)
    connection = {"unit": "openvpn-client@work.service", "device": "tun9"}

    def test_openvpn_discovery_requires_unique_process_and_matching_unit(self):
        with mock.patch.object(helper, "tunnel_fd_owners", return_value=[]):
            self.assertIsNone(helper.openvpn_unit_for_device("tun9"))
        with mock.patch.object(helper, "tunnel_fd_owners", return_value=[self.owner, self.owner]):
            self.assertIsNone(helper.openvpn_unit_for_device("tun9"))
        with mock.patch.object(helper, "tunnel_fd_owners", return_value=[(42, 0, "other", 77)]):
            self.assertIsNone(helper.openvpn_unit_for_device("tun9"))

        with mock.patch.object(helper, "tunnel_fd_owners", return_value=[self.owner]), \
                mock.patch.object(helper, "systemd_control_group", return_value="/system.slice/other.service"):
            self.assertIsNone(helper.openvpn_unit_for_device("tun9"))
        group = "/system.slice/openvpn-client@work.service"
        with mock.patch.object(helper, "tunnel_fd_owners", return_value=[self.owner]), \
                mock.patch.object(helper, "systemd_control_group", return_value=group), \
                mock.patch.object(helper, "vpn_unit_properties", side_effect=helper.HelperError("untrusted")):
            self.assertIsNone(helper.openvpn_unit_for_device("tun9"))

        properties = {"ActiveState": "active", "SubState": "running", "MainPID": "42", "ControlGroup": group}
        for owner in (self.owner, (42, 1000, "openvpn", 77)):
            with self.subTest(owner=owner), \
                    mock.patch.object(helper, "tunnel_fd_owners", return_value=[owner]), \
                    mock.patch.object(helper, "systemd_control_group", return_value=group), \
                    mock.patch.object(helper, "vpn_unit_properties", return_value=properties):
                self.assertEqual((self.connection, owner), helper.openvpn_unit_for_device("tun9"))

    def test_teardown_wait_is_bounded_and_observes_delayed_release(self):
        with mock.patch.object(helper.time, "monotonic", side_effect=[0, 0.1, 0.2]), \
                mock.patch.object(helper.time, "sleep") as sleep:
            self.assertTrue(helper.wait_vpn_handoff_teardown(mock.Mock(side_effect=[True, True, False])))
            self.assertEqual(2, sleep.call_count)
        with mock.patch.object(helper.time, "monotonic", side_effect=[0, 2, 5]), \
                mock.patch.object(helper.time, "sleep") as sleep:
            self.assertFalse(helper.wait_vpn_handoff_teardown(lambda: True))
            sleep.assert_called_once_with(0.1)

    def test_wireguard_discovery_requires_valid_device_present_interface_and_active_unit(self):
        self.assertIsNone(helper.wgquick_unit_for_device("invalid interface"))
        with mock.patch.object(helper, "wireguard_interfaces", return_value=set()):
            self.assertIsNone(helper.wgquick_unit_for_device("wg0"))
        with mock.patch.object(helper, "wireguard_interfaces", return_value={"wg0"}), \
                mock.patch.object(helper, "vpn_unit_properties", return_value={"ActiveState": "inactive", "SubState": "dead"}):
            self.assertIsNone(helper.wgquick_unit_for_device("wg0"))
        with mock.patch.object(helper, "wireguard_interfaces", return_value={"wg0"}), \
                mock.patch.object(helper, "vpn_unit_properties", return_value={"ActiveState": "active", "SubState": "exited"}):
            self.assertEqual({"unit": "wg-quick@wg0.service", "device": "wg0"},
                             helper.wgquick_unit_for_device("wg0"))

    def test_amneziawg_discovery_requires_valid_device_kernel_link_and_active_unit(self):
        self.assertIsNone(helper.awgquick_unit_for_device("invalid interface"))
        with mock.patch.object(helper, "amneziawg_interfaces", return_value=set()):
            self.assertIsNone(helper.awgquick_unit_for_device("awg0"))
        with mock.patch.object(helper, "amneziawg_interfaces", return_value={"awg0"}), \
                mock.patch.object(helper, "vpn_unit_properties", return_value={"ActiveState": "inactive", "SubState": "dead"}):
            self.assertIsNone(helper.awgquick_unit_for_device("awg0"))
        with mock.patch.object(helper, "amneziawg_interfaces", return_value={"awg0"}), \
                mock.patch.object(helper, "vpn_unit_properties", return_value={"ActiveState": "active", "SubState": "exited"}):
            self.assertEqual(
                {"unit": "awg-quick@awg0.service", "device": "awg0"},
                helper.awgquick_unit_for_device("awg0"),
            )

    def test_amneziawg_systemd_unit_requires_exact_packaged_template(self):
        unit = "awg-quick@awg0.service"
        for fragment, dropins, accepted in (
            ("/usr/lib/systemd/system/awg-quick@.service", "", True),
            ("/etc/systemd/system/awg-quick@.service", "", False),
            ("/usr/lib/systemd/system/awg-quick@.service", "/etc/systemd/system/override.conf", False),
            ("/usr/lib/systemd/system/wg-quick@.service", "", False),
        ):
            values = {
                "Id": unit,
                "FragmentPath": fragment,
                "DropInPaths": dropins,
                "ActiveState": "active",
                "SubState": "exited",
                "MainPID": "0",
                "ControlGroup": "",
            }
            output = "".join(f"{name}={value}\n" for name, value in values.items())
            with self.subTest(fragment=fragment, dropins=dropins), \
                    mock.patch.object(helper, "run_systemctl", return_value=output), \
                    mock.patch.object(helper, "validate_installed_file") as validate:
                if accepted:
                    self.assertEqual(values, helper.vpn_unit_properties(unit))
                    validate.assert_called_once_with(fragment)
                else:
                    with self.assertRaisesRegex(helper.HelperError, "does not match the packaged template"):
                        helper.vpn_unit_properties(unit)
                    validate.assert_not_called()


class HelperSystemdVpnDisconnectTest(unittest.TestCase):
    def test_openvpn_disconnect_checks_identity_stops_unit_and_verifies_device_removal(self):
        connection = {"unit": "openvpn-client@work.service", "device": "tun9"}
        owner = (42, 0, "openvpn", 77)
        with mock.patch.object(helper, "openvpn_unit_for_device", return_value=None), \
                self.assertRaisesRegex(helper.HelperError, "identity changed"):
            helper.disconnect_openvpn_unit(connection, owner)

        with mock.patch.object(helper, "openvpn_unit_for_device", return_value=(connection, owner)), \
                mock.patch.object(helper, "run_systemctl") as stop, \
                mock.patch.object(helper.os.path, "exists", return_value=True), \
                self.assertRaisesRegex(helper.HelperError, "interface is still present"):
            helper.disconnect_openvpn_unit(connection, owner)
        stop.assert_called_once_with(["stop", "--", connection["unit"]])

        with mock.patch.object(helper, "openvpn_unit_for_device", return_value=(connection, owner)), \
                mock.patch.object(helper, "run_systemctl"), \
                mock.patch.object(helper.os.path, "exists", return_value=False):
            helper.disconnect_openvpn_unit(connection, owner)

    def test_wireguard_disconnect_checks_state_interface_and_kernel_identity(self):
        connection = {"unit": "wg-quick@wg0.service", "device": "wg0"}
        with mock.patch.object(helper, "validate_wgquick_handoff"), \
                mock.patch.object(helper, "wgquick_unit_for_device", return_value=None), \
                self.assertRaisesRegex(helper.HelperError, "identity changed"):
            helper.disconnect_wgquick_unit(connection)

        with mock.patch.object(helper, "validate_wgquick_handoff"), \
                mock.patch.object(helper, "wgquick_unit_for_device", return_value=connection), \
                mock.patch.object(helper, "run_systemctl"), \
                mock.patch.object(helper, "vpn_unit_properties", return_value={"ActiveState": "active"}), \
                self.assertRaisesRegex(helper.HelperError, "unit is still active"):
            helper.disconnect_wgquick_unit(connection)

        for exists, interfaces, message in ((True, set(), "interface is still present"),
                                             (False, {"wg0"}, "interface is still present"),
                                             (False, set(), None)):
            with self.subTest(exists=exists, interfaces=interfaces), \
                    mock.patch.object(helper, "validate_wgquick_handoff"), \
                    mock.patch.object(helper, "wgquick_unit_for_device", return_value=connection), \
                    mock.patch.object(helper, "run_systemctl"), \
                    mock.patch.object(helper, "vpn_unit_properties", return_value={"ActiveState": "inactive"}), \
                    mock.patch.object(helper.os.path, "exists", return_value=exists), \
                    mock.patch.object(helper, "wireguard_interfaces", return_value=interfaces):
                if message:
                    with self.assertRaisesRegex(helper.HelperError, message):
                        helper.disconnect_wgquick_unit(connection)
                else:
                    helper.disconnect_wgquick_unit(connection)

    def test_amneziawg_disconnect_rechecks_identity_unit_state_and_kernel_device(self):
        connection = {"unit": "awg-quick@awg0.service", "device": "awg0"}
        with mock.patch.object(helper, "awgquick_unit_for_device", return_value=None), \
                mock.patch.object(helper, "run_systemctl") as command, \
                self.assertRaisesRegex(helper.HelperError, "identity changed"):
            helper.disconnect_awgquick_unit(connection)
        command.assert_not_called()

        for properties, exists, interfaces, message in (
            ({"ActiveState": "active"}, False, set(), "unit is still active"),
            ({"ActiveState": "inactive"}, True, set(), "interface is still present"),
            ({"ActiveState": "inactive"}, False, {"awg0"}, "interface is still present"),
            ({"ActiveState": "inactive"}, False, set(), None),
        ):
            with self.subTest(properties=properties, exists=exists, interfaces=interfaces), \
                    mock.patch.object(helper, "awgquick_unit_for_device", return_value=connection), \
                    mock.patch.object(helper, "run_systemctl") as command, \
                    mock.patch.object(helper, "vpn_unit_properties", return_value=properties), \
                    mock.patch.object(helper.os.path, "exists", return_value=exists), \
                    mock.patch.object(helper, "amneziawg_interfaces", return_value=interfaces):
                if message:
                    with self.assertRaisesRegex(helper.HelperError, message):
                        helper.disconnect_awgquick_unit(connection)
                else:
                    helper.disconnect_awgquick_unit(connection)
                command.assert_called_once_with(["stop", "--", connection["unit"]])


if __name__ == "__main__":
    unittest.main()
