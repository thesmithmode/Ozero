import unittest
from unittest import mock
from contextlib import ExitStack
from types import SimpleNamespace

from desktop.tests.helper_source_module import load_helper_with_sources


helper = load_helper_with_sources(module_name="helper_nm_vpn_addresses")
UUID = "12345678-1234-4234-8234-123456789abc"
OTHER = "12345678-1234-4234-8234-123456789abd"
ACTIVE_PATH = "/org/freedesktop/NetworkManager/ActiveConnection/7"


def interface(name, *addresses):
    return {"ifname": name, "addr_info": [{"local": address} for address in addresses]}


class NetworkManagerVpnAddressTest(unittest.TestCase):
    def test_device_field_of_nested_vpn_does_not_prove_ownership(self):
        profiles = [(UUID, "vpn", "tun0")]
        systemd = {"unit": "openvpn-client@office.service", "device": "tun0"}
        with mock.patch.object(helper, "active_network_manager_vpns", return_value=profiles), \
                mock.patch.object(helper, "network_manager_vpn_by_address", return_value=None), \
                mock.patch.object(helper, "openvpn_unit_for_device", return_value=(systemd, None)), \
                mock.patch.object(helper.subprocess, "run") as run:
            self.assertIsNone(helper.network_manager_vpn_for_device("tun0"))
            self.assertEqual(("systemd-openvpn", systemd, None, "confirmed"),
                             helper.recognize_vpn_handover("tun0", "openvpn uid=0"))
            with self.assertRaisesRegex(helper.HelperError, "changed before handover"):
                helper.disconnect_network_manager_vpn(UUID, "tun0", "vpn")
            run.assert_not_called()

    def test_nested_vpn_uses_verified_tunnel_identity(self):
        profiles = [(UUID, "vpn", "tun0"), (OTHER, "vpn", "wlan0")]
        verified = (OTHER, "vpn", "tun0")
        with mock.patch.object(helper, "active_network_manager_vpns", return_value=profiles), \
                mock.patch.object(helper, "network_manager_vpn_by_address", return_value=verified), \
                mock.patch.object(helper, "openvpn_unit_for_device", return_value=None):
            self.assertEqual(verified, helper.network_manager_vpn_for_device("tun0"))
            self.assertEqual(("network-manager", verified, None, "confirmed"),
                             helper.recognize_vpn_handover("tun0", "openvpn uid=0"))

    def test_nested_vpn_inspection_failure_prevents_handover(self):
        profiles = [(UUID, "vpn", "tun0")]
        with mock.patch.object(helper, "active_network_manager_vpns", return_value=profiles), \
                mock.patch.object(helper, "network_manager_vpn_by_address", side_effect=helper.HelperError("unavailable")), \
                mock.patch.object(helper, "openvpn_unit_for_device", return_value=None):
            self.assertEqual((None, None, None, "unavailable"),
                             helper.recognize_vpn_handover("tun0", "openvpn uid=0"))
            with self.assertRaises(helper.HelperError):
                helper.network_manager_vpn_for_device("tun0")

    def test_restore_keeps_journal_until_generic_vpn_ownership_is_verified(self):
        connection = {"uuid": UUID, "type": "vpn", "device": "tun0"}
        state = {"handoffConnections": [connection]}
        profiles = [(UUID, "vpn", "tun0")]
        with mock.patch.object(helper, "active_network_manager_vpns", return_value=profiles), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=("main", "tun0", None)), \
                mock.patch.object(helper, "network_manager_vpn_by_address",
                                  side_effect=[None, (UUID, "vpn", "tun0")]), \
                mock.patch.object(helper, "write_state") as write, \
                mock.patch.object(helper.subprocess, "run") as run:
            with self.assertRaisesRegex(helper.HelperError, "device could not be verified"):
                helper.restore_network_manager_vpns(state)
            self.assertEqual([connection], state["handoffConnections"])
            write.assert_not_called()
            helper.restore_network_manager_vpns(state)
            self.assertEqual([], state["handoffConnections"])
            write.assert_called_once_with(state)
            run.assert_not_called()

    def test_restore_resolves_current_tunnel_when_nm_reports_parent(self):
        connection = {"uuid": UUID, "type": "vpn", "device": "tun0"}
        profiles = [(UUID, "vpn", "wlan0")]
        with mock.patch.object(helper, "network_manager_vpn_by_address",
                                  return_value=(UUID, "vpn", "tun0")) as verify:
            self.assertTrue(helper.restored_network_manager_device_matches(connection, profiles[0], profiles))
            verify.assert_called_once_with(None, profiles, UUID)

    def test_restore_resolves_renamed_tunnel_only_for_verified_uuid(self):
        active = [(UUID, "vpn", "wlan0"), (OTHER, "vpn", "wlan0")]
        links = [interface("wlan0", "192.168.1.2"), interface("tun9", "10.8.0.2"),
                 interface("tun4", "10.9.0.2")]
        responses = [mock.Mock(returncode=0, stdout=value, stderr=b"")
                     for value in (b"10.8.0.2/24", b"10.9.0.2/24")]
        with mock.patch.object(helper, "query_ip_json", return_value=links), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=("main", "tun9", None)), \
                mock.patch.object(helper, "network_manager_active_path", return_value=ACTIVE_PATH), \
                mock.patch.object(helper, "nm_openvpn_owner_matches", return_value=True) as owner, \
                mock.patch.object(helper.subprocess, "run", side_effect=responses):
            self.assertEqual((UUID, "vpn", "tun9"), helper.network_manager_vpn_by_address(None, active, UUID))
            owner.assert_called_once_with("tun9", ACTIVE_PATH)

        responses = [mock.Mock(returncode=0, stdout=b"10.8.0.2/24", stderr=b"")] * 2
        with mock.patch.object(helper, "query_ip_json", return_value=links), \
                mock.patch.object(helper.subprocess, "run", side_effect=responses), \
                mock.patch.object(helper, "nm_openvpn_owner_matches") as owner:
            self.assertIsNone(helper.network_manager_vpn_by_address(None, active, UUID))
            owner.assert_not_called()

    def test_generic_vpn_is_rechecked_using_active_tunnel_address(self):
        profiles = [(UUID, "vpn", "wlan0")]
        links = [interface("wlan0", "192.168.1.2"), interface("tun0", "10.8.0.2", "fe80::1")]
        response = mock.Mock(returncode=0, stdout=b"10.8.0.2/24\nfe80::1/64\n", stderr=b"")
        with mock.patch.object(helper, "active_network_manager_vpns", return_value=profiles), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=("main", "tun0", None)), \
                mock.patch.object(helper, "query_ip_json", return_value=links), \
                mock.patch.object(helper, "network_manager_active_path", return_value=ACTIVE_PATH), \
                mock.patch.object(helper, "nm_openvpn_owner_matches", return_value=True), \
                mock.patch.object(helper.subprocess, "run", return_value=response) as run:
            self.assertEqual(("network-manager", (UUID, "vpn", "tun0"), None, "confirmed"),
                             helper.recognize_vpn_handover("tun0", None))
            self.assertEqual((UUID, "vpn", "tun0"), helper.network_manager_vpn_for_device("tun0"))
            self.assertEqual([helper.NMCLI_PATH, "--escape", "no", "--get-values", "IP4.ADDRESS,IP6.ADDRESS",
                              "connection", "show", "--active", "uuid", UUID], run.call_args.args[0])

    def test_supported_nm_vpn_profiles_require_matching_tunnel_and_service_identity(self):
        profiles = [(UUID, "vpn", "wlan0")]
        links = [interface("wlan0", "192.168.1.2"), interface("tun0", "10.8.0.2")]
        output = mock.Mock(returncode=0, stdout=b"10.8.0.2/24\n", stderr=b"")
        for validator in ("nm_openvpn_owner_matches", "nm_openconnect_owner_matches", "nm_vpnc_owner_matches"):
            with self.subTest(validator=validator), \
                    mock.patch.object(helper, "query_ip_json", return_value=links), \
                    mock.patch.object(helper, "network_manager_active_path", return_value=ACTIVE_PATH), \
                    mock.patch.object(helper, "network_manager_openvpn_tunnel", return_value=True), \
                    mock.patch.object(helper, "nm_openvpn_owner_matches", return_value=False), \
                    mock.patch.object(helper, "nm_openconnect_owner_matches", return_value=False), \
                    mock.patch.object(helper, "nm_vpnc_owner_matches", return_value=False), \
                    mock.patch.object(helper.subprocess, "run", return_value=output):
                with mock.patch.object(helper, validator, return_value=True):
                    self.assertEqual((UUID, "vpn", "tun0"), helper.network_manager_vpn_by_address(None, profiles))

    def test_ambiguous_or_unusable_address_never_authorizes_handover(self):
        for links, output, profiles in (
            ([interface("tun0", "10.8.0.2"), interface("tun1", "10.8.0.2")], b"10.8.0.2/24\n", [(UUID, "vpn", "wlan0")]),
            ([interface("tun0", "fe80::1")], b"fe80::1/64\n", [(UUID, "vpn", "wlan0")]),
            ([interface("wlan0", "10.8.0.2"), interface("tun0", "10.8.0.3")], b"10.8.0.2/24\n", [(UUID, "vpn", "wlan0")]),
            ([interface("tun0", "10.8.0.2")], b"10.8.0.2/24\n", [(UUID, "vpn", "wlan0"), (OTHER, "vpn", "wlan0")]),
            ([interface("tun0", "10.8.0.2")], b"10.8.0.2/24\n", [(UUID, "vpn", "wlan0"), (UUID, "vpn", "eth0")]),
        ):
            with self.subTest(links=links, profiles=profiles), \
                    mock.patch.object(helper, "describe_tunnel_device", return_value=("main", "tun0", None)), \
                    mock.patch.object(helper, "query_ip_json", return_value=links), \
                    mock.patch.object(helper.subprocess, "run", return_value=mock.Mock(returncode=0, stdout=output, stderr=b"")):
                self.assertIsNone(helper.network_manager_vpn_by_address("tun0", profiles))

    def test_systemd_owned_tunnel_cannot_be_attributed_to_other_nm_profile(self):
        with mock.patch.object(helper, "describe_tunnel_device", return_value=("main", "tun0", "openvpn uid=0")), \
                mock.patch.object(helper, "openvpn_unit_for_device", return_value=({"unit": "openvpn-client@a.service"}, None)), \
                mock.patch.object(helper.subprocess, "run") as run:
            self.assertIsNone(helper.network_manager_vpn_by_address("tun0", [(UUID, "vpn", "wlan0")]))
            run.assert_not_called()

    def test_changed_address_blocks_down(self):
        with mock.patch.object(helper, "active_network_manager_vpns", return_value=[(UUID, "vpn", "wlan0")]), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=("main", "tun0", None)), \
                mock.patch.object(helper, "query_ip_json", return_value=[interface("tun0", "10.8.0.3")]), \
                mock.patch.object(helper.subprocess, "run", return_value=mock.Mock(returncode=0, stdout=b"10.8.0.2/24\n", stderr=b"")) as run:
            with self.assertRaisesRegex(helper.HelperError, "changed before handover"):
                helper.disconnect_network_manager_vpn(UUID, "tun0", "vpn")
            self.assertFalse(any("down" in call.args[0] for call in run.call_args_list))

    def test_disconnect_rechecks_identity_and_only_downs_matching_uuid(self):
        profiles = [(UUID, "vpn", "wlan0")]
        query = mock.Mock(returncode=0, stdout=b"10.8.0.2/24\n", stderr=b"")
        down = mock.Mock(returncode=0, stdout=b"", stderr=b"")
        with mock.patch.object(helper, "active_network_manager_vpns", side_effect=[profiles, []]), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=("main", "tun0", None)), \
                mock.patch.object(helper, "query_ip_json", return_value=[interface("tun0", "10.8.0.2")]), \
                mock.patch.object(helper, "network_manager_active_path", return_value=ACTIVE_PATH), \
                mock.patch.object(helper, "nm_openvpn_owner_matches", return_value=True), \
                mock.patch.object(helper.subprocess, "run", side_effect=[query, down]) as run:
            helper.disconnect_network_manager_vpn(UUID, "tun0", "vpn")
            self.assertEqual([helper.NMCLI_PATH, "connection", "down", "uuid", UUID], run.call_args.args[0])

    def test_unavailable_or_invalid_nm_ip_data_fails_closed(self):
        for result in (mock.Mock(returncode=1, stdout=b"", stderr=b"error"),
                       mock.Mock(returncode=0, stdout=b"not-an-address", stderr=b""),
                       mock.Mock(returncode=0, stdout=b"\xff", stderr=b"")):
            with self.subTest(result=result), \
                    mock.patch.object(helper, "describe_tunnel_device", return_value=("main", "tun0", None)), \
                    mock.patch.object(helper, "query_ip_json", return_value=[interface("tun0", "10.8.0.2")]), \
                    mock.patch.object(helper.subprocess, "run", return_value=result):
                with self.assertRaises(helper.HelperError):
                    helper.network_manager_vpn_by_address("tun0", [(UUID, "vpn", "wlan0")])

    def test_owner_requires_matching_nm_openvpn_process_and_active_path(self):
        command = b"/usr/lib/NetworkManager/nm-openvpn-service\0--bus-name\0org.freedesktop.NetworkManager.openvpn.Connection_7\0"
        with ExitStack() as stack:
            stack.enter_context(mock.patch.object(helper.os.path, "exists", return_value=True))
            owners = stack.enter_context(mock.patch.object(helper, "tunnel_fd_owners", return_value=[(101, 0, "openvpn", 11)]))
            account = stack.enter_context(mock.patch.object(helper.pwd, "getpwnam", return_value=SimpleNamespace(pw_uid=998)))
            stack.enter_context(mock.patch.object(helper, "nm_openvpn_parent", side_effect=lambda pid: {101: 102, 102: 103}.get(pid)))
            stack.enter_context(mock.patch.object(helper, "proc_start_ticks", side_effect=lambda pid: {101: 11, 102: 12, 103: 13}.get(pid)))
            group = stack.enter_context(mock.patch.object(helper, "systemd_control_group", return_value="/system.slice/NetworkManager.service"))
            stack.enter_context(mock.patch.object(helper.os, "readlink", side_effect=lambda path:
                                                 "/usr/sbin/NetworkManager" if "/103/" in path
                                                 else "/usr/lib/NetworkManager/nm-openvpn-service" if "/102/" in path
                                                 else "/usr/sbin/openvpn"))
            stack.enter_context(mock.patch.object(helper.os, "stat", return_value=SimpleNamespace(st_mode=0o100755, st_uid=0)))
            opened = stack.enter_context(mock.patch("builtins.open", mock.mock_open(read_data=command)))
            self.assertTrue(helper.nm_openvpn_owner_matches("tun0", ACTIVE_PATH))
            owners.return_value = [(101, 998, "openvpn", 11)]
            self.assertTrue(helper.nm_openvpn_owner_matches("tun0", ACTIVE_PATH))
            owners.return_value = [(101, 999, "openvpn", 11)]
            self.assertFalse(helper.nm_openvpn_owner_matches("tun0", ACTIVE_PATH))
            account.side_effect = KeyError("nm-openvpn")
            owners.return_value = [(101, 998, "openvpn", 11)]
            self.assertFalse(helper.nm_openvpn_owner_matches("tun0", ACTIVE_PATH))
            account.side_effect = None
            owners.return_value = [(101, 0, "openvpn", 11)]
            self.assertFalse(helper.nm_openvpn_owner_matches("tun0", ACTIVE_PATH.replace("/7", "/8")))
            opened.return_value.read.return_value = command.replace(b"Connection_7", b"Connection_8")
            self.assertFalse(helper.nm_openvpn_owner_matches("tun0", ACTIVE_PATH))
            group.return_value = "/system.slice/custom-openvpn.service"
            self.assertFalse(helper.nm_openvpn_owner_matches("tun0", ACTIVE_PATH))

    def test_nm_openconnect_and_vpnc_require_exact_service_tree_and_active_path(self):
        cases = (
            ("openconnect", helper.nm_openconnect_owner_matches, 998),
            ("vpnc", helper.nm_vpnc_owner_matches, 0),
        )
        for backend, verify, owner_uid in cases:
            plugin_name = "nm-" + backend + "-service"
            bus_name = f"org.freedesktop.NetworkManager.{backend}.Connection_7"
            command = f"/usr/lib/NetworkManager/{plugin_name}\0--bus-name\0{bus_name}\0".encode()
            with self.subTest(backend=backend), ExitStack() as stack:
                stack.enter_context(mock.patch.object(helper.os.path, "exists", return_value=True))
                owners = stack.enter_context(mock.patch.object(
                    helper, "tunnel_fd_owners", return_value=[(101, owner_uid, backend, 11)],
                ))
                stack.enter_context(mock.patch.object(
                    helper, "nm_openvpn_parent", side_effect=lambda pid: {101: 102, 102: 103}.get(pid),
                ))
                stack.enter_context(mock.patch.object(
                    helper, "proc_start_ticks", side_effect=lambda pid: {101: 11, 102: 12, 103: 13}.get(pid),
                ))
                stack.enter_context(mock.patch.object(
                    helper, "systemd_control_group", return_value="/system.slice/NetworkManager.service",
                ))
                stack.enter_context(mock.patch.object(
                    helper.os, "readlink", side_effect=lambda path:
                    "/usr/sbin/NetworkManager" if path == "/proc/103/exe"
                    else f"/usr/lib/NetworkManager/{plugin_name}" if path == "/proc/102/exe"
                    else f"/usr/sbin/{backend}",
                ))
                stack.enter_context(mock.patch.object(
                    helper.os, "stat", return_value=SimpleNamespace(st_mode=0o100755, st_uid=0),
                ))
                if owner_uid != 0:
                    stack.enter_context(mock.patch.object(
                        helper.pwd, "getpwnam", return_value=SimpleNamespace(pw_uid=owner_uid),
                    ))
                stack.enter_context(mock.patch("builtins.open", mock.mock_open(read_data=command)))
                self.assertTrue(verify("tun0", ACTIVE_PATH))
                self.assertFalse(verify("tun0", ACTIVE_PATH.replace("/7", "/8")))
                owners.return_value = [(101, owner_uid, "another-process", 11)]
                self.assertFalse(verify("tun0", ACTIVE_PATH))

    def test_matching_addresses_do_not_authorize_an_unproven_owner(self):
        with mock.patch.object(helper, "describe_tunnel_device", return_value=("main", "tun0", None)), \
                mock.patch.object(helper, "query_ip_json", return_value=[interface("tun0", "10.8.0.2")]), \
                mock.patch.object(helper, "network_manager_active_path", return_value=ACTIVE_PATH), \
                mock.patch.object(helper, "nm_openvpn_owner_matches", return_value=False), \
                mock.patch.object(helper.subprocess, "run", return_value=mock.Mock(returncode=0, stdout=b"10.8.0.2/24\n", stderr=b"")):
            self.assertIsNone(helper.network_manager_vpn_by_address("tun0", [(UUID, "vpn", "wlan0")]))


if __name__ == "__main__":
    unittest.main()
