import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_conflicts", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


INTERFACE = "ozero123456789"
VPN_RULE = {"priority": 1000, "table": 52, "iif": "wg0"}
NETWORK_MANAGER_WG = {"interfaceName": "wg0", "interfaceIndex": 43, "manager": "network-manager"}


def query_vpn(arguments, **_kwargs):
    if arguments == ["-d", "link", "show", "dev", "wg0"]:
        return [{"ifname": "wg0", "ifindex": 43}]
    if arguments == ["-4", "rule", "show"]:
        return [VPN_RULE]
    return []


class HelperRouteConflictTest(unittest.TestCase):
    def test_karing_service_owner_is_sanitized_for_route_conflict(self):
        self.assertEqual("karingService", helper.safe_tunnel_owner_name("karingService uid=1000"))
        self.assertIsNone(helper.safe_tunnel_owner_name("karingService uid=1000\nextra"))
        self.assertIsNone(helper.safe_tunnel_owner_name("karingService /private/path"))

    def test_handover_manager_requires_a_confirmed_supported_owner(self):
        with mock.patch.object(helper, "active_network_manager_vpns", return_value=[]), \
                mock.patch.object(helper, "openvpn_unit_for_device", return_value=None), \
                mock.patch.object(helper, "wgquick_unit_for_device", return_value=None):
            self.assertIsNone(helper.recognize_vpn_handover("tailscale0", None)[0])
            self.assertIsNone(helper.recognize_vpn_handover("wg0", "wireguard")[0])

        with mock.patch.object(
            helper, "active_network_manager_vpns", return_value=[("uuid", "wireguard", "wg0")],
        ):
            self.assertEqual(
                "network-manager",
                helper.recognize_vpn_handover("wg0", "wireguard")[0],
            )
        with mock.patch.object(helper, "active_network_manager_vpns", return_value=[]), \
                mock.patch.object(helper, "openvpn_unit_for_device", return_value=({"unit": "openvpn-client@work.service"}, None)):
            self.assertEqual(
                "systemd-openvpn",
                helper.recognize_vpn_handover("tun0", "openvpn uid=0")[0],
            )
        with mock.patch.object(helper, "active_network_manager_vpns", return_value=[]), \
                mock.patch.object(helper, "wgquick_unit_for_device", return_value={"unit": "wg-quick@wg0.service"}):
            self.assertEqual(
                "systemd-wg-quick",
                helper.recognize_vpn_handover("wg0", "wireguard")[0],
            )
        with mock.patch.object(helper, "active_network_manager_vpns", return_value=[]), \
                mock.patch.object(helper, "awgquick_unit_for_device", return_value={
                    "unit": "awg-quick@awg0.service", "device": "awg0",
                }):
            self.assertEqual(
                "systemd-awg-quick",
                helper.recognize_vpn_handover("awg0", "amneziawg")[0],
            )

    def test_amneziawg_userspace_owner_and_prefix_are_manual_only(self):
        with mock.patch.object(helper, "active_network_manager_vpns", return_value=[]), \
                mock.patch.object(helper, "awgquick_unit_for_device") as awgquick, \
                mock.patch.object(helper, "network_manager_vpn_by_address", return_value=None):
            self.assertIsNone(helper.recognize_vpn_handover("amn0", "amneziawg-go uid=1000")[0])
            awgquick.assert_not_called()

    def test_ambiguous_networkmanager_owner_never_falls_through_to_systemd(self):
        profiles = [
            ("12345678-1234-4234-8234-123456789abc", "vpn", "tun0"),
            ("12345678-1234-4234-8234-123456789abd", "vpn", "tun0"),
        ]
        with mock.patch.object(helper, "active_network_manager_vpns", return_value=profiles), \
                mock.patch.object(helper, "openvpn_unit_for_device") as openvpn:
            manager, connection, process_owner, status = helper.recognize_vpn_handover("tun0", "openvpn uid=0")

        self.assertIsNone(manager)
        self.assertIsNone(connection)
        self.assertIsNone(process_owner)
        self.assertEqual("ambiguous", status)
        openvpn.assert_not_called()

    def test_active_tunnel_conflict_keeps_validated_interface_and_owner_but_not_guess(self):
        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=[[], [VPN_RULE]]), \
                mock.patch.object(helper, "describe_conflicting_tunnel", return_value=("52", "tailscale0", "tailscaled uid=1000")), \
                mock.patch.object(helper, "active_network_manager_vpns", return_value=[]), \
                mock.patch.object(helper, "openvpn_unit_for_device", return_value=None), \
                mock.patch.object(helper, "wgquick_unit_for_device", return_value=None), \
                self.assertRaises(helper.RouteConflictError) as raised:
            helper.validate_route_network_state(INTERFACE)

        self.assertEqual("tailscale0", raised.exception.interface_name)
        self.assertEqual("tailscaled", raised.exception.owner_name)
        self.assertIsNone(raised.exception.handover_manager)
        self.assertIn("Turn it off in its VPN app or NetworkManager, then retry", raised.exception.safe_message)
        self.assertIn("Ozero left routes unchanged", raised.exception.safe_message)
        self.assertEqual(
            ("ROUTE_CONFLICT", {"interface": "tailscale0", "owner": "tailscaled"}),
            helper.SessionBroker._safe_error_payload("route conflict", raised.exception),
        )

    def run_clean_validation(self):
        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", return_value=[]), \
                mock.patch.object(helper, "describe_conflicting_tunnel", return_value=None), \
                mock.patch.object(helper, "describe_main_route_conflict", return_value=None), \
                mock.patch.object(helper, "describe_fakeip_address_conflict", return_value=None), \
                mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None):
            helper.validate_route_network_state(INTERFACE)

    def test_route_network_preflight_rejects_preexisting_ozero_state_and_uninspectable_routes(self):
        with mock.patch.object(helper.os.path, "exists", return_value=False), \
                self.assertRaisesRegex(helper.HelperError, "interface is unavailable"):
            helper.validate_route_network_state(INTERFACE)

        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", return_value=[{"dst": "default"}]), \
                self.assertRaisesRegex(helper.HelperError, "route table is already in use"):
            helper.validate_route_network_state(INTERFACE)

        queries = iter(([], None))
        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=lambda _args, **_kwargs: next(queries)), \
                self.assertRaisesRegex(helper.HelperError, "Network rules could not be inspected"):
            helper.validate_route_network_state(INTERFACE)

        for rules in ([None], [{"priority": "malformed"}], [{"priority": helper.BYPASS_PRIORITY}]):
            with self.subTest(rules=rules), \
                    mock.patch.object(helper.os.path, "exists", return_value=True), \
                    mock.patch.object(helper, "query_ip_json", side_effect=[[], rules]), \
                    self.assertRaises(helper.HelperError):
                helper.validate_route_network_state(INTERFACE)

    def test_route_network_preflight_reports_main_fakeip_and_dns_conflicts(self):
        self.run_clean_validation()

        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=[[], [], [], [{"dst": "default"}]]), \
                mock.patch.object(helper, "describe_conflicting_tunnel", return_value=None), \
                mock.patch.object(helper, "describe_main_route_conflict", return_value=("main", "tun0", "wireguard")), \
                self.assertRaises(helper.RouteConflictError):
            helper.validate_route_network_state(INTERFACE)

        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", return_value=[]), \
                mock.patch.object(helper, "describe_conflicting_tunnel", return_value=None), \
                mock.patch.object(helper, "describe_main_route_conflict", return_value=None), \
                mock.patch.object(helper, "describe_fakeip_address_conflict", return_value=("main", "tun0", None)), \
                self.assertRaises(helper.RouteConflictError):
            helper.validate_route_network_state(INTERFACE)

        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", return_value=[]), \
                mock.patch.object(helper, "describe_conflicting_tunnel", return_value=None), \
                mock.patch.object(helper, "describe_main_route_conflict", return_value=None), \
                mock.patch.object(helper, "describe_fakeip_address_conflict", return_value=None), \
                mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=("DNS", "tun0", None)), \
                self.assertRaises(helper.RouteConflictError):
            helper.validate_route_network_state(INTERFACE)

        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=[[], [], None]), \
                mock.patch.object(helper, "describe_conflicting_tunnel", return_value=None), \
                mock.patch.object(helper, "describe_main_route_conflict", return_value=None), \
                self.assertRaisesRegex(helper.HelperError, "main route table could not be inspected"):
            helper.validate_route_network_state(INTERFACE)

    def test_earlier_policy_rule_conflict_is_safe_without_user_handover(self):
        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=[[], [VPN_RULE]]), \
                mock.patch.object(helper, "describe_conflicting_tunnel", return_value=("52", "wg0", "wireguard")), \
                self.assertRaisesRegex(helper.RouteConflictError, "active VPN route"):
            helper.validate_route_network_state(INTERFACE)

    def test_earlier_residue_does_not_hide_a_later_active_vpn_rule(self):
        residue = {"priority": 9002, "table": "main", "dport": 53, "not": None, "suppress_prefixlen": 0}
        active_rule = {"priority": 9003, "table": "2022"}
        active = ("2022", "tun0", None)
        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=[[], [residue, active_rule]]), \
                mock.patch.object(helper, "inactive_early_lookup", return_value=False), \
                mock.patch.object(helper, "describe_conflicting_tunnel", side_effect=[None, active]), \
                mock.patch.object(helper, "run_ip") as mutation, \
                self.assertRaises(helper.RouteConflictError) as raised:
            helper.validate_route_network_state(INTERFACE)

        self.assertEqual("tun0", raised.exception.interface_name)
        mutation.assert_not_called()

    def test_inactive_lookups_and_bounded_control_flow_do_not_change_foreign_rules(self):
        rules = [
            {"priority": 9000, "table": "2022", "dst": "198.18.0.0/15"},
            {"priority": 9001, "table": "2022", "suppress_prefixlen": 0},
            {"priority": 9002, "iif": "tun0", "goto": 9010, "iif_detached": None},
            {"priority": 9003, "table": "2022", "iif": "lo", "not": None},
            {"priority": 9003, "table": "2022", "iif": "lo", "src": "0.0.0.0/32"},
            {"priority": 9003, "table": "2022", "iif": "lo", "src": "198.18.0.0/15"},
            {"priority": 9010, "nop": None},
        ]

        def query(arguments, **_kwargs):
            return rules if arguments == ["-4", "rule", "show"] else []

        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=query), \
                mock.patch.object(helper, "describe_fakeip_address_conflict", return_value=None), \
                mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None), \
                mock.patch.object(helper, "run_ip") as mutation:
            helper.validate_route_network_state(INTERFACE)
        mutation.assert_not_called()

    def test_suppressed_main_lookup_is_inert_only_when_main_has_no_specific_routes(self):
        rule = {"priority": 9002, "table": "main", "dport": 53, "not": None, "suppress_prefixlen": 0}
        default = {"dst": "default", "dev": "eth0"}

        def query(arguments, **_kwargs):
            if arguments == ["-4", "rule", "show"]:
                return [rule]
            if arguments[-2:] == ["table", "main"]:
                return [default]
            return []

        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=query), \
                mock.patch.object(helper, "describe_fakeip_address_conflict", return_value=None), \
                mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None), \
                mock.patch.object(helper, "run_ip") as mutation:
            helper.validate_route_network_state(INTERFACE)
        mutation.assert_not_called()

        main_routes = [default, {"dst": "192.0.2.0/24", "dev": "eth0"}]
        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=[[], [rule], main_routes]), \
                mock.patch.object(helper, "describe_conflicting_tunnel", return_value=None), \
                self.assertRaisesRegex(helper.ResidualRoutingPolicyError, "IPv4 priority 9002"):
            helper.validate_route_network_state(INTERFACE)

    def test_control_flow_that_can_skip_ozero_rule_remains_blocked(self):
        rule = {"priority": 9002, "goto": helper.TUNNEL_PRIORITY + 1, "iif": "tun0"}
        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=[[], [rule]]), \
                self.assertRaisesRegex(helper.ResidualRoutingPolicyError, "No active tunnel was identified"):
            helper.validate_route_network_state(INTERFACE)

    def test_network_manager_handover_journals_before_disconnect_then_rechecks_routes(self):
        connected = False
        journal = []

        def query(arguments, **_kwargs):
            return [] if connected else query_vpn(arguments)

        def disconnect(_uuid, _device, _type):
            nonlocal connected
            connected = True

        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=query), \
                mock.patch.object(helper, "describe_conflicting_tunnel", return_value=("52", "wg0", "wireguard")), \
                mock.patch.object(helper, "active_network_manager_vpns", return_value=[("vpn-uuid", "wireguard", "wg0")]), \
                mock.patch.object(helper, "disconnect_network_manager_vpn", side_effect=disconnect), \
                mock.patch.object(helper, "describe_main_route_conflict", return_value=None), \
                mock.patch.object(helper, "describe_fakeip_address_conflict", return_value=None), \
                mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None):
            helper.validate_route_network_state(
                INTERFACE, True, journal.append, expected_handover_identity=NETWORK_MANAGER_WG,
            )

        self.assertEqual([{"uuid": "vpn-uuid", "type": "wireguard", "device": "wg0"}], journal)
        self.assertTrue(connected)

    def test_replaced_network_manager_link_is_rejected_before_journal_and_disconnect(self):
        journal = mock.Mock()
        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(helper, "query_ip_json", side_effect=query_vpn),
            mock.patch.object(helper, "describe_conflicting_tunnel", return_value=("52", "wg0", "wireguard")),
            mock.patch.object(helper, "active_network_manager_vpns", return_value=[("vpn-uuid", "wireguard", "wg0")]),
            mock.patch.object(helper, "disconnect_network_manager_vpn") as disconnect,
            self.assertRaisesRegex(helper.RouteConflictError, "owner changed"),
        ):
            helper.validate_route_network_state(
                INTERFACE, True, journal, expected_handover_identity=dict(NETWORK_MANAGER_WG, interfaceIndex=42),
            )
        journal.assert_not_called()
        disconnect.assert_not_called()

    def test_handover_requires_journal_and_surfaces_manager_or_disconnect_failures(self):
        common = (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(helper, "query_ip_json", side_effect=query_vpn),
            mock.patch.object(helper, "describe_conflicting_tunnel", return_value=("52", "wg0", "wireguard")),
        )
        with common[0], common[1], common[2], \
                mock.patch.object(helper, "active_network_manager_vpns", return_value=[("vpn-uuid", "wireguard", "wg0")]), \
                self.assertRaisesRegex(helper.HelperError, "requires a recovery journal"):
            helper.validate_route_network_state(INTERFACE, True, expected_handover_identity=NETWORK_MANAGER_WG)

        with common[0], common[1], common[2], \
                mock.patch.object(helper, "active_network_manager_vpns", side_effect=helper.HelperError("dbus")), \
                self.assertRaisesRegex(helper.RouteConflictError, "manager could not be safely inspected"):
            helper.validate_route_network_state(
                INTERFACE, True, lambda _entry: None, expected_handover_identity=NETWORK_MANAGER_WG,
            )

        with common[0], common[1], common[2], \
                mock.patch.object(helper, "active_network_manager_vpns", side_effect=helper.MissingHelperDependency("nmcli")), \
                self.assertRaises(helper.MissingHelperDependency):
            helper.validate_route_network_state(
                INTERFACE, True, lambda _entry: None, expected_handover_identity=NETWORK_MANAGER_WG,
            )

        with common[0], common[1], common[2], \
                mock.patch.object(helper, "active_network_manager_vpns", return_value=[("vpn-uuid", "wireguard", "wg0")]), \
                mock.patch.object(helper, "disconnect_network_manager_vpn", side_effect=helper.HelperError("changed")), \
                self.assertRaisesRegex(helper.RouteConflictError, "could not be handed over"):
            helper.validate_route_network_state(
                INTERFACE, True, lambda _entry: None, expected_handover_identity=NETWORK_MANAGER_WG,
            )

    def test_systemd_openvpn_and_wgquick_conflicts_are_handed_over_only_when_owned(self):
        for owner, lookup, disconnect in (
            ("openvpn uid=0", "openvpn_unit_for_device", "disconnect_openvpn_unit"),
            ("wireguard", "wgquick_unit_for_device", "disconnect_wgquick_unit"),
        ):
            connected = False
            journal = []
            if owner == "openvpn uid=0":
                connection = {"unit": "openvpn-client@office.service", "device": "tun0"}
                identity = {"interfaceName": "tun0", "interfaceIndex": 42, "manager": "systemd-openvpn"}
            else:
                connection = {"unit": "wg-quick@wg0.service", "device": "wg0"}
                identity = {"interfaceName": "wg0", "interfaceIndex": 43, "manager": "systemd-wg-quick"}

            def query(arguments, **_kwargs):
                if connected:
                    return []
                if arguments == ["-d", "link", "show", "dev", "tun0"]:
                    return [{"ifname": "tun0", "ifindex": 42}]
                if arguments == ["-4", "rule", "show"]:
                    return [dict(VPN_RULE, iif=connection["device"])]
                return query_vpn(arguments)

            def stop(*_args):
                nonlocal connected
                connected = True

            result = (connection, "root") if owner == "openvpn uid=0" else connection
            with self.subTest(owner=owner), \
                    mock.patch.object(helper.os.path, "exists", return_value=True), \
                    mock.patch.object(helper, "query_ip_json", side_effect=query), \
                    mock.patch.object(helper, "describe_conflicting_tunnel", return_value=("52", connection["device"], owner)), \
                    mock.patch.object(helper, "active_network_manager_vpns", return_value=[]), \
                    mock.patch.object(helper, lookup, return_value=result), \
                    mock.patch.object(helper, disconnect, side_effect=stop) as stop_vpn, \
                    mock.patch.object(helper, "describe_main_route_conflict", return_value=None), \
                    mock.patch.object(helper, "describe_fakeip_address_conflict", return_value=None), \
                    mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None):
                helper.validate_route_network_state(
                    INTERFACE, True, journal.append, expected_handover_identity=identity,
                )
            self.assertEqual([connection], journal)
            self.assertTrue(connected)
            stop_vpn.assert_called_once()


if __name__ == "__main__":
    unittest.main()
