import base64
import socket
import struct
import subprocess
import unittest
from unittest import mock

from smoke_tgwss_underlay import (
    DifferentialRouteGate,
    connect_via_socks,
    classify_tcp_packet,
    parse_helper_ready,
    probe_marked_tcp,
    probe_unmarked_tcp,
    resolve_endpoints,
    tcp_state_name,
    validate_websocket_response,
)


class TgwssUnderlaySmokeDiagnosticsTest(unittest.TestCase):
    def test_route_gate_limits_unmarked_destination_block_to_local_output(self):
        ip_calls = []
        firewall_calls = []
        firewall_rules = []

        def fake_iproute(*arguments, check=True):
            ip_calls.append(arguments)
            if arguments[:2] == ("rule", "show"):
                return subprocess.CompletedProcess(["ip"], 0, "0: lookup local\n32766: lookup main\n", "")
            if arguments[:2] == ("route", "get") and "mark" in arguments:
                return subprocess.CompletedProcess(["ip"], 0, "default dev eth0\n", "")
            return subprocess.CompletedProcess(["ip"], 0, "", "")

        def fake_iptables(*arguments, check=True):
            firewall_calls.append(arguments)
            if arguments[:2] == ("-S", "OUTPUT"):
                return subprocess.CompletedProcess(["iptables"], 0, "\n".join(firewall_rules), "")
            if arguments[:2] == ("-I", "OUTPUT"):
                firewall_rules.insert(0, "-A OUTPUT " + " ".join(arguments[3:]))
                return subprocess.CompletedProcess(["iptables"], 0, "", "")
            if arguments[:2] == ("-C", "OUTPUT"):
                expected = "-A OUTPUT " + " ".join(arguments[2:])
                return subprocess.CompletedProcess(["iptables"], 0 if expected in firewall_rules else 1, "", "")
            return subprocess.CompletedProcess(["iptables"], 0, "", "")

        gate = object.__new__(DifferentialRouteGate)
        gate.addresses = ["149.154.175.209"]
        gate.mark_priority = 12_000
        gate.rule_entries = []
        gate.firewall_rules = []
        gate.firewall_prefix = "ozero-test"
        gate.closed = False
        with (
            mock.patch("smoke_tgwss_underlay.iproute", side_effect=fake_iproute),
            mock.patch("smoke_tgwss_underlay.iptables", side_effect=fake_iptables),
        ):
            gate.install()

        self.assertEqual(len(gate.firewall_rules), 1)
        comment, unmarked_rule = gate.firewall_rules[0]
        self.assertEqual(comment, "ozero-test-1")
        self.assertEqual(unmarked_rule[:2], ["-d", "149.154.175.209/32"])
        self.assertIn("--mark", unmarked_rule)
        self.assertEqual(unmarked_rule[unmarked_rule.index("--mark") + 1], "438/0xffffffff")
        self.assertEqual(unmarked_rule[-3:], ["REJECT", "--reject-with", "icmp-host-unreachable"])
        self.assertNotIn("-p", unmarked_rule)
        self.assertNotIn("--dport", unmarked_rule)
        self.assertFalse(any("iif" in call for call in ip_calls if call[:2] == ("rule", "add")))
        self.assertTrue(any(call[:2] == ("-I", "OUTPUT") for call in firewall_calls))

    def test_unmarked_baseline_probe_runs_without_setting_a_socket_mark(self):
        probe = mock.MagicMock()
        socket_context = mock.MagicMock()
        socket_context.__enter__.return_value = probe

        with mock.patch("smoke_tgwss_underlay.socket.socket", return_value=socket_context):
            self.assertEqual(probe_unmarked_tcp("149.154.175.209"), "TCP connected")

        probe.setsockopt.assert_not_called()
        probe.connect.assert_called_once_with(("149.154.175.209", 443))

    def test_unmarked_baseline_probe_reports_external_tcp_timeout(self):
        probe = mock.MagicMock()
        socket_context = mock.MagicMock()
        socket_context.__enter__.return_value = probe
        probe.connect.side_effect = TimeoutError()

        with mock.patch("smoke_tgwss_underlay.socket.socket", return_value=socket_context):
            self.assertEqual(probe_unmarked_tcp("149.154.175.209"), "TimeoutError (no errno)")

    def test_marked_tcp_preflight_sets_the_production_mark_before_connect(self):
        events = []
        probe = mock.MagicMock()
        socket_context = mock.MagicMock()
        socket_context.__enter__.return_value = probe
        probe.getsockopt.side_effect = lambda level, option, *args: (
            438 if option == 36 else bytes([2]) + bytes(103)
        )
        probe.getsockname.return_value = ("192.0.2.10", 45678)
        probe.setsockopt.side_effect = lambda *args: events.append(("setsockopt", *args))
        probe.connect.side_effect = lambda *args: events.append(("connect", *args))
        route = subprocess.CompletedProcess(["ip"], 0, "default dev eth0 src 192.0.2.10\n", "")

        with (
            mock.patch("smoke_tgwss_underlay.socket.socket", return_value=socket_context),
            mock.patch("smoke_tgwss_underlay.iproute", return_value=route) as route_lookup,
            mock.patch("smoke_tgwss_underlay.TcpPacketTrace") as packet_trace,
        ):
            packet_trace.return_value.summary = "TCP packets=out_syn:1,in_syn_ack:1"
            result = probe_marked_tcp("149.154.175.209")

        self.assertEqual(events[0], ("setsockopt", mock.ANY, 36, 438))
        probe.bind.assert_called_once_with(("192.0.2.10", 0))
        packet_trace.return_value.set_local_port.assert_called_once_with(45678)
        self.assertEqual(events[1], ("connect", ("149.154.175.209", 443)))
        self.assertIn("mark=438", result)
        self.assertIn("route=default dev eth0 src 192.0.2.10", result)
        self.assertIn("TCP packets=out_syn:1,in_syn_ack:1", result)
        self.assertIn("reverse_path_route=default dev eth0 src 192.0.2.10", result)
        self.assertIn("ip_reverse_path_filter=", result)
        self.assertIn(
            mock.call(
                "route", "get", "149.154.175.209", "from", "192.0.2.10", "iif", "eth0",
                "mark", "0", "ipproto", "tcp", "sport", "45678", "dport", "443", check=False,
            ),
            route_lookup.call_args_list,
        )

    def test_marked_tcp_preflight_reports_the_connect_timeout_stage(self):
        probe = mock.MagicMock()
        socket_context = mock.MagicMock()
        socket_context.__enter__.return_value = probe
        probe.getsockopt.side_effect = lambda level, option, *args: (
            438 if option == 36 else bytes([2]) + bytes(103)
        )
        probe.getsockname.return_value = ("192.0.2.10", 45678)
        probe.connect.side_effect = TimeoutError()
        route = subprocess.CompletedProcess(["ip"], 0, "default dev eth0 src 192.0.2.10\n", "")

        with (
            mock.patch("smoke_tgwss_underlay.socket.socket", return_value=socket_context),
            mock.patch("smoke_tgwss_underlay.iproute", return_value=route),
            mock.patch("smoke_tgwss_underlay.TcpPacketTrace") as packet_trace,
        ):
            packet_trace.return_value.summary = "TCP packets=out_syn:3,in_syn_ack:0"
            result = probe_marked_tcp("149.154.175.209")

        self.assertIn("TimeoutError (no errno)", result)
        self.assertIn("mark=438", result)
        self.assertIn("TCP packets=out_syn:3,in_syn_ack:0", result)

    def test_packet_classifier_reports_syn_and_syn_ack_without_retaining_payload(self):
        endpoint = "149.154.175.209"
        local = "192.0.2.10"

        def ethernet_tcp(source, destination, source_port, destination_port, flags):
            ethernet = b"\x00" * 12 + b"\x08\x00"
            ipv4 = struct.pack(
                "!BBHHHBBH4s4s",
                0x45,
                0,
                40,
                0,
                0,
                64,
                socket.IPPROTO_TCP,
                0,
                socket.inet_aton(source),
                socket.inet_aton(destination),
            )
            tcp = struct.pack("!HHLLBBHHH", source_port, destination_port, 0, 0, 0x50, flags, 0, 0, 0)
            return ethernet + ipv4 + tcp

        syn = ethernet_tcp(local, endpoint, 45678, 443, 0x02)
        syn_ack = ethernet_tcp(endpoint, local, 443, 45678, 0x12)
        ack = ethernet_tcp(local, endpoint, 45678, 443, 0x10)
        unrelated_syn_ack = ethernet_tcp(endpoint, local, 443, 45679, 0x12)
        self.assertEqual(classify_tcp_packet(syn, endpoint, local, 45678), "out_syn")
        self.assertEqual(classify_tcp_packet(syn_ack, endpoint, local, 45678), "in_syn_ack")
        self.assertEqual(classify_tcp_packet(ack, endpoint, local, 45678), "out_ack")
        self.assertIsNone(classify_tcp_packet(unrelated_syn_ack, endpoint, local, 45678))
        wrong_local_address = ethernet_tcp(endpoint, "192.0.2.11", 443, 45678, 0x12)
        self.assertIsNone(classify_tcp_packet(wrong_local_address, endpoint, local, 45678))

    def test_tcp_info_states_use_linux_tcp_state_values(self):
        self.assertEqual(tcp_state_name(1), "ESTABLISHED")
        self.assertEqual(tcp_state_name(2), "SYN_SENT")
        self.assertEqual(tcp_state_name(3), "SYN_RECV")

    def test_resolves_documented_aliases_to_distinct_tls_host_endpoints(self):
        records = {
            "kws1.web.telegram.org": "149.154.174.100",
            "pluto.web.telegram.org": "149.154.175.209",
            "pluto-1.web.telegram.org": "149.154.175.209",
        }

        def resolve(host, _port, **_kwargs):
            return [(None, None, None, None, (records[host], 443))]

        with mock.patch("smoke_tgwss_underlay.socket.getaddrinfo", side_effect=resolve):
            self.assertEqual(resolve_endpoints(tuple(records)), [
                ("kws1.web.telegram.org", "149.154.174.100"),
                ("pluto.web.telegram.org", "149.154.175.209"),
                ("pluto-1.web.telegram.org", "149.154.175.209"),
            ])

    def test_endpoint_resolution_uses_available_aliases_and_fails_if_all_dns_fails(self):
        def partial_resolution(host, _port, **_kwargs):
            if host == "kws1.web.telegram.org":
                raise OSError("temporary resolver failure")
            return [(None, None, None, None, ("149.154.175.209", 443))]

        with mock.patch("smoke_tgwss_underlay.socket.getaddrinfo", side_effect=partial_resolution):
            self.assertEqual(resolve_endpoints(("kws1.web.telegram.org", "pluto.web.telegram.org")), [
                ("pluto.web.telegram.org", "149.154.175.209")
            ])

        with mock.patch("smoke_tgwss_underlay.socket.getaddrinfo", side_effect=OSError("DNS unavailable")):
            with self.assertRaisesRegex(RuntimeError, "Could not resolve a Telegram TGWSS endpoint"):
                resolve_endpoints(("kws1.web.telegram.org", "pluto.web.telegram.org"))

    def test_socks_connect_error_reports_endpoint_and_reply_code(self):
        connection = mock.MagicMock()
        connection.recv.side_effect = [b"\x05\x02", b"\x01\x00", b"\x05\x05\x00\x01"]
        with mock.patch("smoke_tgwss_underlay.socket.create_connection", return_value=connection):
            with self.assertRaisesRegex(RuntimeError, r"149\.154\.174\.100 with SOCKS reply 5"):
                connect_via_socks(43210, bytearray(b"A" * 32), "149.154.174.100")

    def test_route_gate_cleanup_removes_only_exact_owned_output_rule(self):
        gate = object.__new__(DifferentialRouteGate)
        gate.mark_priority = 12_000
        gate.rule_entries = []
        comment = "ozero-tgwss-owned-1"
        rule = [
            "-d", "149.154.175.209/32", "-m", "mark", "!", "--mark", "438/0xffffffff",
            "-m", "comment", "--comment", comment, "-j", "REJECT", "--reject-with",
            "icmp-host-unreachable",
        ]
        gate.firewall_rules = [(comment, rule)]
        gate.closed = False
        current_rules = ["-A OUTPUT " + " ".join(rule)]
        deleted = []

        def fake_iptables(*arguments, check=True):
            if arguments[:2] == ("-S", "OUTPUT"):
                return subprocess.CompletedProcess(["iptables"], 0, "\n".join(current_rules), "")
            if arguments[:2] == ("-C", "OUTPUT"):
                expected = "-A OUTPUT " + " ".join(arguments[2:])
                return subprocess.CompletedProcess(["iptables"], 0 if expected in current_rules else 1, "", "")
            if arguments[:2] == ("-D", "OUTPUT"):
                deleted.append(arguments)
                expected = "-A OUTPUT " + " ".join(arguments[2:])
                current_rules.remove(expected)
                return subprocess.CompletedProcess(["iptables"], 0, "", "")
            raise AssertionError(arguments)

        with (
            mock.patch("smoke_tgwss_underlay.iproute", return_value=subprocess.CompletedProcess(["ip"], 0, "", "")),
            mock.patch("smoke_tgwss_underlay.iptables", side_effect=fake_iptables),
        ):
            gate.close()
        self.assertEqual(len(deleted), 1)
        self.assertEqual(current_rules, [])

    def test_route_gate_cleanup_fails_closed_if_owned_firewall_rule_changed(self):
        gate = object.__new__(DifferentialRouteGate)
        gate.mark_priority = 12_000
        gate.rule_entries = []
        comment = "ozero-tgwss-owned-1"
        rule = ["-d", "149.154.175.209/32", "-m", "comment", "--comment", comment, "-j", "REJECT"]
        gate.firewall_rules = [(comment, rule)]
        gate.closed = False
        current_rules = ["-A OUTPUT -d 149.154.175.209/32 -m comment --comment " + comment + " -j ACCEPT"]
        deleted = []

        def fake_iptables(*arguments, check=True):
            if arguments[:2] == ("-S", "OUTPUT"):
                return subprocess.CompletedProcess(["iptables"], 0, "\n".join(current_rules), "")
            if arguments[:2] == ("-C", "OUTPUT"):
                return subprocess.CompletedProcess(["iptables"], 1, "", "")
            if arguments[:2] == ("-D", "OUTPUT"):
                deleted.append(arguments)
                return subprocess.CompletedProcess(["iptables"], 0, "", "")
            raise AssertionError(arguments)

        with (
            mock.patch("smoke_tgwss_underlay.iproute", return_value=subprocess.CompletedProcess(["ip"], 0, "", "")),
            mock.patch("smoke_tgwss_underlay.iptables", side_effect=fake_iptables),
        ):
            with self.assertRaisesRegex(RuntimeError, "Could not clean the temporary Telegram route gate"):
                gate.close()
        self.assertEqual(deleted, [])

    def test_valid_readiness_returns_a_32_byte_session_token(self):
        expected = bytes(range(32))
        encoded = base64.urlsafe_b64encode(expected).decode("ascii").rstrip("=")

        port, token = parse_helper_ready({"ready": "READY", "port": 4321, "token": encoded})

        self.assertEqual(port, 4321)
        self.assertEqual(bytes(token), expected)
        token[:] = b"\x00" * len(token)

    def test_invalid_readiness_does_not_echo_a_session_token(self):
        token = "session-token-must-not-be-logged"

        with self.assertRaises(RuntimeError) as failure:
            parse_helper_ready({"ready": "READY", "port": 4321, "token": token, "extra": "field"})

        self.assertNotIn(token, str(failure.exception))

    def test_invalid_port_or_token_uses_a_bounded_safe_error(self):
        for result in (
            {"ready": "READY", "port": "invalid", "token": "token-material"},
            {"ready": "READY", "port": 0, "token": "token-material"},
        ):
            with self.subTest(result=result):
                with self.assertRaises(RuntimeError) as failure:
                    parse_helper_ready(result)
                self.assertNotIn("token-material", str(failure.exception))


class TgwssWebSocketResponseTest(unittest.TestCase):
    def test_requires_the_rfc_websocket_accept_value_and_binary_protocol(self):
        key = "dGhlIHNhbXBsZSBub25jZQ=="
        response = (
            "HTTP/1.1 101 Switching Protocols\r\n"
            "Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n"
            "Sec-WebSocket-Protocol: binary\r\n\r\n"
        ).encode("ascii")

        self.assertEqual(validate_websocket_response(response, key), "HTTP/1.1 101 Switching Protocols")

    def test_rejects_missing_or_incorrect_websocket_accept(self):
        key = "dGhlIHNhbXBsZSBub25jZQ=="
        response = (
            "HTTP/1.1 101 Switching Protocols\r\n"
            "Sec-WebSocket-Accept: wrong\r\n"
            "Sec-WebSocket-Protocol: binary\r\n\r\n"
        ).encode("ascii")

        with self.assertRaisesRegex(RuntimeError, "accept value"):
            validate_websocket_response(response, key)

    def test_rejects_a_non_binary_websocket_subprotocol(self):
        key = "dGhlIHNhbXBsZSBub25jZQ=="
        response = (
            "HTTP/1.1 101 Switching Protocols\r\n"
            "Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n"
            "Sec-WebSocket-Protocol: other\r\n\r\n"
        ).encode("ascii")

        with self.assertRaisesRegex(RuntimeError, "binary protocol"):
            validate_websocket_response(response, key)


if __name__ == "__main__":
    unittest.main()
