import importlib.machinery
import importlib.util
from pathlib import Path
import re
import socket
import struct
import threading
import unittest
from io import StringIO
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
DESTINATION_PATH = Path(__file__).resolve().parents[1] / "src" / "main" / "kotlin" / "ru" / "ozero" / "desktop" / "engines" / "tgwss" / "TelegramDestination.kt"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_tgwss", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class RequestSocket:
    def __init__(self, request):
        self.request = bytearray(request)
        self.responses = []

    def recv(self, size):
        result = bytes(self.request[:size])
        del self.request[:size]
        return result

    def sendall(self, value):
        self.responses.append(value)


class FakeUpstreamSocket:
    family = socket.AF_INET

    def __init__(self, events):
        self.events = events

    def setsockopt(self, level, option, value):
        self.events.append(("setsockopt", level, option, value))

    def settimeout(self, value):
        self.events.append(("settimeout", value))

    def connect(self, address):
        self.events.append(("connect", address))

    def close(self):
        self.events.append(("close",))

    def getpeername(self):
        return "149.154.175.50", 443


class TgwssUnderlayTest(unittest.TestCase):
    def test_request_is_bound_to_pkexec_owner_and_reserved_socket_mark(self):
        request = {
            "version": 1,
            "mode": "tgwss-underlay",
            "ownerUid": 1000,
            "socketMark": 438,
        }
        self.assertEqual(helper.validate_tgwss_underlay_request(request, 1000), request)
        for invalid in (
            dict(request, ownerUid=1001),
            dict(request, socketMark=1),
            dict(request, extra="value"),
        ):
            with self.subTest(invalid=invalid), self.assertRaises(helper.HelperError):
                helper.validate_tgwss_underlay_request(invalid, 1000)

    def test_socks_connect_accepts_only_allowlisted_telegram_ips_and_ports(self):
        ip = socket.inet_aton("149.154.167.50")
        request = b"\x05\x01\x00\x01" + ip + struct.pack("!H", 443)
        connection = RequestSocket(request)
        self.assertEqual(helper.tgwss_socks_destination(connection), ("149.154.167.50", 443))

        request = b"\x05\x01\x00\x01" + socket.inet_aton("1.1.1.1") + struct.pack("!H", 443)
        with self.assertRaises(helper.HelperError):
            helper.tgwss_socks_destination(RequestSocket(request))

        request = b"\x05\x01\x00\x01" + ip + struct.pack("!H", 8443)
        with self.assertRaises(helper.HelperError):
            helper.tgwss_socks_destination(RequestSocket(request))

    def test_helper_ip_allowlist_matches_the_telegram_engine_map(self):
        source = DESTINATION_PATH.read_text(encoding="utf-8")
        engine_addresses = set(re.findall(r'"([0-9.]+)" to TelegramDestination', source))
        self.assertEqual(engine_addresses, set(helper.TGWSS_SOCKS_IPS))

    def test_mark_is_applied_before_connect_and_non_global_addresses_are_rejected(self):
        events = []
        sock = FakeUpstreamSocket(events)
        with mock.patch.object(
            helper.socket,
            "getaddrinfo",
            return_value=[(socket.AF_INET, socket.SOCK_STREAM, 0, "", ("149.154.175.50", 443))],
        ), mock.patch.object(helper.socket, "socket", return_value=sock):
            self.assertIs(helper.open_tgwss_underlay_socket("149.154.175.50", 443, 438), sock)

        mark_position = next(index for index, event in enumerate(events) if event[0] == "setsockopt")
        connect_position = next(index for index, event in enumerate(events) if event[0] == "connect")
        self.assertLess(mark_position, connect_position)
        self.assertEqual(events[mark_position], ("setsockopt", socket.SOL_SOCKET, helper.SO_MARK, 438))

        with mock.patch.object(
            helper.socket,
            "getaddrinfo",
            return_value=[(socket.AF_INET, socket.SOCK_STREAM, 0, "", ("10.0.0.1", 443))],
        ), mock.patch.object(helper.socket, "socket") as create_socket:
            with self.assertRaisesRegex(OSError, "globally routable"):
                helper.open_tgwss_underlay_socket("149.154.175.50", 443, 438)
            create_socket.assert_not_called()

        with mock.patch.object(helper.socket, "getaddrinfo") as resolve, mock.patch.object(
            helper.socket, "socket"
        ) as create_socket:
            with self.assertRaisesRegex(helper.HelperError, "not allowed"):
                helper.open_tgwss_underlay_socket("1.1.1.1", 443, 438)
            resolve.assert_not_called()
            create_socket.assert_not_called()

    def test_socks_relay_requires_the_ephemeral_credential(self):
        token = b"A" * 32
        username = b"ozero-tgwss"
        host = socket.inet_aton("149.154.175.50")
        request = (
            b"\x05\x01\x02"
            + b"\x01"
            + bytes([len(username)])
            + username
            + bytes([len(token)])
            + token
            + b"\x05\x01\x00\x01"
            + host
            + struct.pack("!H", 443)
        )
        client, peer = socket.socketpair()
        upstream = FakeUpstreamSocket([])
        closing = threading.Event()
        connections = {peer}
        worker = threading.Thread(
            target=helper.relay_tgwss_socks_connection,
            args=(peer, token, 438, closing, connections),
        )
        try:
            with mock.patch.object(helper, "open_tgwss_underlay_socket", return_value=upstream), \
                 mock.patch.object(helper, "relay_tgwss_socks_stream"):
                worker.start()
                client.sendall(request)
                response = bytearray()
                while len(response) < 14:
                    response.extend(client.recv(64))
                self.assertEqual(bytes(response[:2]), b"\x05\x02")
                self.assertEqual(bytes(response[2:4]), b"\x01\x00")
                self.assertEqual(bytes(response[4:6]), b"\x05\x00")
                worker.join(timeout=2)
                self.assertFalse(worker.is_alive())
        finally:
            client.close()

        invalid_client, invalid_peer = socket.socketpair()
        invalid_worker = threading.Thread(
            target=helper.relay_tgwss_socks_connection,
            args=(invalid_peer, token, 438, closing, set()),
        )
        try:
            invalid_worker.start()
            invalid_client.sendall(b"\x05\x01\x02")
            self.assertEqual(invalid_client.recv(2), b"\x05\x02")
            invalid_client.sendall(b"\x01\x01x\x01x")
            self.assertEqual(invalid_client.recv(2), b"\x01\x01")
            invalid_worker.join(timeout=2)
            self.assertFalse(invalid_worker.is_alive())
        finally:
            invalid_client.close()

        unsupported_client, unsupported_peer = socket.socketpair()
        unsupported_worker = threading.Thread(
            target=helper.relay_tgwss_socks_connection,
            args=(unsupported_peer, token, 438, closing, set()),
        )
        try:
            unsupported_worker.start()
            unsupported_client.sendall(b"\x05\x01\x00")
            self.assertEqual(unsupported_client.recv(2), b"\x05\xff")
            unsupported_worker.join(timeout=2)
            self.assertFalse(unsupported_worker.is_alive())
        finally:
            unsupported_client.close()

    def test_cleanup_closes_listener_and_every_active_socket(self):
        listener, peer = socket.socketpair()
        active, remote = socket.socketpair()
        closing = helper.threading.Event()
        worker = mock.Mock()
        connections = {active}
        try:
            helper.close_tgwss_underlay_resources(listener, closing, connections, {worker})
            self.assertTrue(closing.is_set())
            self.assertEqual(connections, set())
            self.assertTrue(active.fileno() < 0)
            self.assertTrue(listener.fileno() < 0)
            worker.join.assert_called_once_with(timeout=1)
        finally:
            peer.close()
            remote.close()

    def test_control_pipe_eof_stops_the_listener(self):
        output = StringIO()
        with mock.patch.object(helper.sys, "stdout", output), \
             mock.patch.object(helper.select, "select", return_value=([91], [], [])), \
             mock.patch.object(helper.os, "read", return_value=b""):
            self.assertEqual(helper.supervise_tgwss_underlay(438, control_fd=91), 0)

        ready = output.getvalue().strip().split(" ")
        self.assertEqual(ready[0], "READY")
        port = int(ready[1])
        with socket.socket() as probe:
            self.assertNotEqual(probe.connect_ex(("127.0.0.1", port)), 0)


if __name__ == "__main__":
    unittest.main()
