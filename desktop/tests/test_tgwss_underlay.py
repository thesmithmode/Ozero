import importlib.machinery
import importlib.util
from pathlib import Path
import os
import re
import socket
import struct
import subprocess
import threading
import unittest
from io import StringIO
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
SMOKE_PATH = Path(__file__).resolve().parent / "smoke_tgwss_warp_routes.py"
DESTINATION_PATH = Path(__file__).resolve().parents[1] / "src" / "main" / "kotlin" / "ru" / "ozero" / "desktop" / "engines" / "tgwss" / "TelegramDestination.kt"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_tgwss", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)
smoke_loader = importlib.machinery.SourceFileLoader("smoke_tgwss_warp_routes_test", str(SMOKE_PATH))
smoke_spec = importlib.util.spec_from_loader(smoke_loader.name, smoke_loader)
smoke = importlib.util.module_from_spec(smoke_spec)
smoke_loader.exec_module(smoke)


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
    def test_missing_tgwss_route_table_is_an_empty_table_during_preflight(self):
        for stdout in (b"[", b"[]\n"):
            with self.subTest(stdout=stdout):
                missing_table = subprocess.CompletedProcess(
                    [helper.IP_PATH, "-j", "-4", "route", "show", "table", str(helper.TGWSS_ROUTE_TABLE)],
                    2,
                    stdout,
                    b"Error: ipv4: FIB table does not exist.\nDump terminated\n",
                )
                rules = subprocess.CompletedProcess(
                    [helper.IP_PATH, "-j", "-4", "rule", "show"],
                    0,
                    b"[]",
                    b"",
                )
                with (
                    mock.patch.object(helper, "active_interface", return_value=True),
                    mock.patch.object(helper.subprocess, "run", side_effect=[missing_table, rules]),
                ):
                    helper.validate_tgwss_route_network_state("ozero-warp0")

    def test_exact_ipv6_missing_fib_json_response_is_an_empty_table(self):
        command = ["-6", "route", "show", "table", str(helper.TGWSS_ROUTE_TABLE)]
        missing_table = subprocess.CompletedProcess(
            [helper.IP_PATH, "-j", *command],
            2,
            b"[]\n",
            b"Error: ipv6: FIB table does not exist.\nDump terminated\n",
        )
        with mock.patch.object(helper.subprocess, "run", return_value=missing_table):
            self.assertEqual(helper.query_ip_json(command, allow_missing=True), [])

    def test_invalid_ip_json_has_non_sensitive_command_context_and_stays_fail_closed(self):
        command = ["-4", "route", "show", "table", str(helper.TGWSS_ROUTE_TABLE)]
        malformed_output = b"not-json " + b"x" * 4096
        with mock.patch.object(helper, "run_ip", return_value=malformed_output) as run_ip:
            with self.assertRaisesRegex(
                helper.HelperError,
                r"invalid JSON from \['/usr/sbin/ip', '-j', '-4', 'route', 'show', 'table', '20281'\]",
            ) as raised:
                helper.query_ip_json(command, allow_missing=True)

        run_ip.assert_called_once_with(
            ["-j", *command], allow_missing=True
        )
        message = str(raised.exception)
        self.assertIn("stdout_bytes=4105", message)
        self.assertNotIn("not-json", message)
        self.assertLess(len(message), 256)

    def test_other_missing_network_errors_do_not_become_empty_route_tables(self):
        command = ["-4", "route", "show", "table", str(helper.TGWSS_ROUTE_TABLE)]
        missing_device = subprocess.CompletedProcess(
            [helper.IP_PATH, "-j", *command],
            2,
            b"[]",
            b"Error: Cannot find device \"ozero-warp0\".\n",
        )
        with mock.patch.object(helper.subprocess, "run", return_value=missing_device):
            with self.assertRaisesRegex(helper.HelperError, "A network operation failed"):
                helper.query_ip_json(command, allow_missing=True)

    def test_json_route_table_missing_response_must_match_exactly(self):
        command = ["-4", "route", "show", "table", str(helper.TGWSS_ROUTE_TABLE)]
        exact_stderr = b"Error: ipv4: FIB table does not exist.\nDump terminated\n"
        for result in (
            subprocess.CompletedProcess([helper.IP_PATH, "-j", *command], 1, b"[", exact_stderr),
            subprocess.CompletedProcess([helper.IP_PATH, "-j", *command], 2, b"[\n", exact_stderr),
            subprocess.CompletedProcess([helper.IP_PATH, "-j", *command], 2, b"[]", exact_stderr),
            subprocess.CompletedProcess(
                [helper.IP_PATH, "-j", *command], 2, b"[] \n", exact_stderr
            ),
            subprocess.CompletedProcess(
                [helper.IP_PATH, "-j", *command], 2, b"[", exact_stderr + b"\n"
            ),
        ):
            with self.subTest(returncode=result.returncode, stdout=result.stdout, stderr=result.stderr):
                with mock.patch.object(helper.subprocess, "run", return_value=result):
                    with self.assertRaisesRegex(helper.HelperError, "A network operation failed"):
                        helper.query_ip_json(command, allow_missing=True)

    def test_exact_missing_fib_response_works_with_legacy_run_ip_wrapper(self):
        command = ["-4", "route", "show", "table", str(helper.TGWSS_ROUTE_TABLE)]
        completed = subprocess.CompletedProcess(
            [helper.IP_PATH, "-j", *command],
            2,
            b"[",
            b"Error: ipv4: FIB table does not exist.\nDump terminated\n",
        )
        original_run_ip = helper.run_ip

        def legacy_diagnostic_run_ip(arguments, allow_missing=False):
            return original_run_ip(arguments, allow_missing=allow_missing)

        with (
            mock.patch.object(helper, "run_ip", side_effect=legacy_diagnostic_run_ip) as run_ip,
            mock.patch.object(helper.subprocess, "run", return_value=completed) as subprocess_run,
        ):
            self.assertEqual(helper.query_ip_json(command, allow_missing=True), [])

        run_ip.assert_called_once_with(["-j", *command], allow_missing=True)
        subprocess_run.assert_called_once()

    def test_route_smoke_diagnostic_captures_original_ip_result_without_rerun(self):
        command = ["-j", "-4", "route", "show", "table", str(helper.TGWSS_ROUTE_TABLE)]
        completed = subprocess.CompletedProcess(command, 0, b"[", b"ip route diagnostic")
        with mock.patch.object(
            smoke.helper.subprocess, "run", return_value=completed
        ) as run_ip:
            with self.assertRaisesRegex(RuntimeError, r"exit=0; stdout_bytes=1") as raised:
                smoke.diagnostic_query_ip_json(command[1:], allow_missing=True)

        run_ip.assert_called_once()
        self.assertEqual(run_ip.call_args.args[0], [smoke.IP_PATH, *command])
        self.assertIn("stdout_prefix=b'['", str(raised.exception))
        self.assertIn("stderr_prefix=b'ip route diagnostic'", str(raised.exception))
        self.assertIn("stderr_bytes=19", str(raised.exception))

    def test_tgwss_preflight_rejects_an_occupied_route_table(self):
        with (
            mock.patch.object(helper, "active_interface", return_value=True),
            mock.patch.object(helper, "query_ip_json", side_effect=[[{"dst": "default"}], []]),
        ):
            with self.assertRaisesRegex(helper.HelperError, "route table is already in use"):
                helper.validate_tgwss_route_network_state("ozero-warp0")

    def test_tgwss_preflight_rejects_prior_rules_that_can_route_mark_439_around_the_guard(self):
        conflicting_rules = (
            {"priority": 1000, "fwmark": "439", "table": "main"},
            {"priority": 1000, "fwmark": "0x1b7", "fwmask": "0xffffffff", "table": "main"},
            {"priority": 1000, "fwmark": "0x1b0", "fwmask": "0x1f0", "table": "main"},
        )
        for rule in conflicting_rules:
            with self.subTest(rule=rule), mock.patch.object(
                helper, "active_interface", return_value=True
            ), mock.patch.object(helper, "query_ip_json", side_effect=[[], [rule]]):
                with self.assertRaisesRegex(
                    helper.HelperError,
                    "existing rule can bypass the Telegram WARP route guard",
                ):
                    helper.validate_tgwss_route_network_state("ozero-warp0")

    def test_tgwss_preflight_allows_nonmatching_or_later_mark_rules(self):
        rules = [
            {"priority": 1000, "fwmark": "0x1b6", "fwmask": "0xffffffff", "table": "main"},
            {"priority": 11000, "fwmark": "0x1b7", "fwmask": "0xffffffff", "table": "main"},
        ]
        with (
            mock.patch.object(helper, "active_interface", return_value=True),
            mock.patch.object(helper, "query_ip_json", side_effect=[[], rules]),
        ):
            helper.validate_tgwss_route_network_state("ozero-warp0")

    def test_tgwss_preflight_rejects_earlier_unmarked_policy_rules(self):
        conflicting_rules = (
            {"priority": 1000, "src": "all", "table": "main"},
            {"priority": 1000, "uidrange": "0-4294967295", "table": "main"},
            {"priority": 1000, "iif": "lo", "table": "main"},
        )
        for rule in conflicting_rules:
            with self.subTest(rule=rule), mock.patch.object(
                helper, "active_interface", return_value=True
            ), mock.patch.object(helper, "query_ip_json", side_effect=[[], [rule]]):
                with self.assertRaisesRegex(
                    helper.HelperError,
                    "An earlier unmarked rule can bypass the Telegram WARP route guard",
                ):
                    helper.validate_tgwss_route_network_state("ozero-warp0")

    def test_tgwss_preflight_allows_only_harmless_default_local_rule(self):
        local_rule = {"priority": 0, "src": "all", "table": "local"}
        with (
            mock.patch.object(helper, "active_interface", return_value=True),
            mock.patch.object(helper, "query_ip_json", side_effect=[[], [local_rule], []]),
        ):
            helper.validate_tgwss_route_network_state("ozero-warp0")

        with (
            mock.patch.object(helper, "active_interface", return_value=True),
            mock.patch.object(
                helper,
                "query_ip_json",
                side_effect=[[], [local_rule], [{"dst": "149.154.175.0/24", "type": "local"}]],
            ),
        ), self.assertRaisesRegex(helper.HelperError, "local route table overlaps a Telegram WARP target"):
            helper.validate_tgwss_route_network_state("ozero-warp0")

    def test_tgwss_preflight_rejects_negative_mark_values(self):
        invalid_rules = (
            {"priority": 1000, "fwmark": "-4294966857", "table": "main"},
            {"priority": 1000, "fwmark": "439", "fwmask": "-1", "table": "main"},
        )
        for rule in invalid_rules:
            with self.subTest(rule=rule), mock.patch.object(
                helper, "active_interface", return_value=True
            ), mock.patch.object(helper, "query_ip_json", side_effect=[[], [rule]]):
                with self.assertRaisesRegex(
                    helper.HelperError,
                    "Network rules could not be inspected",
                ):
                    helper.validate_tgwss_route_network_state("ozero-warp0")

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
            dict(request, socketMark=439),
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

    def test_socks_udp_associate_is_rejected_before_target_socket_creation(self):
        request = b"\x05\x03\x00\x01" + socket.inet_aton("149.154.175.50") + struct.pack("!H", 443)
        with mock.patch.object(helper.socket, "getaddrinfo") as resolve, mock.patch.object(
            helper.socket, "socket"
        ) as create_socket:
            with self.assertRaises(helper.HelperError):
                helper.tgwss_socks_destination(RequestSocket(request))
            resolve.assert_not_called()
            create_socket.assert_not_called()

    def test_warp_egress_request_pins_mark_parent_and_interface(self):
        parent_id = "00000000-0000-4000-8000-000000000001"
        request = {
            "version": 1,
            "mode": "tgwss-warp-egress",
            "ownerUid": 1000,
            "socketMark": 439,
            "parentLeaseId": parent_id,
            "interfaceName": "ozero-warp0",
        }
        validated = helper.validate_tgwss_underlay_request(request, 1000)
        self.assertEqual(validated["parentLeaseId"], parent_id)
        self.assertEqual(validated["interfaceName"], "ozero-warp0")
        for invalid in (dict(request, socketMark=438), dict(request, interfaceName="eth0"), dict(request, parentLeaseId="bad")):
            with self.subTest(invalid=invalid), self.assertRaises(helper.HelperError):
                helper.validate_tgwss_underlay_request(invalid, 1000)

    def test_warp_egress_route_plan_is_allowlist_only_and_fail_closed(self):
        operations = helper.planned_tgwss_route_operations("ozero-warp0")
        self.assertEqual(operations[0], {"kind": "tgwss_guard_route", "family": 4})
        self.assertEqual(operations[-1], {"kind": "tgwss_mark_rule", "family": 4})
        self.assertEqual(
            {item["value"] for item in operations if item["kind"] == "tgwss_target_route"},
            {address + "/32" for address in helper.TGWSS_SOCKS_IPS},
        )
        calls = []
        with mock.patch.object(helper, "run_ip", side_effect=lambda arguments: calls.append(arguments)):
            for operation in operations:
                helper.add_route_operation(operation, {"interfaceName": "ozero-warp0"})
        self.assertEqual(calls[0][2:5], ["add", "unreachable", "default"])
        self.assertIn(str(helper.TGWSS_ROUTE_TABLE), calls[0])
        self.assertEqual(calls[-1][2:4], ["add", "fwmark"])
        self.assertIn("439/0xffffffff", calls[-1])
        self.assertIn(str(helper.TGWSS_ROUTE_TABLE), calls[-1])
        calls.clear()
        with mock.patch.object(helper, "run_ip", side_effect=lambda arguments, allow_missing=False: calls.append(arguments)):
            for operation in reversed(operations):
                helper.remove_route_operation(operation, {"interfaceName": "ozero-warp0"})
        self.assertEqual(calls[0][2:4], ["del", "fwmark"])
        self.assertEqual(calls[-1][2:5], ["del", "unreachable", "default"])

    def test_helper_ip_allowlist_matches_the_telegram_engine_map(self):
        source = DESTINATION_PATH.read_text(encoding="utf-8")
        engine_addresses = set(re.findall(r'"([0-9.]+)" to TelegramDestination', source))
        self.assertEqual(engine_addresses, set(helper.TGWSS_SOCKS_IPS))

    def test_mark_is_applied_before_connect_and_non_global_addresses_are_rejected(self):
        events = []
        sock = FakeUpstreamSocket(events)
        with mock.patch.object(helper.socket, "socket", return_value=sock) as create_socket:
            self.assertIs(helper.open_tgwss_underlay_socket("149.154.175.50", 443, 438), sock)
            create_socket.assert_called_once_with(socket.AF_INET, socket.SOCK_STREAM)

        mark_position = next(index for index, event in enumerate(events) if event[0] == "setsockopt")
        connect_position = next(index for index, event in enumerate(events) if event[0] == "connect")
        self.assertLess(mark_position, connect_position)
        self.assertEqual(events[mark_position], ("setsockopt", socket.SOL_SOCKET, helper.SO_MARK, 438))

        with mock.patch.object(helper, "TGWSS_SOCKS_IPS", frozenset({"10.0.0.1"})), mock.patch.object(
            helper.socket, "socket"
        ) as create_socket:
            with self.assertRaisesRegex(OSError, "globally routable"):
                helper.open_tgwss_underlay_socket("10.0.0.1", 443, 438)
            create_socket.assert_not_called()

        with mock.patch.object(helper.socket, "socket") as create_socket:
            with self.assertRaisesRegex(helper.HelperError, "not allowed"):
                helper.open_tgwss_underlay_socket("1.1.1.1", 443, 438)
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
            args=(peer, token, 439, closing, connections),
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
            args=(invalid_peer, token, 439, closing, set()),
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
            self.assertEqual(
                helper.supervise_tgwss_underlay(
                    "00000000-0000-4000-8000-000000000001", os.getuid(), 438, control_fd=91
                ),
                0,
            )

        ready = output.getvalue().strip().split(" ")
        self.assertEqual(ready[0], "READY")
        port = int(ready[1])
        with socket.socket() as probe:
            self.assertNotEqual(probe.connect_ex(("127.0.0.1", port)), 0)


if __name__ == "__main__":
    unittest.main()
