import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_systemd_test", str(PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)

UNIT = "openvpn-client@example.service"
GROUP = "/system.slice/system-openvpn.slice/" + UNIT
OWNER = (42, 0, "openvpn", 99)
JOURNAL = {"unit": UNIT, "device": "tun0"}


class SystemdVpnHandoverTest(unittest.TestCase):
    def test_selects_only_the_openvpn_main_process_with_the_tunnel_descriptor(self):
        properties = {"ActiveState": "active", "SubState": "running", "MainPID": "42", "ControlGroup": GROUP}
        with (
            mock.patch.object(helper, "tunnel_fd_owners", return_value=iter([OWNER])),
            mock.patch.object(helper, "systemd_control_group", return_value=GROUP),
            mock.patch.object(helper, "vpn_unit_properties", return_value=properties),
        ):
            self.assertEqual((JOURNAL, OWNER), helper.openvpn_unit_for_device("tun0"))

        with mock.patch.object(helper, "tunnel_fd_owners", return_value=iter([OWNER, (43, 0, "openvpn", 100)])):
            self.assertIsNone(helper.openvpn_unit_for_device("tun0"))

    def test_identity_change_after_journalling_does_not_stop_the_unit(self):
        with (
            mock.patch.object(helper, "openvpn_unit_for_device", return_value=(JOURNAL, (42, 0, "openvpn", 100))),
            mock.patch.object(helper, "run_systemctl") as command,
        ):
            with self.assertRaisesRegex(helper.HelperError, "identity changed"):
                helper.disconnect_openvpn_unit(JOURNAL, OWNER)

        command.assert_not_called()

    def test_restore_uses_only_the_journalled_unit_when_the_device_is_free(self):
        with (
            mock.patch.object(helper, "vpn_unit_properties", return_value={"ActiveState": "inactive"}),
            mock.patch.object(helper, "openvpn_unit_for_device", return_value=(JOURNAL, OWNER)),
            mock.patch.object(helper.os.path, "exists", return_value=False),
            mock.patch.object(helper, "run_systemctl") as command,
            mock.patch.object(helper, "write_state"),
        ):
            state = {"handoffConnections": [JOURNAL]}
            helper.restore_managed_vpns(state)

        command.assert_called_once_with(["start", "--", UNIT])
        self.assertEqual([], state["handoffConnections"])

    def test_preflight_journals_before_stopping_the_verified_unit(self):
        rule = {"priority": 9000, "lookup": 2022}
        events = []
        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(helper, "query_ip_json", side_effect=[[], [rule], [], [], [], []]),
            mock.patch.object(
                helper, "describe_conflicting_tunnel", return_value=("2022", "tun0", "openvpn uid=0"),
            ),
            mock.patch.object(helper, "active_network_manager_vpns", return_value=[]),
            mock.patch.object(helper, "openvpn_unit_for_device", return_value=(JOURNAL, OWNER)),
            mock.patch.object(
                helper, "disconnect_openvpn_unit",
                side_effect=lambda connection, owner: events.append(("stop", connection, owner)),
            ),
        ):
            helper.validate_route_network_state(
                "ozero-sbox",
                allow_managed_vpn_handover=True,
                on_handoff=lambda entry: events.append(("journal", entry)),
            )

        self.assertEqual([("journal", JOURNAL), ("stop", JOURNAL, OWNER)], events)

    def test_preflight_never_hands_over_a_device_with_ambiguous_manager_profiles(self):
        rule = {"priority": 9000, "lookup": 2022}
        profiles = [
            ("12345678-1234-4234-8234-123456789abc", "vpn", "tun0"),
            ("12345678-1234-4234-8234-123456789abd", "vpn", "tun0"),
        ]
        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(helper, "query_ip_json", side_effect=[[], [rule]]),
            mock.patch.object(
                helper, "describe_conflicting_tunnel", return_value=("2022", "tun0", "openvpn uid=0"),
            ),
            mock.patch.object(helper, "active_network_manager_vpns", return_value=profiles),
            mock.patch.object(helper, "openvpn_unit_for_device") as detect,
        ):
            with self.assertRaises(helper.RouteConflictError):
                helper.validate_route_network_state(
                    "ozero-sbox", allow_managed_vpn_handover=True, on_handoff=mock.Mock(),
                )
        detect.assert_not_called()

    def test_restore_refuses_non_vpn_system_units(self):
        with self.assertRaises(helper.HelperError):
            helper.validate_handoff_connections([{"unit": "sshd.service", "device": "tun0"}])
