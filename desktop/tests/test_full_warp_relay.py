"""Full fallback stays bound to an owned WARP interface; no unscoped UDP."""

import ipaddress
import socket
import threading
import unittest
from unittest import mock

from test_singbox_run_mode import helper

LEASE = "11111111-1111-4111-8111-111111111111"
PARENT = "22222222-2222-4222-8222-222222222222"
INTERFACE = "ozero-testwarp"


class FullWarpRelayTest(unittest.TestCase):
    def test_legacy_unscoped_relay_has_no_entry_point(self):
        self.assertFalse(hasattr(helper, "TgwssRelaySession"))
        self.assertFalse(hasattr(helper, "start_tgwss_underlay_routes"))
        with self.assertRaises(helper.HelperError):
            helper.WarpRelaySession(helper.WARP_RELAY_FWMARK, None)
        with self.assertRaises(helper.HelperError):
            helper.WarpRelaySession(helper.FWMARK, mock.Mock())

    def test_full_fallback_opt_in_has_explicit_families_and_is_never_physical(self):
        request = {
            "version": helper.PLAN_VERSION, "mode": "warp-full-egress", "ownerUid": 1000,
            "socketMark": helper.TGWSS_FWMARK, "parentLeaseId": PARENT, "interfaceName": INTERFACE,
            "fullFallback": True, "ipv6Enabled": False,
        }
        self.assertEqual(request, helper.validate_warp_relay_request(request, 1000))
        for invalid in [
            dict(request, fullFallback=False), dict(request, ipv6Enabled=1),
            {key: value for key, value in request.items() if key != "ipv6Enabled"},
            {key: value for key, value in request.items() if key != "fullFallback"},
            {**request, "mode": "tgwss-underlay", "socketMark": helper.FWMARK},
        ]:
            with self.subTest(invalid=invalid), self.assertRaises(helper.HelperError):
                helper.validate_warp_relay_request(invalid, 1000)

    def test_full_journal_owns_both_guarded_defaults_and_preserves_legacy_restricted_state(self):
        plan = helper.planned_tgwss_route_operations(INTERFACE, True, True)
        self.assertEqual([4, 4, 4, 6, 6, 6], [operation["family"] for operation in plan])
        self.assertEqual(["0.0.0.0/0", "::/0"], [
            operation["value"] for operation in plan if operation["kind"] == "tgwss_target_route"
        ])
        state = {
            "version": helper.STATE_VERSION, "mode": "tgwss-warp-egress", "uuid": LEASE,
            "uid": 1000, "phase": "active", "interfaceName": INTERFACE, "parentUuid": PARENT,
            "pid": 42, "startTicks": 21, "linkIndex": 7, "applied": plan,
            "fullFallback": True, "ipv6Enabled": True,
        }
        self.assertEqual(state, helper.validate_tgwss_underlay_state(state, LEASE))
        for invalid in [dict(state, ipv6Enabled=False), dict(state, applied=plan[:-1]), dict(state, fullFallback=False)]:
            with self.assertRaises(helper.HelperError):
                helper.validate_tgwss_underlay_state(invalid, LEASE)
        old = {key: value for key, value in state.items() if key not in {"fullFallback", "ipv6Enabled"}}
        old["applied"] = helper.planned_tgwss_route_operations(INTERFACE)
        self.assertEqual(old, helper.validate_tgwss_underlay_state(old, LEASE))

    def test_only_exact_owned_mark_rule_can_coexist_with_policy_tun(self):
        state = {"ipv6Enabled": True, "applied": [
            {"kind": "tgwss_mark_rule", "family": 4}, {"kind": "tgwss_mark_rule", "family": 6},
        ]}
        rule = {"priority": helper.TGWSS_MARK_PRIORITY, "src": "all", "fwmark": "0x1b7", "table": helper.TGWSS_ROUTE_TABLE}
        self.assertTrue(helper.owned_tgwss_mark_rule(rule, 4, state))
        self.assertTrue(helper.owned_tgwss_mark_rule(rule, 6, state))
        self.assertFalse(helper.owned_tgwss_mark_rule(rule, 6, dict(state, ipv6Enabled=False)))
        for invalid in [dict(rule, fwmask="0xff"), dict(rule, fwmark="0x1b6"), dict(rule, src="192.0.2.1"),
                        dict(rule, table=254), dict(rule, dst="0.0.0.0/0"), dict(rule, flags=["not"])]:
            self.assertFalse(helper.owned_tgwss_mark_rule(invalid, 4, state), invalid)

    def test_public_numeric_addresses_only_and_family_is_explicit(self):
        ipv4 = helper.WarpRelayScope(INTERFACE, 7, False)
        both = helper.WarpRelayScope(INTERFACE, 7, True)
        self.assertTrue(ipv4.allows("1.1.1.1", 53))
        self.assertFalse(ipv4.allows("2606:4700:4700::1111", 443))
        self.assertTrue(both.allows("2606:4700:4700::1111", 443))
        for address in ["127.0.0.1", "192.168.1.1", "0.0.0.0", "224.0.0.1", "localhost",
                        "::1", "fe80::1", "ff02::1", "::ffff:1.1.1.1"]:
            self.assertFalse(both.allows(address, 443), address)
        self.assertFalse(both.allows("1.1.1.1", 0))
        self.assertFalse(both.allows("1.1.1.1", 65536))
        self.assertFalse(helper.warp_relay_destination_allowed("8.8.8.8", 53, helper.FWMARK, both))
        self.assertTrue(helper.warp_relay_destination_allowed("8.8.8.8", 53, helper.TGWSS_FWMARK, both))

    def test_every_scoped_socket_binds_actual_interface_and_mark_or_closes(self):
        scope = helper.WarpRelayScope(INTERFACE, 7, False)
        connection = mock.Mock()
        with mock.patch.object(helper, "tunnel_link_matches", side_effect=[True, True]):
            scope.bind(connection)
        self.assertEqual([
            mock.call(socket.SOL_SOCKET, getattr(socket, "SO_BINDTODEVICE", 25), INTERFACE.encode() + b"\x00"),
            mock.call(socket.SOL_SOCKET, helper.SO_MARK, helper.TGWSS_FWMARK),
        ], connection.setsockopt.call_args_list)
        with mock.patch.object(helper, "tunnel_link_matches", return_value=False), \
                self.assertRaises(helper.HelperError):
            scope.bind(connection)
        for invalid in [[{"dev": "eth0"}], [{"dev": INTERFACE, "type": "local"}], []]:
            with mock.patch.object(helper, "query_ip_json", return_value=invalid), self.assertRaises(helper.HelperError):
                scope.verify_destination_route("1.1.1.1")
        with mock.patch.object(helper, "query_ip_json", return_value=[{"dev": INTERFACE}]):
            scope.verify_destination_route("1.1.1.1")

    def test_udp_protocol_numeric_framing_rejects_fragments_domain_and_bad_length(self):
        for family, host in [(socket.AF_INET, "1.1.1.1"), (socket.AF_INET6, "2606:4700:4700::1111")]:
            frame = helper.encode_warp_udp_frame(family, host, 53, b"data")
            self.assertEqual((family, str(ipaddress.ip_address(host)), 53, b"data"), helper.decode_warp_udp_frame(frame))
            self.assertIsNone(helper.decode_warp_udp_frame(frame[:2] + b"\x01" + frame[3:]))
            self.assertIsNone(helper.decode_warp_udp_frame(frame[:3] + b"\x03" + frame[4:]))
            self.assertIsNone(helper.decode_warp_udp_frame(frame[:7]))

    def test_udp_relay_reuses_bounded_slots_without_accepting_evicted_replies(self):
        scope = mock.Mock()
        scope.allows.return_value = True
        closing = threading.Event()
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
            listener.bind(("127.0.0.1", 0))
            listener.listen()
            control = socket.create_connection(listener.getsockname(), timeout=2)
            server, _ = listener.accept()
        thread = threading.Thread(target=helper.relay_warp_udp_association,
                                  args=(server, 0, scope, closing, set()), daemon=True)
        with mock.patch.object(helper, "WARP_UDP_MAX_DESTINATIONS", 2):
            thread.start()
            try:
                control.settimeout(2)
                reply = helper.read_socks_exact(control, 10)
                endpoint = ("127.0.0.1", int.from_bytes(reply[-2:], "big"))
                with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as client, \
                     socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as first, \
                     socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as second, \
                     socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as third:
                    for peer in (client, first, second, third):
                        peer.bind(("127.0.0.1", 0))
                        peer.settimeout(2)
                    def send(peer):
                        client.sendto(helper.encode_warp_udp_frame(
                            socket.AF_INET, "127.0.0.1", peer.getsockname()[1], b"payload"), endpoint)
                        body, source = peer.recvfrom(100)
                        self.assertEqual(b"payload", body)
                        return source
                    first_source = send(first)
                    send(second)
                    third_source = send(third)
                    first.sendto(b"evicted", first_source)
                    third.sendto(b"active", third_source)
                    frame, _ = client.recvfrom(100)
                    self.assertEqual((socket.AF_INET, "127.0.0.1", third.getsockname()[1], b"active"),
                                     helper.decode_warp_udp_frame(frame))
                    client.settimeout(0.1)
                    with self.assertRaises(socket.timeout):
                        client.recvfrom(100)
                    send(first)
                    self.assertEqual(4, scope.verify_destination_route.call_count)
            finally:
                control.close()
                closing.set()
                thread.join(2)
                server.close()
        self.assertFalse(thread.is_alive())

    def test_real_udp_control_pins_source_port_and_relays_only_requested_peer(self):
        # Loopback-only protocol fixture; real device-bound routing is covered
        # independently by the isolated native CI smoke.
        scope = mock.Mock()
        scope.allows.side_effect = lambda host, port: host == "127.0.0.1" and 1 <= port <= 65535
        stopping = threading.Event()
        session = helper.WarpRelaySession(helper.TGWSS_FWMARK, scope)
        session.monitor(lambda _: None, stopping)
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as echo, \
                socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as client, \
                socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as wrong:
            echo.bind(("127.0.0.1", 0))
            echo.settimeout(2)
            client.bind(("127.0.0.1", 0))
            client.settimeout(2)
            wrong.bind(("127.0.0.1", 0))
            with socket.create_connection(("127.0.0.1", session.port), timeout=2) as control:
                control.sendall(b"\x05\x01\x02")
                self.assertEqual(b"\x05\x02", helper.read_socks_exact(control, 2))
                token = bytes(session.token_bytes)
                control.sendall(b"\x01\x0bozero-relay" + bytes((len(token),)) + token)
                self.assertEqual(b"\x01\x00", helper.read_socks_exact(control, 2))
                control.sendall(b"\x05\x03\x00\x01\x7f\x00\x00\x01" + client.getsockname()[1].to_bytes(2, "big"))
                answer = helper.read_socks_exact(control, 10)
                self.assertEqual(b"\x05\x00\x00\x01\x7f\x00\x00\x01", answer[:8])
                endpoint = ("127.0.0.1", int.from_bytes(answer[-2:], "big"))
                target_port = echo.getsockname()[1]
                frame = helper.encode_warp_udp_frame(socket.AF_INET, "127.0.0.1", target_port, b"sent")
                wrong.sendto(helper.encode_warp_udp_frame(socket.AF_INET, "127.0.0.1", target_port, b"wrong"), endpoint)
                client.sendto(frame, endpoint)
                payload, source = echo.recvfrom(100)
                self.assertEqual(b"sent", payload)
                echo.sendto(b"reply", source)
                response, source = client.recvfrom(100)
                self.assertEqual(endpoint, source)
                self.assertEqual((socket.AF_INET, "127.0.0.1", target_port, b"reply"),
                                 helper.decode_warp_udp_frame(response))
                scope.bind.assert_called_once()
        stopping.set()
        session.close()


if __name__ == "__main__":
    unittest.main()
