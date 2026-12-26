import importlib.machinery
import importlib.util
from pathlib import Path
import stat
import tempfile
import threading
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_deep_branches", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)
LEASE_ID = "01234567-89ab-cdef-0123-456789abcdef"


class HelperTgwssRollbackTest(unittest.TestCase):
    def test_rollback_removes_applied_routes_in_reverse_order_and_clears_state(self):
        operations = [{"id": 1}, {"id": 2}]
        expected = list(operations)
        state = {"uuid": LEASE_ID, "interfaceName": "ozero0", "linkIndex": 42, "applied": operations}
        with mock.patch.object(helper, "write_state") as write, \
                mock.patch.object(helper, "remove_route_operation") as remove_route, \
                mock.patch.object(helper, "remove_state") as remove_state:
            helper.rollback_tgwss_underlay_routes(state)
        self.assertEqual(
            [mock.call(expected[1], {"interfaceName": "ozero0"}, link_index=42),
             mock.call(expected[0], {"interfaceName": "ozero0"}, link_index=42)],
            remove_route.call_args_list,
        )
        self.assertEqual([], state["applied"])
        self.assertEqual(3, write.call_count)
        remove_state.assert_called_once_with(LEASE_ID)

        with mock.patch.object(helper, "write_state"), \
                mock.patch.object(helper, "remove_state") as remove_empty:
            helper.rollback_tgwss_underlay_routes(
                {"uuid": LEASE_ID, "interfaceName": "ozero0", "applied": []},
            )
        remove_empty.assert_called_once_with(LEASE_ID)


class HelperHevConfigFailureTest(unittest.TestCase):
    def request(self):
        return {
            "interfaceName": "ozero0", "mtu": 1400, "ipv4Address": "198.18.0.1/30",
            "ipv6Address": None, "socksHost": "127.0.0.1", "socksPort": 1080, "udpMode": "tcp",
        }

    def test_create_config_reports_open_and_write_failures(self):
        with tempfile.TemporaryDirectory() as directory, \
                mock.patch.object(helper, "HEV_CONFIG_DIRECTORY", directory), \
                mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os, "open", side_effect=OSError("open failed")), \
                self.assertRaisesRegex(helper.HelperError, "configuration could not be created"):
            helper.create_hev_config(LEASE_ID, self.request(), 1000, 1000)

        with tempfile.TemporaryDirectory() as directory, \
                mock.patch.object(helper, "HEV_CONFIG_DIRECTORY", directory), \
                mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os, "open", return_value=17), \
                mock.patch.object(helper, "write_all", side_effect=OSError("write failed")), \
                mock.patch.object(helper.os, "close"), \
                mock.patch.object(helper.os, "unlink", side_effect=OSError("unlink failed")), \
                self.assertRaisesRegex(helper.HelperError, "configuration could not be created"):
            helper.create_hev_config(LEASE_ID, self.request(), 1000, 1000)

    def test_remove_config_is_idempotent_and_reports_unlink_failure(self):
        info = type("Stat", (), {"st_mode": stat.S_IFREG | 0o400, "st_uid": 1000, "st_nlink": 1})()
        with mock.patch.object(helper, "HEV_CONFIG_DIRECTORY", "/run/hev"), \
                mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os, "lstat", side_effect=FileNotFoundError):
            helper.remove_hev_config(LEASE_ID, 1000)

        with mock.patch.object(helper, "HEV_CONFIG_DIRECTORY", "/run/hev"), \
                mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os, "lstat", return_value=info), \
                mock.patch.object(helper.os, "unlink", side_effect=OSError("unlink failed")), \
                self.assertRaisesRegex(helper.HelperError, "could not be removed"):
            helper.remove_hev_config(LEASE_ID, 1000)


class HelperTgwssSocksConnectionTest(unittest.TestCase):
    def authenticated_request(self):
        return [b"\x05\x01", b"\x02", b"\x01\x0b", b"ozero-relay", b"\x06", b"secret",
                b"\x05\x01\x00\x01", bytes((149, 154, 167, 220)), b"\x01\xbb"]

    def run_connection(self, chunks, upstream=None, closing=False, open_failure=None):
        client = mock.Mock()
        client.recv.side_effect = chunks
        if upstream is None:
            upstream = mock.Mock(family=helper.socket.AF_INET)
            upstream.getpeername.return_value = ("149.154.167.220", 443)
        closing_event = threading.Event()
        if closing:
            closing_event.set()
        connections = set()
        with mock.patch.object(helper, "upstream_lock", threading.RLock()), \
                mock.patch.object(helper, "open_warp_relay_socket", return_value=upstream) as opener, \
                mock.patch.object(helper, "relay_warp_socks_stream") as relay:
            if open_failure is not None:
                opener.side_effect = open_failure
            helper.relay_warp_socks_connection(client, b"secret", helper.WARP_RELAY_FWMARK, closing_event, connections, mock.Mock())
        return client, upstream, connections, relay

    def test_rejects_missing_auth_method_and_bad_credentials(self):
        client, _, _, _ = self.run_connection([b"\x05\x01", b"\x00"])
        self.assertIn(mock.call(b"\x05\xff"), client.sendall.call_args_list)

        chunks = self.authenticated_request()
        chunks[5] = b"wrong!"
        client, _, _, _ = self.run_connection(chunks)
        self.assertIn(mock.call(b"\x01\x01"), client.sendall.call_args_list)

    def test_ipv4_and_ipv6_relays_and_shutdown_after_connect(self):
        client, upstream, connections, relay = self.run_connection(self.authenticated_request())
        self.assertTrue(any(call.args[0].startswith(b"\x05\x00\x00\x01")
                            for call in client.sendall.call_args_list))
        relay.assert_called_once()
        self.assertEqual(set(), connections)
        client.close.assert_called_once()
        upstream.close.assert_called_once()

        upstream6 = mock.Mock(family=helper.socket.AF_INET6)
        upstream6.getpeername.return_value = ("2001:4860:4860::8888", 443, 0, 0)
        client6, _, _, _ = self.run_connection(self.authenticated_request(), upstream6)
        self.assertTrue(any(call.args[0].startswith(b"\x05\x00\x00\x04")
                            for call in client6.sendall.call_args_list))

        client, _, _, relay = self.run_connection(
            self.authenticated_request(), mock.Mock(family=helper.socket.AF_INET), closing=True,
        )
        relay.assert_not_called()
        client.close.assert_called_once()

    def test_upstream_error_is_replied_and_reply_send_failure_is_suppressed(self):
        client, _, _, _ = self.run_connection(
            self.authenticated_request(), open_failure=helper.HelperError("not allowed"),
        )
        self.assertTrue(any(call.args[0][1] == 2 for call in client.sendall.call_args_list))

        client = mock.Mock()
        client.recv.side_effect = self.authenticated_request()
        client.sendall.side_effect = OSError("closed")
        with mock.patch.object(helper, "upstream_lock", threading.RLock()), \
                mock.patch.object(helper, "open_warp_relay_socket", side_effect=OSError("failed")):
            helper.relay_warp_socks_connection(
                client, b"secret", helper.WARP_RELAY_FWMARK, threading.Event(), set(), mock.Mock(),
            )
        client.close.assert_called_once()

    def test_socks_parser_accepts_only_numeric_addresses(self):
        ipv4 = mock.Mock()
        ipv4.recv.side_effect = [b"\x05\x01\x00\x01", bytes((1, 1, 1, 1)), b"\x01\xbb"]
        self.assertEqual((1, "1.1.1.1", 443), helper.read_warp_socks_request(ipv4))
        unsupported = mock.Mock()
        unsupported.recv.return_value = b"\x05\x01\x00\x03"
        with self.assertRaisesRegex(helper.HelperError, "WARP relay SOCKS requires a numeric IP address"):
            helper.read_warp_socks_request(unsupported)

    def test_unscoped_or_wrong_mark_relay_is_rejected(self):
        for mark, scope in ((helper.WARP_RELAY_FWMARK, None), (helper.FWMARK, mock.Mock())):
            with self.subTest(mark=mark), self.assertRaisesRegex(helper.HelperError, "scoped interface"):
                helper.relay_warp_socks_connection(mock.Mock(), b"secret", mark, threading.Event(), set(), scope)


class HelperNumericEndpointTest(unittest.TestCase):
    def test_numeric_endpoint_supports_ipv4_ipv6_and_rejects_ambiguous_input(self):
        address, port = helper.parse_numeric_endpoint("198.51.100.8:2408")
        self.assertEqual(("198.51.100.8", 2408), (str(address), port))
        address, port = helper.parse_numeric_endpoint("[2001:4860:4860::8888]:2408")
        self.assertEqual(("2001:4860:4860::8888", 2408), (str(address), port))
        for value in ("[invalid", "198.51.100.8:443:extra", "hostname.example:443", "127.0.0.1:443"):
            with self.subTest(value=value), self.assertRaises(helper.HelperError):
                helper.parse_numeric_endpoint(value)


class HelperRouteParsingTest(unittest.TestCase):
    def test_competing_tunnel_route_matching_handles_family_and_fakeip_ranges(self):
        self.assertTrue(helper.route_matches_competing_tunnel_destination({"dst": "default"}, 4))
        self.assertFalse(helper.route_matches_competing_tunnel_destination({"dst": None}, 4))
        self.assertFalse(helper.route_matches_competing_tunnel_destination({"dst": "invalid"}, 4))
        self.assertFalse(helper.route_matches_competing_tunnel_destination({"dst": "2001:db8::/32"}, 4))
        self.assertTrue(helper.route_matches_competing_tunnel_destination({"dst": "0.0.0.0/1"}, 4))
        self.assertTrue(helper.route_matches_competing_tunnel_destination({"dst": "198.18.0.0/15"}, 4))
        self.assertTrue(helper.route_matches_competing_tunnel_destination({"dst": "::/1"}, 6))
        self.assertFalse(helper.route_matches_competing_tunnel_destination({"dst": "2001:db8::/32"}, 6))

    def test_network_and_policy_mark_parsers_reject_malformed_json_values(self):
        self.assertEqual("10.0.0.0/8", helper.parse_network("10.0.0.0/8").with_prefixlen)
        for value in (None, "invalid", "224.0.0.0/4"):
            with self.subTest(value=value), self.assertRaises(helper.HelperError):
                helper.parse_network(value)
        self.assertEqual(100, helper.route_rule_priority({"pref": "100"}))
        self.assertIsNone(helper.route_rule_priority({"priority": "4294967296"}))
        self.assertIsNone(helper.route_rule_priority({"priority": -1}))
        self.assertFalse(helper.rule_matches_warp_relay_mark({"priority": 100}))
        self.assertTrue(helper.rule_matches_warp_relay_mark({"fwmark": hex(helper.TGWSS_FWMARK)}))
        with self.assertRaisesRegex(helper.HelperError, "rules could not be inspected"):
            helper.rule_matches_warp_relay_mark({"fwmark": None})


class HelperSystemNetworkPrimitiveTest(unittest.TestCase):
    def result(self, stdout=b"", stderr=b"", returncode=0):
        return type("Result", (), {"stdout": stdout, "stderr": stderr, "returncode": returncode})()

    def test_run_ip_allows_only_documented_missing_routes_and_interfaces(self):
        query = ["-j", "-4", "route", "show", "table", "123"]
        missing = self.result(stderr=helper.MISSING_JSON_ROUTE_TABLE_STDERR["-4"], returncode=2)
        with mock.patch.object(helper.subprocess, "run", return_value=missing):
            self.assertEqual(b"[]", helper.run_ip(query, allow_missing=True))

        missing_device = self.result(stdout=b"device", stderr=b"Cannot find device", returncode=1)
        with mock.patch.object(helper.subprocess, "run", return_value=missing_device):
            self.assertEqual(b"device", helper.run_ip(["link", "show"], allow_missing=True))

        with mock.patch.object(helper.subprocess, "run", return_value=self.result(stdout=b"ok")):
            self.assertEqual(b"ok", helper.run_ip(["route", "show"]))
        with mock.patch.object(helper.subprocess, "run", side_effect=OSError("missing")), \
                self.assertRaisesRegex(helper.HelperError, "network operation failed"):
            helper.run_ip(["route", "show"])
        with mock.patch.object(helper.subprocess, "run", return_value=self.result(stderr=b"permission denied", returncode=2)), \
                self.assertRaisesRegex(helper.HelperError, "network operation failed"):
            helper.run_ip(query, allow_missing=True)
        with mock.patch.object(helper.subprocess, "run", return_value=self.result(stdout=b"x" * (helper.MAX_IP_OUTPUT_BYTES + 1))), \
                self.assertRaisesRegex(helper.HelperError, "excessive output"):
            helper.run_ip(["route", "show"])

    def test_warp_handshake_requires_a_valid_peer_and_nonzero_timestamp(self):
        valid_key = helper.base64.b64encode(b"k" * 32)
        result = self.result(stdout=b"bad line\nnot-base64 123\n" + valid_key + b" 55\n")
        with mock.patch.object(helper.subprocess, "run", return_value=result):
            self.assertTrue(helper.has_warp_peer_handshake("awg0"))

        for stdout in (b"", valid_key + b" 0\n", helper.base64.b64encode(b"short") + b" 42\n"):
            with self.subTest(stdout=stdout), mock.patch.object(helper.subprocess, "run", return_value=self.result(stdout=stdout)):
                self.assertFalse(helper.has_warp_peer_handshake("awg0"))
        with mock.patch.object(helper.subprocess, "run", side_effect=OSError("not installed")):
            self.assertFalse(helper.has_warp_peer_handshake("awg0"))


if __name__ == "__main__":
    unittest.main()
