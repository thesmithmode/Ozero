import contextlib
import copy
import importlib.machinery
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import threading
import unittest
from unittest import mock
from desktop.tests.helper_source_module import pin_systemd_resolved_dns_backend, pin_tunnel_link_index


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_start_warp", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperStartWarpLeaseTest(unittest.TestCase):
    def setUp(self):
        pin_systemd_resolved_dns_backend(self, helper)
        pin_tunnel_link_index(self, helper)

    lease_id = "12345678-1234-1234-1234-123456789abc"

    def test_starts_process_configures_routes_and_journals_active_state(self):
        request = warp_request(consent_handover=True)
        process = mock.Mock(pid=4242)
        process.poll.return_value = None
        with self.prepared_start(request, process) as (writes, listeners):
            with mock.patch.object(
                helper,
                "validate_route_network_state",
                side_effect=self.record_handoff,
            ), mock.patch.object(
                helper,
                "apply_warp_routes",
                side_effect=lambda state, _plan, _cancel: state.update(applied=[]),
            ) as apply_routes, mock.patch.object(helper, "apply_warp_dns") as apply_dns:
                started = helper.start_warp_lease(self.lease_id, 1000, 1000, request)

        self.assertEqual((process, 25), started)
        self.assertEqual("active", writes[-1]["phase"])
        self.assertEqual(4242, writes[-1]["pid"])
        self.assertEqual(25, writes[-1]["startTicks"])
        self.assertTrue(writes[-1]["dnsApplied"])
        self.assertEqual("tun0", writes[-1]["handoffConnections"][0]["device"])
        apply_routes.assert_called_once()
        apply_dns.assert_called_once_with("ozero123456789", ["1.1.1.1"], "resolved", 42, self.lease_id)
        self.assertTrue(listeners[0].closed)

    def test_nft_warp_fingerprint_is_durably_recorded_before_handshake_and_cleanup(self):
        request = warp_request()
        fingerprint = "a" * 64
        process = mock.Mock(pid=4242)
        with self.prepared_start(request, process) as (writes, _), \
                mock.patch.object(helper, "warp_dns_backend", return_value="nftables"), \
                mock.patch.object(helper, "validate_route_network_state"), \
                mock.patch.object(helper, "apply_warp_dns", return_value=fingerprint):
            def check_handshake(*_arguments):
                self.assertEqual("starting", writes[-1]["phase"])
                self.assertTrue(writes[-1]["dnsApplied"])
                self.assertEqual(fingerprint, writes[-1]["dnsGuardFingerprint"])
                raise helper.HelperError("synthetic handshake failure")
            with mock.patch.object(helper, "verify_warp_handshake", side_effect=check_handshake):
                with self.assertRaisesRegex(helper.HelperError, "synthetic handshake failure"):
                    helper.start_warp_lease(self.lease_id, 1000, 1000, request)
            retained = helper.cleanup_warp_state.call_args.args[0]
            self.assertEqual(fingerprint, retained["dnsGuardFingerprint"])
            self.assertTrue(retained["dnsApplied"])

    def test_nft_warp_never_declares_active_without_exact_snapshot(self):
        request = warp_request()
        for invalid in (None, "", "z" * 64):
            with self.subTest(invalid=invalid), self.prepared_start(request, mock.Mock(pid=4242)) as (writes, _), \
                    mock.patch.object(helper, "warp_dns_backend", return_value="nftables"), \
                    mock.patch.object(helper, "validate_route_network_state"), \
                    mock.patch.object(helper, "apply_warp_dns", return_value=invalid):
                with self.assertRaisesRegex(helper.DnsRedirectError, "fingerprint could not be verified"):
                    helper.start_warp_lease(self.lease_id, 1000, 1000, request)
                self.assertNotIn("active", [state["phase"] for state in writes])
                helper.cleanup_warp_state.assert_called_once()

    def test_manual_lan_dns_rolls_back_after_successful_resolvectl_and_reconnects_with_stub(self):
        request = warp_request()
        name = request["interfaceName"]
        process = mock.Mock(pid=4242)
        apply_dns = helper.apply_warp_dns
        with tempfile.TemporaryDirectory() as directory:
            resolv = Path(directory) / "resolv.conf"
            nss = Path(directory) / "nsswitch.conf"
            nss.write_text("hosts: files dns\n")
            resolv.write_text("nameserver 192.168.1.1\n")
            with self.prepared_start(request, process, cleanup=helper.cleanup_warp_state) as (writes, _), \
                    mock.patch.object(helper, "validate_route_network_state"), \
                    mock.patch.object(helper, "apply_warp_dns", apply_dns), \
                    mock.patch.object(helper, "run_resolvectl") as resolver, \
                    mock.patch.object(helper, "RESOLV_CONF", str(resolv)), \
                    mock.patch.object(helper, "NSSWITCH_CONF", str(nss)), \
                    mock.patch.object(helper.os.path, "exists", return_value=True), \
                    mock.patch.object(helper, "terminate_owned_process"), \
                    mock.patch.object(helper, "remove_awg_socket"), \
                    mock.patch.object(helper, "remove_state") as remove:
                with self.assertRaises(helper.ResolverInspectionError) as failed:
                    helper.start_warp_lease(self.lease_id, 1000, 1000, request)
                self.assertEqual(("RESOLVER_UNAVAILABLE", {}), helper.SessionBroker._safe_error_payload(
                    helper.SessionBroker._safe_failure_message(failed.exception), failed.exception,
                ))
                self.assertNotIn("192.168.1.1", str(failed.exception))
                self.assertNotIn("active", [state["phase"] for state in writes])
                self.assertFalse(writes[-1]["dnsApplied"])
                remove.assert_called_once_with(self.lease_id)
                self.assertEqual([mock.call(["dns", "42", "1.1.1.1"]), mock.call(["domain", "42", "~."]),
                                  mock.call(["default-route", "42", "yes"]), mock.call(["revert", "42"])],
                                 resolver.call_args_list)
                self.assertEqual("nameserver 192.168.1.1\n", resolv.read_text())
                resolv.write_text("nameserver 127.0.0.53\n")
                helper.start_warp_lease(self.lease_id, 1000, 1000, request)
                self.assertEqual("active", writes[-1]["phase"])

    def test_cancellation_before_tun_creation_cleans_the_starting_lease(self):
        request = warp_request()
        cancelled = threading.Event()
        cancelled.set()
        cleanup = mock.Mock()
        with self.prepared_start(request, mock.Mock(), cleanup=cleanup) as (writes, _):
            with self.assertRaisesRegex(helper.HelperError, "startup was cancelled"):
                helper.start_warp_lease(self.lease_id, 1000, 1000, request, cancelled)

        self.assertTrue(writes[0]["phase"] == "starting")
        cleanup.assert_called_once()

    def test_startup_failure_is_cleaned_and_incomplete_cleanup_is_reported(self):
        request = warp_request()
        cleanup = mock.Mock(side_effect=helper.HelperError("cleanup failed"))
        with self.prepared_start(request, mock.Mock(pid=4242), cleanup=cleanup):
            with mock.patch.object(helper, "configure_awg", side_effect=helper.HelperError("configuration failed")):
                with self.assertRaisesRegex(helper.WarpStartupCleanupError, "cleanup is incomplete") as raised:
                    helper.start_warp_lease(self.lease_id, 1000, 1000, request)
        cleanup.assert_called_once()

        broker = object.__new__(helper.SessionBroker)
        broker.error_output = io.StringIO()
        broker._error_lock = threading.Lock()
        broker._emit_diagnostic("start", raised.exception, mode="warp")
        frames = [json.loads(line) for line in broker.error_output.getvalue().splitlines()]
        self.assertEqual(["start", "stop"], [frame["operation"] for frame in frames])
        self.assertEqual(["configuration failed", "cleanup failed"], [frame["message"] for frame in frames])

    def test_egress_only_start_does_not_apply_system_dns(self):
        request = warp_request(egress_only=True)
        process = mock.Mock(pid=4242)
        process.poll.return_value = None
        with self.prepared_start(request, process) as (writes, _):
            with mock.patch.object(helper, "apply_warp_routes"), \
                    mock.patch.object(helper, "apply_warp_dns") as apply_dns, \
                    mock.patch.object(helper, "validate_route_network_state"), \
                    mock.patch.object(helper, "verify_warp_handshake"):
                helper.start_warp_lease(self.lease_id, 1000, 1000, request)
        apply_dns.assert_not_called()
        self.assertFalse(writes[-1]["dnsApplied"])
        self.assertEqual("active", writes[-1]["phase"])

    def test_rejects_an_existing_warp_interface_before_journaling(self):
        request = warp_request()
        with mock.patch.object(helper.os.path, "lexists", side_effect=(False, True)), \
                mock.patch.object(helper, "lease_files", return_value=[]), \
                mock.patch.object(helper, "write_state") as write_state:
            with self.assertRaisesRegex(helper.HelperError, "interface already exists"):
                helper.start_warp_lease(self.lease_id, 1000, 1000, request)
        write_state.assert_not_called()

    def test_cancel_during_spawn_journals_child_before_terminating_it(self):
        request = warp_request()
        cancelled = threading.Event()
        process = mock.Mock(pid=4242)
        cleanup = helper.cleanup_warp_state
        writes_at_signal = []

        def spawn(*args):
            cancelled.set()
            return process, 25

        with self.prepared_start(request, process, cleanup=cleanup) as (writes, listeners), \
                mock.patch.object(helper, "start_warp_process", side_effect=spawn), \
                mock.patch.object(helper.os, "pidfd_open", return_value=33) as pidfd, \
                mock.patch.object(helper, "proc_start_ticks", return_value=25), \
                mock.patch.object(helper.signal, "pidfd_send_signal",
                                  side_effect=lambda *args: writes_at_signal.extend(writes)) as send, \
                mock.patch.object(helper, "wait_pidfd", return_value=True), \
                mock.patch.object(helper, "remove_awg_socket") as remove_socket, \
                mock.patch.object(helper, "remove_state") as remove:
            with self.assertRaisesRegex(helper.HelperError, "startup was cancelled"):
                helper.start_warp_lease(self.lease_id, 1000, 1000, request, cancelled)
        pidfd.assert_called_once_with(4242, 0)
        send.assert_called_once_with(33, helper.signal.SIGTERM)
        process.wait.assert_called_once_with(timeout=helper.AWG_STOP_TIMEOUT_SECONDS)
        self.assertIn(("starting", 4242, 25), [tuple(state[k] for k in ("phase", "pid", "startTicks")) for state in writes_at_signal])
        self.assertTrue(listeners[0].closed)
        remove_socket.assert_called_once_with(request["interfaceName"])
        remove.assert_called_once_with(self.lease_id)

    def test_handshake_failure_reaps_exact_child_before_rollback_and_can_retry_wait(self):
        request = warp_request(egress_only=True)
        process = mock.Mock(pid=4242)
        process.wait.side_effect = [helper.subprocess.TimeoutExpired("awg", 8), 0]
        with mock.patch.dict(helper.FAILED_START_CLEANUPS, clear=True), \
                self.prepared_start(request, process, cleanup=helper.cleanup_warp_state) as (writes, _), \
                mock.patch.object(helper, "validate_route_network_state"), \
                mock.patch.object(helper, "verify_warp_handshake", side_effect=helper.HelperError("peer timeout")), \
                mock.patch.object(helper, "terminate_owned_process"), \
                mock.patch.object(helper, "remove_awg_socket"), \
                mock.patch.object(helper, "remove_state") as remove, \
                mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()):
            with self.assertRaises(helper.WarpStartupCleanupError):
                helper.start_warp_lease(self.lease_id, 1000, 1000, request)
            remove.assert_not_called()
            self.assertEqual((1000, "warp", process, 25), helper.FAILED_START_CLEANUPS[self.lease_id])
            helper.read_state.return_value = writes[-1]
            helper.stop_session_lease(self.lease_id, 1000, None)
            self.assertNotIn(self.lease_id, helper.FAILED_START_CLEANUPS)
            self.assertEqual([mock.call(timeout=helper.AWG_STOP_TIMEOUT_SECONDS)] * 2, process.wait.call_args_list)
            remove.assert_called_once_with(self.lease_id)

    def test_startup_defers_configured_keepalive_until_the_new_route_is_selected(self):
        peer = helper.base64.b64encode(bytes(range(32))).decode("ascii")
        for consent, egress_only, seconds, expected_updates in (
            (True, True, 37, [37]), (False, True, 37, [37]), (False, False, 37, [37]),
            (True, True, 0, [25, 0]), (False, False, 0, [25, 0]),
        ):
            request = warp_request(egress_only=egress_only, consent_handover=consent)
            name = request["interfaceName"]
            profile = request["profile"] + (
                f"[Peer]\nPublicKey = {peer}\nAllowedIPs = 0.0.0.0/0\n"
                f"Endpoint = 198.51.100.1:2408\nPersistentKeepalive = {seconds}\n"
            )
            request["profile"] = profile
            process = mock.Mock(pid=4242)
            events = []

            def handover(*args, **kwargs):
                self.record_handoff(*args, **kwargs)
                events.append("preflight")
                clock.return_value = 102

            with (
                self.subTest(consent=consent, egress_only=egress_only, seconds=seconds),
                self.prepared_start(request, process) as (writes, _),
                mock.patch.object(helper.time, "time", return_value=100) as clock,
                mock.patch.object(helper, "validate_route_network_state", side_effect=handover),
                mock.patch.object(helper, "set_egress_handshake_interval",
                                  side_effect=lambda *args: events.append(args[-1])) as interval,
            ):
                helper.apply_warp_routes.side_effect = lambda *_: events.append("routes")
                helper.apply_warp_dns.side_effect = lambda *_: events.append("dns")
                helper.verify_warp_handshake.side_effect = lambda *_: events.append("verify")
                helper.start_warp_lease(self.lease_id, 1000, 1000, request)
                initial = profile.replace("PersistentKeepalive = 37", "PersistentKeepalive = 0")
                helper.configure_awg.assert_called_once_with(name, initial, process, None)
                self.assertEqual([mock.call(name, (peer, "0.0.0.0/0"), update) for update in expected_updates],
                                 interval.call_args_list)
                admission = ["preflight", "routes"] + ([] if egress_only else ["dns"])
                self.assertEqual([*admission, *expected_updates[:1], "verify", *expected_updates[1:]], events)
                helper.verify_warp_handshake.assert_called_once_with(
                    name, process, None, profile, 102 if seconds else 100,
                )
                self.assertEqual(profile, request["profile"])
                self.assertEqual("active", writes[-1]["phase"])

    def test_conflict_without_consent_never_enables_keepalive_or_disconnects_the_other_vpn(self):
        peer = helper.base64.b64encode(bytes(range(32))).decode("ascii")
        for egress_only in (False, True):
            request = warp_request(egress_only=egress_only)
            name = request["interfaceName"]
            profile = request["profile"] + f"[Peer]\nPublicKey = {peer}\nAllowedIPs = 0.0.0.0/0\nPersistentKeepalive = 37\n"
            request["profile"] = profile
            process = mock.Mock(pid=4242)
            with (
                self.subTest(egress_only=egress_only),
                self.prepared_start(request, process, cleanup=helper.cleanup_warp_state) as (writes, _),
                mock.patch.object(helper.os.path, "exists", return_value=True),
                mock.patch.object(helper, "query_ip_json", return_value=[]),
                mock.patch.object(helper, "describe_main_route_conflict", return_value=("main", "tun0", "openvpn")),
                mock.patch.object(helper, "recognize_vpn_handover",
                                  return_value=("network-manager", ("vpn-id", "vpn"), None, None)),
                mock.patch.object(helper, "disconnect_network_manager_vpn") as disconnect,
                mock.patch.object(helper, "set_egress_handshake_interval") as interval,
                mock.patch.object(helper, "terminate_owned_process"),
                mock.patch.object(helper, "remove_awg_socket"),
                mock.patch.object(helper, "remove_state") as remove,
            ):
                with self.assertRaises(helper.RouteConflictError):
                    helper.start_warp_lease(self.lease_id, 1000, 1000, request)
                initial = profile.replace("PersistentKeepalive = 37", "PersistentKeepalive = 0")
                helper.configure_awg.assert_called_once_with(name, initial, process, None)
                helper.run_ip.assert_any_call(["link", "set", "dev", name, "up"])
                disconnect.assert_not_called()
                helper.apply_warp_routes.assert_not_called()
                helper.apply_warp_dns.assert_not_called()
                interval.assert_not_called()
                helper.verify_warp_handshake.assert_not_called()
                process.wait.assert_called_once_with(timeout=helper.AWG_STOP_TIMEOUT_SECONDS)
                remove.assert_called_once_with(self.lease_id)
                self.assertEqual([], writes[-1]["handoffConnections"])
                self.assertNotIn("active", [entry["phase"] for entry in writes])
                self.assertEqual(profile, request["profile"])

    def test_keepalive_failure_without_handover_rolls_back_full_routes_and_dns(self):
        request = warp_request()
        name = request["interfaceName"]
        request["plan"].update(bridgeRouteTables=[], tunnelRoutes=["0.0.0.0/0", "::/0"], bypassRoutes=[])
        peer = helper.base64.b64encode(bytes(range(32))).decode("ascii")
        request["profile"] += f"[Peer]\nPublicKey = {peer}\nAllowedIPs = 0.0.0.0/0\nPersistentKeepalive = 37\n"
        apply_routes = helper.apply_warp_routes
        process = mock.Mock(pid=4242)
        with (
            self.prepared_start(request, process, cleanup=helper.cleanup_warp_state) as (writes, _),
            mock.patch.object(helper, "validate_route_network_state", return_value=False),
            mock.patch.object(helper, "apply_warp_routes", apply_routes),
            mock.patch.object(helper, "add_route_operation") as add,
            mock.patch.object(helper, "remove_route_operation") as undo,
            mock.patch.object(helper, "revert_warp_dns") as revert,
            mock.patch.object(helper, "set_egress_handshake_interval",
                              side_effect=helper.HelperError("keepalive failed")) as interval,
            mock.patch.object(helper, "terminate_owned_process"),
            mock.patch.object(helper, "remove_awg_socket"),
            mock.patch.object(helper, "remove_state") as remove,
        ):
            with self.assertRaisesRegex(helper.HelperError, "keepalive failed"):
                helper.start_warp_lease(self.lease_id, 1000, 1000, request)
            interval.assert_called_once_with(name, (peer, "0.0.0.0/0"), 37)
            helper.verify_warp_handshake.assert_not_called()
            self.assertTrue(add.called)
            self.assertEqual([call.args[0] for call in reversed(add.call_args_list)],
                             [call.args[0] for call in undo.call_args_list])
            revert.assert_called_once_with(name, "resolved", 42, self.lease_id)
            self.assertFalse(writes[-1]["dnsApplied"])
            self.assertEqual([], writes[-1]["applied"])
            process.wait.assert_called_once_with(timeout=helper.AWG_STOP_TIMEOUT_SECONDS)
            remove.assert_called_once_with(self.lease_id)
            self.assertNotIn("active", [entry["phase"] for entry in writes])

    def test_cancelled_handover_and_failed_keepalive_reap_child_and_restore_previous_vpn(self):
        request = warp_request(egress_only=True, consent_handover=True)
        peer = helper.base64.b64encode(bytes(range(32))).decode("ascii")
        request["profile"] += f"[Peer]\nPublicKey = {peer}\nAllowedIPs = 0.0.0.0/0\nPersistentKeepalive = 37\n"

        def handover(*args, **kwargs):
            self.record_handoff(*args, **kwargs)
            if cancel:
                cancelled.set()

        for cancel in (True, False):
            process = mock.Mock(pid=4242)
            cancelled = threading.Event()
            with (
                self.subTest(cancel=cancel),
                self.prepared_start(request, process, cleanup=helper.cleanup_warp_state) as (writes, _),
                mock.patch.object(helper, "validate_route_network_state", side_effect=handover),
                mock.patch.object(helper, "set_egress_handshake_interval",
                                  side_effect=helper.HelperError("keepalive failed")) as interval,
                mock.patch.object(helper, "terminate_owned_process"),
                mock.patch.object(helper, "remove_awg_socket"),
                mock.patch.object(helper, "selected_full_tunnel_devices", return_value=set()),
                mock.patch.object(helper, "restore_network_manager_vpns") as restore,
                mock.patch.object(helper, "remove_state") as remove,
            ):
                with self.assertRaisesRegex(helper.HelperError, "startup was cancelled" if cancel else "keepalive failed"):
                    helper.start_warp_lease(self.lease_id, 1000, 1000, request, cancelled)
                if cancel:
                    interval.assert_not_called()
                else:
                    interval.assert_called_once_with(request["interfaceName"], (peer, "0.0.0.0/0"), 37)
                helper.verify_warp_handshake.assert_not_called()
                process.wait.assert_called_once_with(timeout=helper.AWG_STOP_TIMEOUT_SECONDS)
                restore.assert_called_once()
                self.assertEqual("tun0", restore.call_args.args[0]["handoffConnections"][0]["device"])
                remove.assert_called_once_with(self.lease_id)
                self.assertNotIn("active", [entry["phase"] for entry in writes])

    def test_idle_egress_revalidates_tun_and_child_after_keepalive_reset(self):
        request = warp_request(egress_only=True)
        name = request["interfaceName"]
        peer = helper.base64.b64encode(bytes(range(32))).decode("ascii")
        request["profile"] += f"[Peer]\nPublicKey = {peer}\nAllowedIPs = 0.0.0.0/0\nPersistentKeepalive = 0\n"
        check_tun = helper.ensure_tun_interface
        for change, message in (("exit", "process exited"), ("replace", "link identity changed"),
                                ("address", "addresses do not match"), ("mtu", "interface is not ready"),
                                ("cancel", "startup was cancelled")):
            process = mock.Mock(pid=4242)
            cancelled = threading.Event()
            link = {"flags": ["UP"], "mtu": 1280, "linkinfo": {"info_kind": "tun"}}
            addresses = [{"local": "10.64.0.2"}]

            def reset(interface, key, seconds):
                self.assertEqual((name, (peer, "0.0.0.0/0")), (interface, key))
                if seconds == 0:
                    if change == "exit":
                        process.poll.return_value = 1
                    elif change == "replace":
                        link_index.return_value = 43
                    elif change == "address":
                        addresses.clear()
                    elif change == "mtu":
                        link["mtu"] = 1400

            def query(arguments):
                if arguments == ["-d", "link", "show", "dev", name]:
                    return [link]
                self.assertEqual(["address", "show", "dev", name], arguments)
                if change == "cancel":
                    cancelled.set()
                return [{"addr_info": addresses}]

            with (
                self.subTest(change=change),
                self.prepared_start(request, process, cleanup=helper.cleanup_warp_state) as (writes, _),
                mock.patch.object(helper, "validate_route_network_state"),
                mock.patch.object(helper, "set_egress_handshake_interval", side_effect=reset) as interval,
                mock.patch.object(helper, "ensure_tun_interface", check_tun),
                mock.patch.object(helper.socket, "if_nametoindex", return_value=42) as link_index,
                mock.patch.object(helper, "query_ip_json", side_effect=query),
                mock.patch.object(helper, "terminate_owned_process"),
                mock.patch.object(helper, "remove_awg_socket"),
                mock.patch.object(helper, "remove_state") as remove,
            ):
                with self.assertRaisesRegex(helper.HelperError, message):
                    helper.start_warp_lease(self.lease_id, 1000, 1000, request, cancelled)
                self.assertEqual([mock.call(name, (peer, "0.0.0.0/0"), seconds) for seconds in (25, 0)],
                                 interval.call_args_list)
                self.assertNotIn("active", [state["phase"] for state in writes])
                process.wait.assert_called_once_with(timeout=helper.AWG_STOP_TIMEOUT_SECONDS)
                remove.assert_called_once_with(self.lease_id)

    def test_cancellation_during_route_or_handshake_never_publishes_active_session(self):
        apply_routes = helper.apply_warp_routes
        for stage in ("route", "handshake"):
            with self.subTest(stage=stage):
                cancelled = threading.Event()
                request = warp_request()
                request["plan"].update(bridgeRouteTables=[], tunnelRoutes=["0.0.0.0/0", "::/0"], bypassRoutes=[])
                process = mock.Mock(pid=4242)
                cleanup = mock.Mock()
                with self.prepared_start(request, process, cleanup=cleanup) as (writes, _), \
                        mock.patch.object(helper, "validate_route_network_state"), \
                        mock.patch.object(helper, "apply_warp_routes", apply_routes), \
                        mock.patch.object(helper, "add_route_operation") as add, \
                        mock.patch.object(helper, "apply_warp_dns") as dns, \
                        mock.patch.object(helper, "verify_warp_handshake") as verify:
                    if stage == "route":
                        add.side_effect = lambda *_: cancelled.set()
                    else:
                        verify.side_effect = lambda *_: cancelled.set()
                    with self.assertRaisesRegex(helper.HelperError, "cancelled|interrupted"):
                        helper.start_warp_lease(self.lease_id, 1000, 1000, request, cancelled)
                cleanup.assert_called_once()
                self.assertNotIn("active", [entry["phase"] for entry in writes])
                if stage == "route":
                    add.assert_called_once()
                    dns.assert_not_called()
                    verify.assert_not_called()
                else:
                    dns.assert_called_once()
                    self.assertTrue(writes[-1]["dnsApplied"])

    def test_partial_dns_failure_retries_journal_then_reconnects_with_both_route_families(self):
        request = warp_request()
        name = request["interfaceName"]
        request["plan"] = helper.validate_routes_request({
            "version": helper.PLAN_VERSION, "mode": "routes", "interfaceName": name,
            "addresses": ["10.64.0.2/32", "2001:db8::2/128"], "mtu": 1280,
            "fwmark": helper.FWMARK, "tunnelRoutes": ["0.0.0.0/0", "::/0"], "bypassRoutes": [],
        })
        request["dnsServers"] = ["1.1.1.1", "2606:4700:4700::1111"]
        routes = set()
        resolver = []
        process = mock.Mock(pid=4242)
        apply_routes, apply_dns = helper.apply_warp_routes, helper.apply_warp_dns

        def network(command, allow_missing=False):
            if command[0] not in ("-4", "-6"):
                return
            key = tuple(command[:2] + command[3:])
            if command[2] == "add":
                self.assertNotIn(key, routes)
                routes.add(key)
            else:
                self.assertEqual("del", command[2])
                self.assertTrue(allow_missing)
                routes.remove(key)

        def resolve(command):
            resolver.append(command)
            if len(resolver) == 2:
                raise helper.ResolverInspectionError("domain setting timed out")
            if len(resolver) == 3:
                raise helper.ResolverInspectionError("revert timed out")

        with self.prepared_start(request, process, cleanup=helper.cleanup_warp_state) as (writes, _), \
                mock.patch.object(helper, "validate_route_network_state"), \
                mock.patch.object(helper, "apply_warp_routes", apply_routes), \
                mock.patch.object(helper, "apply_warp_dns", apply_dns), \
                mock.patch.object(helper, "run_ip", side_effect=network), \
                mock.patch.object(helper, "require_early_local_guard"), \
                mock.patch.object(helper, "run_resolvectl", side_effect=resolve), \
                mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "terminate_owned_process"), \
                mock.patch.object(helper, "remove_awg_socket"), \
                mock.patch.object(helper, "remove_state") as remove:
            with self.assertRaises(helper.WarpStartupCleanupError):
                helper.start_warp_lease(self.lease_id, 1000, 1000, request)
            remove.assert_not_called()
            self.assertFalse(routes)
            self.assertEqual([["dns", "42", *request["dnsServers"]], ["domain", "42", "~."],
                              ["revert", "42"]], resolver)
            retained = helper.validate_warp_state(copy.deepcopy(writes[-1]), self.lease_id)
            self.assertEqual("stopping", retained["phase"])
            self.assertTrue(retained["dnsApplied"])
            self.assertEqual([], retained["applied"])
            helper.cleanup_warp_state(retained)
            self.assertEqual(["revert", "42"], resolver[-1])
            remove.assert_called_once_with(self.lease_id)

            helper.start_warp_lease(self.lease_id, 1000, 1000, request)
            active = helper.validate_warp_state(copy.deepcopy(writes[-1]), self.lease_id)
            self.assertEqual("active", active["phase"])
            self.assertEqual(42, active["linkIndex"])
            for invalid in (False, 0, -1, "42", 2147483648):
                with self.subTest(invalid=invalid), self.assertRaises(helper.HelperError):
                    helper.validate_warp_state(dict(active, linkIndex=invalid), self.lease_id)
            self.assertEqual(["default-route", "42", "yes"], resolver[-1])
            for family, default in (("-4", "0.0.0.0/0"), ("-6", "::/0")):
                self.assertIn((family, "route", "table", str(helper.ROUTE_TABLE), default, "dev", name), routes)
                self.assertIn((family, "route", "unreachable", "default", "table", str(helper.ROUTE_TABLE),
                               "metric", str(helper.ROUTE_GUARD_METRIC)), routes)
            helper.cleanup_warp_state(active)
            self.assertFalse(routes)
            self.assertEqual(["revert", "42"], resolver[-1])
            self.assertEqual(2, remove.call_count)

    def prepared_start(self, request, process, cleanup=None):
        stack = contextlib.ExitStack()
        process.poll.return_value = None
        directory = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        (directory / "resolv.conf").write_text("nameserver 127.0.0.53\n")
        (directory / "nsswitch.conf").write_text("hosts: files dns\n")
        stack.enter_context(mock.patch.object(helper, "RESOLV_CONF", str(directory / "resolv.conf")))
        stack.enter_context(mock.patch.object(helper, "NSSWITCH_CONF", str(directory / "nsswitch.conf")))
        writes = []
        listeners = []

        class Listener:
            closed = False

            def bind(self, _path):
                return None

            def listen(self, _backlog):
                return None

            def close(self):
                self.closed = True

        def create_listener(*_arguments):
            listener = Listener()
            listeners.append(listener)
            return listener

        stack.enter_context(mock.patch.object(helper.os.path, "lexists", return_value=False))
        stack.enter_context(mock.patch.object(helper, "lease_files", return_value=[]))
        stack.enter_context(mock.patch.object(helper, "read_state", return_value=None))
        stack.enter_context(mock.patch.object(helper, "ensure_awg_uapi_directory"))
        stack.enter_context(mock.patch.object(helper, "ensure_no_route_lease"))
        stack.enter_context(mock.patch.object(helper, "write_state", side_effect=lambda state, create=False: writes.append(copy.deepcopy(state))))
        stack.enter_context(mock.patch.object(helper, "create_warp_tun", return_value=19))
        stack.enter_context(mock.patch.object(helper.socket, "socket", side_effect=create_listener))
        stack.enter_context(mock.patch.object(helper.os, "chmod"))
        stack.enter_context(mock.patch.object(helper.os, "set_inheritable"))
        stack.enter_context(mock.patch.object(helper.os, "close"))
        stack.enter_context(mock.patch.object(helper, "start_warp_process", return_value=(process, 25)))
        stack.enter_context(mock.patch.object(helper, "wait_for_warp_process_privileges", return_value=True))
        stack.enter_context(mock.patch.object(helper, "configure_awg"))
        stack.enter_context(mock.patch.object(helper, "run_ip"))
        stack.enter_context(mock.patch.object(helper, "active_interface", return_value=True))
        stack.enter_context(mock.patch.object(helper, "ensure_tun_interface"))
        stack.enter_context(mock.patch.object(helper, "apply_warp_routes"))
        stack.enter_context(mock.patch.object(helper, "apply_warp_dns"))
        stack.enter_context(mock.patch.object(helper, "verify_warp_handshake"))
        stack.enter_context(mock.patch.object(helper, "cleanup_warp_state", side_effect=cleanup))
        stack.request = request
        stack.writes = writes
        stack.listeners = listeners
        return _PreparedStart(stack, writes, listeners)

    @staticmethod
    def record_handoff(_interface_name, allow_managed_vpn_handover, on_handoff, **_kwargs):
        if allow_managed_vpn_handover:
            on_handoff({"uuid": "87654321-4321-4321-4321-cba987654321", "type": "vpn", "device": "tun0"})


class _PreparedStart:
    def __init__(self, stack, writes, listeners):
        self.stack = stack
        self.writes = writes
        self.listeners = listeners

    def __enter__(self):
        self.stack.__enter__()
        return self.writes, self.listeners

    def __exit__(self, *exception):
        return self.stack.__exit__(*exception)


def warp_request(egress_only=False, consent_handover=False):
    return {
        "interfaceName": "ozero123456789",
        **({"egressFamilies": [4]} if egress_only else {}),
        "plan": {
            "mtu": 1280,
            "addresses": ["10.64.0.2/32"],
            "egressOnly": egress_only,
        },
        "dnsServers": ["1.1.1.1"],
        "consentHandover": consent_handover,
        **({"handoverIdentity": {
            "interfaceName": "tun0", "interfaceIndex": 7, "manager": "systemd-wg-quick",
        }} if consent_handover else {}),
        "profile": "[Interface]\nPrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=\n",
    }


if __name__ == "__main__":
    unittest.main()
