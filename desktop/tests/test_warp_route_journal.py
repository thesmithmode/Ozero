import importlib.machinery
import importlib.util
import base64
from pathlib import Path
import unittest
from unittest import mock
from desktop.tests.helper_source_module import pin_systemd_resolved_dns_backend


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class WarpRouteJournalTest(unittest.TestCase):
    def setUp(self):
        pin_systemd_resolved_dns_backend(self, helper)

    def test_keepalive_updates_preserve_the_exact_validated_peer_routes_without_exposing_keys(self):
        public = base64.b64encode(bytes(range(32))).decode("ascii")
        profile = "[Interface]\nPrivateKey = unused-test-value\n[Peer]\nPublicKey = " + public
        allowed = "0.0.0.0/0, ::/1, 8000::/1"
        disabled = profile + "\nAllowedIPs = " + allowed + "\nPersistentKeepalive = 0\n"
        self.assertIsNone(helper.startup_handshake_peer(profile + "\nPersistentKeepalive = 10\n"))
        peer = helper.startup_handshake_peer(disabled)
        self.assertEqual((public, allowed), peer)
        for invalid in (disabled.replace(public, "invalid"), disabled.replace(allowed, ""),
                        profile + "\nPersistentKeepalive = 0\n", disabled + "AllowedIPs = ::/0\n",
                        disabled + "PublicKey = " + public + "\n"):
            with self.assertRaises(helper.HelperError):
                helper.startup_handshake_peer(invalid)
        with mock.patch.object(helper.subprocess, "run", return_value=mock.Mock(returncode=0)) as run:
            for seconds in (25, 0, 37):
                helper.set_egress_handshake_interval("ozero0", peer, seconds)
                self.assertEqual([helper.AWG_PATH, "addconf", "ozero0", "/dev/stdin"], run.call_args.args[0])
                expected = f"[Peer]\nPublicKey = {public}\nAllowedIPs = {allowed}\nPersistentKeepalive = {seconds}\n"
                self.assertEqual(expected.encode("ascii"), run.call_args.kwargs["input"])
        for failure in (OSError(), helper.subprocess.TimeoutExpired("awg", 1), mock.Mock(returncode=1)):
            with self.subTest(failure=type(failure).__name__), mock.patch.object(helper.subprocess, "run") as run:
                if isinstance(failure, Exception):
                    run.side_effect = failure
                else:
                    run.return_value = failure
                with self.assertRaisesRegex(helper.HelperError, "startup keepalive"):
                    helper.set_egress_handshake_interval("ozero0", peer, 0)

    def test_handshake_switches_only_validated_peer_and_keeps_one_deadline(self):
        process = mock.Mock()
        process.poll.return_value = None
        peer = base64.b64encode(bytes(range(32))).decode("ascii")
        clock = [0.0]
        switched = []
        guarded = []
        def advance(seconds):
            clock[0] += seconds
        def switch(_interface, handshake_peer, endpoint, timeout):
            self.assertEqual((peer, "0.0.0.0/0"), handshake_peer)
            self.assertEqual("198.51.100.9:2408", endpoint)
            self.assertLessEqual(timeout, 35)
            switched.append(endpoint)
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper.time, "monotonic", side_effect=lambda: clock[0]), \
                mock.patch.object(helper.time, "sleep", side_effect=advance), \
                mock.patch.object(helper, "set_warp_handshake_endpoint", side_effect=switch), \
                mock.patch.object(helper, "has_warp_peer_handshake", side_effect=lambda *_: bool(switched)):
            helper.verify_warp_handshake(
                "ozero0", process, profile=f"[Peer]\nPublicKey = {peer}\n", not_before=1,
                endpoints=["198.51.100.8:2408", "198.51.100.9:2408"],
                handshake_peer=(peer, "0.0.0.0/0"), before_switch=lambda: guarded.append(True),
            )
        self.assertEqual(1, len(switched))
        self.assertEqual([True, True], guarded)
        self.assertLess(clock[0], helper.AWG_HANDSHAKE_TIMEOUT_SECONDS)

    def test_endpoint_update_retains_peer_and_allowed_routes(self):
        peer = base64.b64encode(bytes(range(32))).decode("ascii")
        with mock.patch.object(helper.subprocess, "run", return_value=mock.Mock(returncode=0)) as run:
            helper.set_warp_handshake_endpoint("ozero0", (peer, "0.0.0.0/0"), "198.51.100.9:2408", 7)
        self.assertEqual(
            f"[Peer]\nPublicKey = {peer}\nAllowedIPs = 0.0.0.0/0\n"
            "Endpoint = 198.51.100.9:2408\nPersistentKeepalive = 1\n",
            run.call_args.kwargs["input"].decode("ascii"),
        )
        self.assertLessEqual(run.call_args.kwargs["timeout"], 7)

    def test_each_operation_is_persisted_before_it_is_applied(self):
        operations = [{"kind": "first"}, {"kind": "second"}]
        state = {"applied": [], "uuid": "lease"}
        events = []

        def persist(current):
            events.append(("persist", list(current["applied"])))

        def apply(operation, plan, backend, link_index, owner):
            events.append(("apply", operation))

        with mock.patch.object(helper, "STOP_REQUESTED", False), \
             mock.patch.object(helper, "planned_route_operations", return_value=operations), \
             mock.patch.object(helper, "write_state", side_effect=persist), \
             mock.patch.object(helper, "add_route_operation", side_effect=apply):
            helper.apply_warp_routes(state, {})

        self.assertEqual(events, [
            ("persist", operations[:1]),
            ("apply", operations[0]),
            ("persist", operations),
            ("apply", operations[1]),
        ])

    def test_failed_operation_remains_in_the_journal_for_cleanup(self):
        operation = {"kind": "route"}
        state = {"applied": [], "uuid": "lease"}
        persisted = []

        def persist(current):
            persisted.append(list(current["applied"]))

        with mock.patch.object(helper, "STOP_REQUESTED", False), \
             mock.patch.object(helper, "planned_route_operations", return_value=[operation]), \
             mock.patch.object(helper, "write_state", side_effect=persist), \
             mock.patch.object(helper, "add_route_operation", side_effect=helper.HelperError("failed")):
            with self.assertRaises(helper.HelperError):
                helper.apply_warp_routes(state, {})

        self.assertEqual(persisted, [[operation]])
        self.assertEqual(state["applied"], [operation])

    def test_dns_cleanup_delegates_identity_check_for_disappeared_interface(self):
        operation = {"kind": "dns", "servers": ["1.1.1.1"]}
        plan = {"interfaceName": "ozero123456789"}

        with mock.patch.object(helper.os.path, "exists", return_value=False), \
             mock.patch.object(helper, "revert_warp_dns") as revert:
            helper.remove_route_operation(operation, plan)

        revert.assert_called_once_with("ozero123456789", None, None, None)

    def test_dns_cleanup_reverts_settings_while_the_tunnel_interface_exists(self):
        operation = {"kind": "dns", "servers": ["1.1.1.1"]}
        plan = {"interfaceName": "ozero123456789"}

        with mock.patch.object(helper.os.path, "exists", return_value=True), \
             mock.patch.object(helper, "revert_warp_dns") as revert:
            helper.remove_route_operation(operation, plan)

        revert.assert_called_once_with("ozero123456789", None, None, None)

    def test_cleanup_replays_journaled_backend_then_removes_state(self):
        state = {
            "uuid": "a" * 32,
            "phase": "active",
            "interfaceName": "ozero123456789",
            "plan": {"interfaceName": "ozero123456789"},
            "applied": [{"kind": "dns", "servers": ["1.1.1.1"]}],
            "dnsApplied": True,
            "dnsBackend": "nftables",
            "handoffConnections": [],
        }
        events = []

        with mock.patch.object(helper, "write_state", side_effect=lambda current: events.append(("write", current["phase"]))), \
             mock.patch.object(helper, "terminate_owned_process", side_effect=lambda _state: events.append(("stop",))), \
             mock.patch.object(helper.os.path, "exists", return_value=True), \
             mock.patch.object(helper, "remove_route_operation", side_effect=lambda operation, plan, backend, index, owner: events.append(("route-remove", backend))), \
             mock.patch.object(helper, "revert_warp_dns", side_effect=lambda interface, backend, index, owner: events.append(("dns-restore", interface, backend))), \
             mock.patch.object(helper, "remove_awg_socket"), \
             mock.patch.object(helper, "restore_managed_vpns"), \
             mock.patch.object(helper, "remove_state", side_effect=lambda lease_id: events.append(("state-remove", lease_id))):
            helper.cleanup_warp_state(state)

        self.assertIn(("route-remove", "nftables"), events)
        self.assertIn(("dns-restore", "ozero123456789", "nftables"), events)
        self.assertEqual(("state-remove", "a" * 32), events[-1])
        self.assertFalse(state["dnsApplied"])

    def test_cleanup_supports_legacy_journal_without_dns_backend(self):
        state = {
            "uuid": "b" * 32,
            "phase": "active",
            "interfaceName": "ozero123456789",
            "plan": {"interfaceName": "ozero123456789"},
            "applied": [],
            "dnsApplied": True,
            "handoffConnections": [],
        }
        with mock.patch.object(helper, "write_state"), \
             mock.patch.object(helper, "terminate_owned_process"), \
             mock.patch.object(helper.os.path, "exists", return_value=True), \
             mock.patch.object(helper, "revert_warp_dns") as revert, \
             mock.patch.object(helper, "remove_awg_socket"), \
             mock.patch.object(helper, "restore_managed_vpns"), \
             mock.patch.object(helper, "remove_state"):
            helper.cleanup_warp_state(state)
        revert.assert_called_once_with("ozero123456789", None, None, "b" * 32)

    def test_failed_dns_restore_keeps_journal_for_retry(self):
        state = {
            "uuid": "c" * 32,
            "phase": "active",
            "interfaceName": "ozero123456789",
            "plan": {"interfaceName": "ozero123456789"},
            "applied": [],
            "dnsApplied": True,
            "dnsBackend": "resolved",
            "handoffConnections": [],
        }
        with mock.patch.object(helper, "write_state"), \
             mock.patch.object(helper, "terminate_owned_process"), \
             mock.patch.object(helper.os.path, "exists", return_value=True), \
             mock.patch.object(helper, "revert_warp_dns", side_effect=helper.HelperError("restore failed")) as revert, \
             mock.patch.object(helper, "remove_state") as remove:
            with self.assertRaises(helper.HelperError):
                helper.cleanup_warp_state(state)
        revert.assert_called_once_with("ozero123456789", "resolved", None, "c" * 32)
        remove.assert_not_called()
        self.assertTrue(state["dnsApplied"])


class WarpHandshakeTest(unittest.TestCase):
    def test_only_the_configured_peer_and_current_attempt_can_confirm_a_handshake(self):
        expected = bytes(range(32))
        peer = base64.b64encode(expected)
        other = base64.b64encode(b"X" * 32)
        for key, timestamp, ready in ((other, 101, False), (peer, 99, False), (peer, 103, False), (peer, 100, True)):
            output = key + b"\t" + str(timestamp).encode("ascii") + b"\n"
            reply = mock.Mock(returncode=0, stdout=output, stderr=b"")
            with self.subTest(timestamp=timestamp, ready=ready), mock.patch.object(helper.time, "time", return_value=102), \
                    mock.patch.object(helper.subprocess, "run", return_value=reply):
                self.assertEqual(ready, helper.has_warp_peer_handshake("ozero123456789", expected, 100))

    def test_current_peer_requires_one_unambiguous_runtime_record(self):
        expected = bytes(range(32))
        peer = base64.b64encode(expected)
        current = peer + b"\t101\n"
        other = base64.b64encode(b"X" * 32) + b"\t0\n"
        for output in (current + other, other + current, current * 2, current + b"invalid\n",
                       peer + b"\t1_01\n", peer + b"\t+101\n"):
            result = mock.Mock(returncode=0, stdout=output, stderr=b"")
            with self.subTest(output=output), mock.patch.object(helper.subprocess, "run", return_value=result):
                self.assertFalse(helper.has_warp_peer_handshake("ozero123456789", expected, 100))

    def test_cancel_or_exit_during_successful_query_cannot_publish_ready(self):
        peer = base64.b64encode(bytes(range(32))).decode("ascii")
        for cancelled in (True, False):
            event = helper.threading.Event()
            process = mock.Mock()
            process.poll.side_effect = [None, 1]

            def query(_interface, expected, not_before):
                self.assertEqual(bytes(range(32)), expected)
                self.assertEqual(100, not_before)
                if cancelled:
                    event.set()
                return True

            with mock.patch.object(helper, "has_warp_peer_handshake", side_effect=query), \
                    self.assertRaisesRegex(helper.HelperError, "interrupted" if cancelled else "exited"):
                helper.verify_warp_handshake("ozero123456789", process, event, f"[Peer]\nPublicKey = {peer}\n", 100)

    def test_latest_handshakes_requires_a_valid_peer_key_and_timestamp(self):
        peer_key = base64.b64encode(bytes(range(32))).decode("ascii")
        result = mock.Mock(returncode=0, stdout=f"{peer_key}\t12345\n".encode(), stderr=b"")
        with mock.patch.object(helper.subprocess, "run", return_value=result) as run:
            self.assertTrue(helper.has_warp_peer_handshake("ozero123456789"))
        self.assertEqual(run.call_args.args[0], [helper.AWG_PATH, "show", "ozero123456789", "latest-handshakes"])
        self.assertEqual(run.call_args.kwargs["timeout"], helper.AWG_QUERY_TIMEOUT_SECONDS)

    def test_latest_handshakes_rejects_zero_timestamp_and_invalid_key(self):
        peer_key = base64.b64encode(bytes(range(32))).decode("ascii")
        result = mock.Mock(returncode=0, stdout=f"{peer_key}\t0\ninvalid\t12345\n".encode(), stderr=b"")
        with mock.patch.object(helper.subprocess, "run", return_value=result):
            self.assertFalse(helper.has_warp_peer_handshake("ozero123456789"))

    def test_handshake_verification_waits_for_a_live_peer(self):
        process = mock.Mock()
        process.poll.return_value = None
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
             mock.patch.object(helper, "has_warp_peer_handshake", return_value=True):
            helper.verify_warp_handshake("ozero123456789", process)

    def test_handshake_timeout_fails_before_ready(self):
        process = mock.Mock()
        process.poll.return_value = None
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
             mock.patch.object(helper, "AWG_HANDSHAKE_TIMEOUT_SECONDS", 1), \
             mock.patch.object(helper, "has_warp_peer_handshake", return_value=False), \
             mock.patch.object(helper.time, "monotonic", side_effect=[0, 0, 2]), \
             mock.patch.object(helper.time, "sleep"):
            with self.assertRaisesRegex(helper.HelperError, "did not complete a handshake"):
                helper.verify_warp_handshake("ozero123456789", process)


if __name__ == "__main__":
    unittest.main()
