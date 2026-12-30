import contextlib
import io
import json
import os
import runpy
import socket
import struct
import tempfile
import threading
from pathlib import Path
import unittest
from unittest import mock


smoke = runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_urnetwork_fixture_https.py")))


def ipv4(source="10.88.0.2", destination="203.0.113.20"):
    packet = bytearray(20)
    packet[0] = 0x45
    packet[2:4] = len(packet).to_bytes(2, "big")
    packet[12:16] = socket.inet_aton(source)
    packet[16:20] = socket.inet_aton(destination)
    return bytes(packet)


def ipv6_control(kind, source="fe80::1", destination="ff02::2", hop=255, options=b"", body=b"\0" * 4):
    icmp = bytes([kind, 0, 0, 0]) + body
    protocol = 0 if options else 58
    payload = options + icmp
    return struct.pack("!IHBB16s16s", 6 << 28, len(payload), protocol, hop,
                       socket.inet_pton(socket.AF_INET6, source),
                       socket.inet_pton(socket.AF_INET6, destination)) + payload


class UrnetworkFixtureHttpsTest(unittest.TestCase):
    def test_runner_egress_reports_safe_timeout_and_actual_eof_side(self):
        output = io.StringIO()
        with mock.patch.object(smoke["proxy"], "delayed_egress", side_effect=TimeoutError("secret")) as runner, \
                contextlib.redirect_stdout(output), self.assertRaises(TimeoutError):
            smoke["delayed_egress"]("1", "2")
        runner.assert_called_once_with("1", "2", observe=smoke["observe_egress"])
        self.assertEqual("OZERO_URNETWORK_FIXTURE_EGRESS=timeout\n", output.getvalue())
        output = io.StringIO()
        channel, remote = mock.Mock(), mock.Mock()
        channel.recv.return_value = b""
        with contextlib.redirect_stdout(output):
            wrapped = smoke["observe_egress"](channel, "channel")
            self.assertEqual(b"", wrapped.recv(1))
            wrapped = smoke["observe_egress"](remote, "remote")
            remote.recv.side_effect = TimeoutError("secret")
            with self.assertRaises(TimeoutError):
                wrapped.recv(1)
            remote.recv.side_effect = None
            remote.recv.return_value = b""
            self.assertEqual(b"", wrapped.recv(1))
            wrapped.sendall(b"secret")
        remote.sendall.assert_called_once_with(b"secret")
        self.assertEqual("OZERO_URNETWORK_FIXTURE_EGRESS=channel_eof\n"
                         "OZERO_URNETWORK_FIXTURE_EGRESS=remote_eof\n", output.getvalue())

    def test_underlay_mtu_carries_a_full_tun_packet_without_fragmentation(self):
        self.assertGreaterEqual(smoke["UNDERLAY_MTU"], smoke["TUN_MTU"] + 20 + 8)
        calls = []

        def run_ip(namespace, *arguments):
            calls.append((namespace, arguments))
            if arguments[:3] == ("-j", "link", "show"):
                return json.dumps([{"ifname": arguments[-1], "mtu": smoke["UNDERLAY_MTU"]}])
            return ""

        with mock.patch.object(smoke["lab"].deb, "run_ip", side_effect=run_ip):
            smoke["prepare_underlay_mtu"]("client", "peer")
        self.assertEqual(
            [
                ("client", ("link", "set", "dev", "lab0", "mtu", "1600")),
                ("client", ("-j", "link", "show", "dev", "lab0")),
                ("peer", ("link", "set", "dev", "lab1", "mtu", "1600")),
                ("peer", ("-j", "link", "show", "dev", "lab1")),
            ], calls,
        )
        validate = smoke["require_link_mtu"]
        validate('[{"ifname":"lab0","mtu":1600}]', "lab0", 1528, exact=1600)
        for document in (
            '[{"ifname":"lab0","mtu":1527}]',
            '[{"ifname":"lab0","mtu":true}]',
            '[{"ifname":"lab1","mtu":1600}]',
            '[]',
        ):
            with self.subTest(document=document), self.assertRaises(RuntimeError):
                validate(document, "lab0", 1528, exact=1600)

    def test_safe_client_progress_requires_in_order_known_stages(self):
        stage = smoke["safe_client_stage"]
        self.assertEqual("not_started", stage(""))
        self.assertEqual("connect", stage("connect\n"))
        self.assertEqual("tls", stage("connect\ntls\n"))
        self.assertEqual("http", stage("connect\ntls\nhttp\n"))
        self.assertEqual("http_sent", stage("connect\ntls\nhttp\nhttp_sent\n"))
        self.assertEqual("http_response", stage("connect\ntls\nhttp\nhttp_sent\nhttp_response\n"))
        for data in ("http\n", "connect\nconnect\n", "connect\nprivate.example\n", "x" * 1025):
            self.assertEqual("invalid", stage(data))

    def test_client_failure_categories_do_not_expose_exception_messages(self):
        classify = smoke["client_failure_category"]
        self.assertEqual("timeout", classify(TimeoutError("private")))
        self.assertEqual("eof", classify(EOFError("private")))
        self.assertEqual("http", classify(smoke["http"].client.BadStatusLine("private")))
        self.assertEqual("io", classify(OSError("private")))
        self.assertEqual("other", classify(RuntimeError("private")))

    def test_peer_diagnostics_use_unlinked_fd_and_only_safe_categories(self):
        event = smoke["write_peer_event"]
        events = smoke["safe_peer_events"]
        output = io.StringIO()
        with tempfile.TemporaryFile(mode="w+b") as stream:
            event(stream.fileno(), "channel_address")
            event(stream.fileno(), "OZERO_URNETWORK_FIXTURE_PUMP_ERROR=unexpected_ipv4")
            event(stream.fileno(), "secret.example")
            cursor = os.lseek(stream.fileno(), 0, os.SEEK_CUR)
            with contextlib.redirect_stdout(output):
                smoke["report_peer_events"](stream, "OZERO_URNETWORK_FIXTURE_PUMP_ERROR=unexpected_ipv4\n")
            self.assertEqual(cursor, os.lseek(stream.fileno(), 0, os.SEEK_CUR))
        lines = output.getvalue().splitlines()
        self.assertEqual([
            "OZERO_URNETWORK_FIXTURE_PEER_STAGE=channel_address",
            "OZERO_URNETWORK_FIXTURE_PUMP_ERROR=unexpected_ipv4",
        ], lines)
        self.assertEqual([], events("x" * 4097))
        event(-1, "channel_handoff")  # diagnostic I/O failure must not fail the transport

    def test_relay_diagnostics_are_bounded_and_do_not_record_payloads(self):
        stream = mock.Mock()
        stream.recv.side_effect = [b"private", b"more", b"third", b"fourth", b"fifth", b""]
        stream.fileno.return_value = 17
        events = []
        observed = smoke["ObservedRelayStream"](stream, "client", events.append)
        self.assertEqual(17, observed.fileno())
        for expected in (b"private", b"more", b"third", b"fourth", b"fifth", b""):
            self.assertEqual(expected, observed.recv(16384))
        observed.sendall(b"secret")
        stream.sendall.assert_called_once_with(b"secret")
        self.assertEqual(["relay_client_recv_1", "relay_client_recv_2", "relay_client_recv_3",
                          "relay_client_recv_4", "relay_client_eof", "relay_client_sent_1"], events)
        self.assertEqual(events, smoke["safe_peer_events"]("\n".join(events) + "\nprivate"))
        self.assertEqual([], smoke["safe_peer_events"]("relay_client_recv_5\nrelay_secret_recv_1"))
        stream.sendall.side_effect = OSError("private")
        with self.assertRaises(OSError):
            observed.sendall(b"secret")
        self.assertEqual("relay_client_sent_failed", events[-1])

    def test_observed_relay_forwards_data_and_preserves_eof(self):
        client, channel = mock.Mock(), mock.Mock()
        client.recv.side_effect = [b"encrypted traffic", b""]
        channel.recv.return_value = b""
        events = []
        left = smoke["ObservedRelayStream"](client, "client", events.append)
        right = smoke["ObservedRelayStream"](channel, "channel", events.append)
        with mock.patch.object(smoke["select"], "select", side_effect=[([left], [], []),
                                                                      ([left], [], []),
                                                                      ([right], [], [])]):
            smoke["https"].bridge(left, right)
        channel.sendall.assert_called_once_with(b"encrypted traffic")
        self.assertEqual(["relay_client_recv_1", "relay_channel_sent_1", "relay_client_eof"], events[:3])
        self.assertEqual(["relay_channel_eof"], events[3:])
        channel.shutdown.assert_called_once_with(socket.SHUT_WR)
        client.shutdown.assert_called_once_with(socket.SHUT_WR)

    def test_relay_forwards_head_response_after_client_half_close(self):
        client, relay_client = socket.socketpair()
        relay_server, server = socket.socketpair()
        errors = []
        with client, relay_client, relay_server, server:
            client.settimeout(2)
            server.settimeout(2)

            def relay():
                try:
                    smoke["https"].bridge(
                        smoke["ObservedRelayStream"](relay_client, "client", lambda _: None),
                        smoke["observe_egress"](relay_server, "channel"),
                    )
                except Exception as error:
                    errors.append(error)

            thread = threading.Thread(target=relay, daemon=True)
            thread.start()
            request = b"HEAD / HTTP/1.1\r\nHost: example.test\r\n\r\n"
            client.sendall(request)
            client.shutdown(socket.SHUT_WR)
            received = bytearray()
            while True:
                chunk = server.recv(1024)
                if not chunk:
                    break
                received.extend(chunk)
            self.assertEqual(request, bytes(received))
            server.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 42\r\nConnection: close\r\n\r\n")
            server.shutdown(socket.SHUT_WR)
            response = smoke["http"].client.HTTPResponse(client, method="HEAD")
            response.begin()
            self.assertEqual(200, response.status)
            self.assertEqual("42", response.getheader("Content-Length"))
            self.assertEqual(b"", response.read())
            response.close()
            thread.join(3)
            self.assertFalse(thread.is_alive())
            self.assertEqual([], errors)

    def test_relay_stops_on_first_eof_when_either_side_is_tls(self):
        for wrapped in ("none", "relay", "egress"):
            for tls_first in (False, True):
                with self.subTest(wrapped=wrapped, tls_first=tls_first):
                    self.assert_tls_relay_stops_on_first_eof(wrapped, tls_first)

    def assert_tls_relay_stops_on_first_eof(self, wrapped, tls_first):
        tls = mock.Mock(spec=smoke["https"].ssl.SSLSocket)
        tls.pending.return_value = 0
        plain = mock.Mock()
        tls_side = tls
        if wrapped == "relay":
            tls_side = smoke["ObservedRelayStream"](tls, "client", lambda _: None)
        elif wrapped == "egress":
            tls_side = smoke["observe_egress"](tls, "channel")
        left, right = (tls_side, plain) if tls_first else (plain, tls_side)
        for source, other in ((left, right), (right, left)):
            tls.reset_mock()
            plain.reset_mock()
            tls.pending.return_value = 0
            (tls if source is tls_side else plain).recv.return_value = b""
            with mock.patch.object(smoke["select"], "select", return_value=([source], [], [])):
                smoke["https"].bridge(left, right)
            tls.shutdown.assert_not_called()
            plain.shutdown.assert_not_called()
            (plain if other is plain else tls).recv.assert_not_called()

    def test_cleanup_diagnostics_report_process_state_without_error_details(self):
        events = []
        process = mock.Mock()
        smoke["stop_with_diagnostics"](process, "client", events.append, lambda _: None)
        self.assertEqual(["cleanup_client_begin", "cleanup_client_done"], events)
        events.clear()

        def fail(_):
            raise RuntimeError("private error")

        with self.assertRaises(RuntimeError):
            smoke["stop_with_diagnostics"](process, "client", events.append, fail)
        self.assertEqual(["cleanup_client_begin", "cleanup_client_failed"], events)
        self.assertEqual(["cleanup_app_begin", "cleanup_app_done"],
                         smoke["safe_peer_events"]("cleanup_app_begin\ncleanup_app_done"))
        with mock.patch("builtins.print", side_effect=OSError("private")):
            smoke["print_cleanup_event"]("cleanup_app_done")
        with mock.patch("builtins.print") as output:
            smoke["print_cleanup_event"]("private error")
            output.assert_not_called()

    def test_helper_location_is_strictly_allowlisted(self):
        safe = smoke["safe_helper_location"]
        self.assertTrue(safe("validate_singbox_parent_lease:123"))
        self.assertTrue(safe("unavailable"))
        for value in ("secret:123", "run_ip:0", "run_ip:100001", "run_ip:1:extra", "run_ip:１"):
            self.assertFalse(safe(value))

    def test_fixture_accepts_only_complete_packets_for_the_expected_direction(self):
        matches = smoke["packet_matches"]
        packet = ipv4()
        self.assertTrue(matches(packet, "10.88.0.2", "203.0.113.20"))
        self.assertFalse(matches(packet, "203.0.113.20", "10.88.0.2"))
        self.assertFalse(matches(ipv4(source="192.0.2.1"), "10.88.0.2", "203.0.113.20"))
        self.assertFalse(matches(packet[:-1], "10.88.0.2", "203.0.113.20"))
        self.assertFalse(matches(b"\x60" + packet[1:], "10.88.0.2", "203.0.113.20"))
        self.assertFalse(matches(b"\x44" + packet[1:], "10.88.0.2", "203.0.113.20"))

    def test_only_local_icmpv6_maintenance_is_discarded(self):
        allowed = smoke["local_ipv6_control"]
        self.assertTrue(allowed(ipv6_control(133)))
        mld = b"\x3a\x00\x05\x02\x00\x00\x01\x00"
        self.assertTrue(allowed(ipv6_control(143, destination="ff02::16", hop=1, options=mld)))
        target = socket.inet_pton(socket.AF_INET6, "fd88::2")
        self.assertTrue(allowed(ipv6_control(135, source="::", destination="ff02::1:ff00:2",
                                             body=b"\0" * 4 + target)))
        for packet in (
            ipv6_control(133, source="2001:db8::1"),
            ipv6_control(133, destination="2001:db8::2"),
            ipv6_control(133, hop=1),
            ipv6_control(128),
            ipv6_control(143, destination="ff02::16", hop=1, options=b"\x3a\x00\x7f\x00\0\0\0\0"),
            ipv6_control(135, source="::", destination="ff02::1:ff00:3", body=b"\0" * 4 + target),
            ipv6_control(133)[:-1],
            ipv4(),
        ):
            self.assertFalse(allowed(packet))

    def test_multicast_listener_reports_reject_malformed_hop_options(self):
        allowed = smoke["local_ipv6_control"]
        alert = b"\x05\x02\0\0"
        for options, expected in (
            (b"\x3a\x00" + alert + b"\0\0", True),
            (b"\x3a\x00" + alert + b"\x01\x00", True),
            (b"\x3a\x01" + alert + alert + b"\0" * 6, False),
            (b"\x3a\x00" + alert + b"\0\x01", False),
            (b"\x3a\x01" + alert + b"\x01\x08\x01" + b"\0" * 7, False),
            (b"\x3a\x04" + alert + b"\0\0", False),
            (b"\x3a\x00\x05\x02\0\x01\0\0", False),
        ):
            with self.subTest(options=options):
                self.assertEqual(expected, allowed(ipv6_control(143, destination="ff02::16", hop=1, options=options)))

    def test_only_allowlisted_pump_categories_can_be_reported(self):
        safe = smoke["safe_peer_error"]
        self.assertTrue(safe("OZERO_URNETWORK_FIXTURE_PUMP_ERROR=unexpected_ipv6"))
        self.assertTrue(safe("OZERO_URNETWORK_FIXTURE_PUMP_ERROR=no_packet_timeout"))
        self.assertTrue(safe("OZERO_URNETWORK_FIXTURE_PUMP_ERROR=peer_ended"))
        self.assertFalse(safe("OZERO_URNETWORK_FIXTURE_PUMP_ERROR=private.example"))
        self.assertFalse(safe("OZERO_URNETWORK_FIXTURE_PUMP_ERROR=sender:192.0.2.1"))
        self.assertFalse(safe("OZERO_URNETWORK_FIXTURE_PUMP_ERROR=io_error\nsecret"))

    def test_physical_https_is_dropped_independently_of_fixture_peer(self):
        rules = smoke["rules"]()
        self.assertIn('oifname "lab0"', rules)
        self.assertIn("ip daddr 203.0.113.20 tcp dport 443 counter name direct drop", rules)


if __name__ == "__main__":
    unittest.main()
