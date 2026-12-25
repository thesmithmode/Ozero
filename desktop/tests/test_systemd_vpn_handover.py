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
WG_UNIT = "wg-quick@wg0.service"
WG_JOURNAL = {"unit": WG_UNIT, "device": "wg0"}
AWG_UNIT = "awg-quick@awg0.service"
AWG_JOURNAL = {"unit": AWG_UNIT, "device": "awg0"}


class SystemdVpnHandoverTest(unittest.TestCase):
    def test_prompt_identity_rejects_replaced_manager_or_link_index(self):
        identity = {"interfaceName": "tun0", "interfaceIndex": 42, "manager": "systemd-openvpn"}
        with mock.patch.object(helper, "query_ip_json", return_value=[{"ifindex": 43}]):
            self.assertFalse(helper.handover_identity_is_current(identity, "tun0", "systemd-openvpn"))
        with mock.patch.object(helper, "query_ip_json", return_value=[{"ifindex": 42}]):
            self.assertFalse(helper.handover_identity_is_current(identity, "tun0", "network-manager"))

    def setUp(self):
        selected = mock.patch.object(helper, "selected_full_tunnel_devices", return_value=set())
        selected.start()
        self.addCleanup(selected.stop)

    def test_missing_nmcli_is_accepted_only_when_networkmanager_is_inactive(self):
        with (
            mock.patch.object(helper.subprocess, "run", side_effect=FileNotFoundError),
            mock.patch.object(helper, "network_manager_service_active", return_value=False),
        ):
            self.assertEqual([], helper.active_network_manager_vpns())

        with (
            mock.patch.object(helper.subprocess, "run", side_effect=FileNotFoundError),
            mock.patch.object(helper, "network_manager_service_active", return_value=True),
        ):
            with self.assertRaisesRegex(helper.MissingHelperDependency, "NetworkManager is active"):
                helper.active_network_manager_vpns()

    def test_networkmanager_query_failure_does_not_fall_through_to_systemd_adapters(self):
        failed = mock.Mock(returncode=1, stdout=b"", stderr=b"D-Bus unavailable")
        with mock.patch.object(helper.subprocess, "run", return_value=failed):
            with self.assertRaisesRegex(helper.HelperError, "NetworkManager active VPNs"):
                helper.active_network_manager_vpns()

    def test_networkmanager_connection_types_are_case_normalized(self):
        active = mock.Mock(
            returncode=0,
            stdout=b"12345678-1234-4234-8234-123456789abc:WireGuard:wg0\n",
            stderr=b"",
        )
        with mock.patch.object(helper.subprocess, "run", return_value=active):
            self.assertEqual(
                [("12345678-1234-4234-8234-123456789abc", "wireguard", "wg0")],
                helper.active_network_manager_vpns(),
            )

    def test_parent_device_and_multiple_matches_are_not_guessed(self):
        uuid = "12345678-1234-4234-8234-123456789abc"
        for rows, expected in (
            ([(uuid, "vpn", "wlan0")], "unsupported"),
            ([(uuid, "vpn", "tun0"), (uuid, "vpn", "tun0")], "ambiguous"),
        ):
            with self.subTest(rows=rows), \
                    mock.patch.object(helper, "active_network_manager_vpns", return_value=rows), \
                    mock.patch.object(helper, "describe_tunnel_device", return_value=None), \
                    mock.patch.object(helper, "openvpn_unit_for_device") as openvpn, \
                    mock.patch.object(helper, "wgquick_unit_for_device") as wgquick:
                self.assertEqual((None, None, None, expected), helper.recognize_vpn_handover("tun0", None))
                openvpn.assert_not_called()
                wgquick.assert_not_called()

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
            mock.patch.object(helper, "handover_identity_is_current", return_value=True),
            mock.patch.object(helper.os.path, "exists", return_value=False),
            mock.patch.object(helper, "run_systemctl") as command,
            mock.patch.object(helper, "write_state"),
        ):
            state = {"uid": 1000, "handoffConnections": [JOURNAL]}
            helper.restore_managed_vpns(state)

        command.assert_called_once_with(["start", "--", UNIT])
        self.assertEqual([], state["handoffConnections"])

    def test_preflight_journals_before_stopping_the_verified_unit(self):
        rule = {"priority": 9000, "lookup": 2022}
        events = []
        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(helper, "query_ip_json", side_effect=[[], [rule], [], [], [], [], [], [], []]),
            mock.patch.object(
                helper, "describe_conflicting_tunnel", return_value=("2022", "tun0", "openvpn uid=0"),
            ),
            mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None),
            mock.patch.object(helper, "active_network_manager_vpns", return_value=[]),
            mock.patch.object(helper, "openvpn_unit_for_device", return_value=(JOURNAL, OWNER)),
            mock.patch.object(helper, "handover_identity_is_current", return_value=True),
            mock.patch.object(
                helper, "disconnect_openvpn_unit",
                side_effect=lambda connection, owner: events.append(("stop", connection, owner)),
            ),
        ):
            helper.validate_route_network_state(
                "ozero-sbox",
                allow_managed_vpn_handover=True,
                on_handoff=lambda entry: events.append(("journal", entry)),
                expected_handover_identity={
                    "interfaceName": "tun0", "interfaceIndex": 42, "manager": "systemd-openvpn",
                },
            )

        self.assertEqual([("journal", JOURNAL), ("stop", JOURNAL, OWNER)], events)

    def test_systemd_openvpn_handover_works_without_nmcli_when_networkmanager_is_absent(self):
        rule = {"priority": 9000, "lookup": 2022}
        events = []
        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(helper, "query_ip_json", side_effect=[[], [rule], [], [], [], [], [], [], []]),
            mock.patch.object(
                helper, "describe_conflicting_tunnel", return_value=("2022", "tun0", "openvpn uid=0"),
            ),
            mock.patch.object(helper.subprocess, "run", side_effect=FileNotFoundError),
            mock.patch.object(helper, "network_manager_service_active", return_value=False),
            mock.patch.object(helper, "openvpn_unit_for_device", return_value=(JOURNAL, OWNER)),
            mock.patch.object(
                helper,
                "disconnect_openvpn_unit",
                side_effect=lambda connection, owner: events.append(("stop", connection, owner)),
            ),
        ):
            helper.validate_route_network_state(
                "ozero-sbox",
                allow_managed_vpn_handover=True,
                on_handoff=lambda entry: events.append(("journal", entry)),
                expected_handover_identity={
                    "interfaceName": "tun0", "interfaceIndex": 42, "manager": "systemd-openvpn",
                },
            )

        self.assertEqual([("journal", JOURNAL), ("stop", JOURNAL, OWNER)], events)

    def test_stopped_networkmanager_does_not_block_verified_systemd_vpn(self):
        result = mock.Mock(returncode=8, stdout=b"", stderr=b"NetworkManager is not running")
        with (
            mock.patch.object(helper.subprocess, "run", return_value=result),
            mock.patch.object(helper, "network_manager_service_active", return_value=False),
            mock.patch.object(helper, "openvpn_unit_for_device", return_value=(JOURNAL, OWNER)),
        ):
            self.assertEqual(
                ("systemd-openvpn", JOURNAL, OWNER, "confirmed"),
                helper.recognize_vpn_handover("tun0", "openvpn uid=0"),
            )

        with (
            mock.patch.object(helper.subprocess, "run", return_value=result),
            mock.patch.object(helper, "network_manager_service_active", return_value=False),
            mock.patch.object(helper, "wgquick_unit_for_device", return_value=WG_JOURNAL),
            mock.patch.object(helper, "handover_identity_is_current", return_value=True),
        ):
            self.assertEqual(
                ("systemd-wg-quick", WG_JOURNAL, None, "confirmed"),
                helper.recognize_vpn_handover("wg0", "wireguard"),
            )

        with (
            mock.patch.object(helper.subprocess, "run", return_value=result),
            mock.patch.object(helper, "network_manager_service_active", return_value=False),
            mock.patch.object(helper, "awgquick_unit_for_device", return_value=AWG_JOURNAL),
            mock.patch.object(helper, "handover_identity_is_current", return_value=True),
        ):
            self.assertEqual(
                ("systemd-awg-quick", AWG_JOURNAL, None, "confirmed"),
                helper.recognize_vpn_handover("awg0", "amneziawg"),
            )

    def test_preflight_journals_wg_quick_before_stopping_its_matching_unit(self):
        rule = {"priority": 9000, "lookup": 2022}
        events = []
        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(helper, "query_ip_json", side_effect=[[], [rule], [], [], [], [], [], [], []]),
            mock.patch.object(helper, "describe_conflicting_tunnel", return_value=("2022", "wg0", "wireguard")),
            mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None),
            mock.patch.object(helper, "active_network_manager_vpns", return_value=[]),
            mock.patch.object(helper, "wgquick_unit_for_device", return_value=WG_JOURNAL),
            mock.patch.object(
                helper,
                "disconnect_wgquick_unit",
                side_effect=lambda connection: events.append(("stop", connection)),
            ),
        ):
            helper.validate_route_network_state(
                "ozero-sbox",
                allow_managed_vpn_handover=True,
                on_handoff=lambda entry: events.append(("journal", entry)),
                expected_handover_identity={
                    "interfaceName": "wg0", "interfaceIndex": 43, "manager": "systemd-wg-quick",
                },
            )

        self.assertEqual([("journal", WG_JOURNAL), ("stop", WG_JOURNAL)], events)

    def test_preflight_journals_awg_quick_before_stopping_its_matching_kernel_device(self):
        rule = {"priority": 9000, "lookup": 2022}
        events = []
        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(helper, "query_ip_json", side_effect=[[], [rule], [], [], [], [], [], [], []]),
            mock.patch.object(helper, "describe_conflicting_tunnel", return_value=("2022", "awg0", "amneziawg")),
            mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None),
            mock.patch.object(helper, "active_network_manager_vpns", return_value=[]),
            mock.patch.object(helper, "awgquick_unit_for_device", return_value=AWG_JOURNAL),
            mock.patch.object(
                helper,
                "disconnect_awgquick_unit",
                side_effect=lambda connection: events.append(("stop", connection)),
            ),
        ):
            helper.validate_route_network_state(
                "ozero-sbox",
                allow_managed_vpn_handover=True,
                on_handoff=lambda entry: events.append(("journal", entry)),
                expected_handover_identity={
                    "interfaceName": "awg0", "interfaceIndex": 44, "manager": "systemd-awg-quick",
                },
            )

        self.assertEqual([("journal", AWG_JOURNAL), ("stop", AWG_JOURNAL)], events)

    def test_preflight_never_hands_over_a_device_with_ambiguous_manager_profiles(self):
        rule = {"priority": 9000, "lookup": 2022}
        profiles = [
            ("12345678-1234-4234-8234-123456789abc", "vpn", "tun0"),
            ("12345678-1234-4234-8234-123456789abd", "vpn", "tun0"),
        ]
        handoff = mock.Mock()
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
                    "ozero-sbox", allow_managed_vpn_handover=True, on_handoff=handoff,
                )
        detect.assert_not_called()
        handoff.assert_not_called()

    def test_restore_refuses_non_vpn_system_units(self):
        with self.assertRaises(helper.HelperError):
            helper.validate_handoff_connections([{"unit": "sshd.service", "device": "tun0"}])

    def test_selects_only_the_active_matching_wg_quick_unit(self):
        properties = {
            "ActiveState": "active",
            "SubState": "exited",
            "MainPID": "0",
            "ControlGroup": "/system.slice/" + WG_UNIT,
        }
        with (
            mock.patch.object(helper, "wireguard_interfaces", return_value={"wg0"}),
            mock.patch.object(helper, "vpn_unit_properties", return_value=properties),
        ):
            self.assertEqual(WG_JOURNAL, helper.wgquick_unit_for_device("wg0"))

        with (
            mock.patch.object(helper, "wireguard_interfaces", return_value={"wg0"}),
            mock.patch.object(
                helper,
                "vpn_unit_properties",
                side_effect=helper.HelperError("The systemd VPN unit does not match the packaged template"),
            ),
        ):
            with self.assertRaisesRegex(helper.HelperError, "does not match"):
                helper.wgquick_unit_for_device("wg0")

    def test_wireguard_observation_errors_are_not_reported_as_no_interfaces(self):
        failed = mock.Mock(returncode=1, stdout=b"", stderr=b"permission denied")
        with (
            mock.patch.object(helper, "validate_installed_executable"),
            mock.patch.object(helper.subprocess, "run", return_value=failed),
        ):
            with self.assertRaises(helper.WireGuardObservationError):
                helper.wireguard_interfaces()

    def test_wg_quick_disconnect_rechecks_unit_and_interface_before_stop(self):
        with (
            mock.patch.object(helper, "wgquick_unit_for_device", return_value={"unit": WG_UNIT, "device": "wg0"}),
            mock.patch.object(helper, "run_systemctl") as command,
            mock.patch.object(helper, "wireguard_interfaces", return_value=set()),
            mock.patch.object(
                helper, "vpn_unit_properties", return_value={"ActiveState": "inactive", "SubState": "dead"},
            ),
            mock.patch.object(helper.os.path, "exists", return_value=False),
        ):
            helper.disconnect_wgquick_unit(WG_JOURNAL)

        command.assert_called_once_with(["stop", "--", WG_UNIT])

        with (
            mock.patch.object(helper, "wgquick_unit_for_device", return_value=None),
            mock.patch.object(helper, "run_systemctl") as command,
        ):
            with self.assertRaisesRegex(helper.HelperError, "identity changed"):
                helper.disconnect_wgquick_unit(WG_JOURNAL)
        command.assert_not_called()

    def test_wg_quick_disconnect_keeps_journal_when_unit_or_link_survives_stop(self):
        with (
            mock.patch.object(helper, "wgquick_unit_for_device", return_value=WG_JOURNAL),
            mock.patch.object(helper, "run_systemctl"),
            mock.patch.object(
                helper, "vpn_unit_properties", return_value={"ActiveState": "active", "SubState": "exited"},
            ),
            mock.patch.object(helper, "wireguard_interfaces", return_value=set()),
            mock.patch.object(helper.os.path, "exists", return_value=False),
        ):
            with self.assertRaisesRegex(helper.HelperError, "systemd WireGuard unit is still active"):
                helper.disconnect_wgquick_unit(WG_JOURNAL)

        with (
            mock.patch.object(helper, "wgquick_unit_for_device", return_value=WG_JOURNAL),
            mock.patch.object(helper, "run_systemctl"),
            mock.patch.object(
                helper, "vpn_unit_properties", return_value={"ActiveState": "inactive", "SubState": "dead"},
            ),
            mock.patch.object(helper, "wireguard_interfaces", return_value=set()),
            mock.patch.object(helper.os.path, "exists", return_value=True),
        ):
            with self.assertRaisesRegex(helper.HelperError, "WireGuard interface is still present"):
                helper.disconnect_wgquick_unit(WG_JOURNAL)

    def test_restore_starts_only_journalled_wg_quick_unit_on_a_free_interface(self):
        properties = {"ActiveState": "inactive", "SubState": "dead", "MainPID": "0", "ControlGroup": ""}
        with (
            mock.patch.object(
                helper,
                "vpn_unit_properties",
                side_effect=[properties, {**properties, "ActiveState": "active", "SubState": "exited"}],
            ),
            mock.patch.object(helper, "wireguard_interfaces", side_effect=[set(), {"wg0"}]),
            mock.patch.object(helper.os.path, "exists", side_effect=[False, True]),
            mock.patch.object(helper, "run_systemctl") as command,
            mock.patch.object(helper, "write_state"),
        ):
            state = {"uid": 1000, "handoffConnections": [WG_JOURNAL]}
            helper.restore_managed_vpns(state)

        command.assert_called_once_with(["start", "--", WG_UNIT])
        self.assertEqual([], state["handoffConnections"])

    def test_restore_starts_only_journalled_awg_quick_unit_on_a_free_interface(self):
        properties = {"ActiveState": "inactive", "SubState": "dead", "MainPID": "0", "ControlGroup": ""}
        with (
            mock.patch.object(
                helper,
                "vpn_unit_properties",
                side_effect=[properties, {**properties, "ActiveState": "active", "SubState": "exited"}],
            ),
            mock.patch.object(helper, "amneziawg_interfaces", side_effect=[set(), {"awg0"}]),
            mock.patch.object(helper, "awgquick_unit_for_device", return_value=AWG_JOURNAL),
            mock.patch.object(helper.os.path, "exists", side_effect=[False, True]),
            mock.patch.object(helper, "run_systemctl") as command,
            mock.patch.object(helper, "write_state"),
        ):
            state = {"uid": 1000, "handoffConnections": [AWG_JOURNAL]}
            helper.restore_managed_vpns(state)

        command.assert_called_once_with(["start", "--", AWG_UNIT])
        self.assertEqual([], state["handoffConnections"])

    def test_restore_keeps_journal_when_wireguard_state_is_unknown(self):
        properties = {"ActiveState": "inactive", "SubState": "dead", "MainPID": "0", "ControlGroup": ""}
        with (
            mock.patch.object(helper, "vpn_unit_properties", return_value=properties),
            mock.patch.object(
                helper,
                "wireguard_interfaces",
                side_effect=helper.WireGuardObservationError("wg query failed"),
            ),
            mock.patch.object(helper, "run_systemctl") as command,
            mock.patch.object(helper, "write_state") as write_state,
        ):
            state = {"uid": 1000, "handoffConnections": [WG_JOURNAL]}
            with self.assertRaises(helper.WireGuardObservationError):
                helper.restore_managed_vpns(state)

        command.assert_not_called()
        write_state.assert_not_called()
        self.assertEqual([WG_JOURNAL], state["handoffConnections"])

    def test_restore_refuses_a_same_named_link_without_starting_the_unit(self):
        properties = {"ActiveState": "inactive", "SubState": "dead", "MainPID": "0", "ControlGroup": ""}
        with (
            mock.patch.object(helper, "vpn_unit_properties", return_value=properties),
            mock.patch.object(helper, "wireguard_interfaces", return_value=set()),
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(helper, "run_systemctl") as command,
        ):
            with self.assertRaisesRegex(helper.HelperError, "Another tunnel now owns"):
                helper.restore_managed_vpns({"uid": 1000, "handoffConnections": [WG_JOURNAL]})

        command.assert_not_called()
