import contextlib
import copy
import importlib.machinery
import importlib.util
import io
from pathlib import Path
import threading
import unittest
from unittest import mock
from desktop.tests.helper_source_module import pin_tunnel_link_index


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_remaining_lease", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


LEASE_ID = "01234567-89ab-cdef-0123-456789abcdef"


def plan(**overrides):
    value = {
        "interfaceName": "ozero0",
        "externalTunnel": False,
        "egressOnly": False,
        "bypassLan": False,
        "consentHandover": False,
        "bridgeRouteTables": [],
        "dnsServers": [],
        "tunnelRoutes": ["0.0.0.0/0"],
        "bypassRoutes": [],
        "addresses": [],
        "mtu": 1500,
    }
    value.update(overrides)
    if value.get("consentHandover") is True and "handoverIdentity" not in value:
        value["handoverIdentity"] = {
            "interfaceName": "tun0", "interfaceIndex": 7, "manager": "systemd-wg-quick",
        }
    return value


class HelperStartRoutesCoverageTest(unittest.TestCase):
    def setUp(self):
        pin_tunnel_link_index(self, helper)

    def test_session_cancel_during_route_install_rolls_back_without_next_operation(self):
        cancelled = threading.Event()
        operations = [{"kind": "first"}, {"kind": "second"}]
        installed = []
        rolled_back = []

        def install(operation, _plan, _backend, link_index, owner):
            self.assertEqual((42, LEASE_ID), (link_index, owner))
            installed.append(operation)
            cancelled.set()

        def rollback(state):
            rolled_back.extend(state["applied"])

        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                mock.patch.object(helper, "lease_files", return_value=[]), \
                mock.patch.object(helper.os.path, "lexists", return_value=False), \
                mock.patch.object(helper, "ensure_no_route_lease"), \
                mock.patch.object(helper, "find_active_hev_lease", return_value={"uuid": "tunnel"}), \
                mock.patch.object(helper, "ensure_tun_interface"), \
                mock.patch.object(helper, "validate_bridge_route_tables_available"), \
                mock.patch.object(helper, "validate_route_network_state"), \
                mock.patch.object(helper, "write_state"), \
                mock.patch.object(helper, "planned_route_operations", return_value=operations), \
                mock.patch.object(helper, "add_route_operation", side_effect=install), \
                mock.patch.object(helper, "rollback_routes", side_effect=rollback), \
                self.assertRaisesRegex(helper.HelperError, "interrupted"):
            helper.start_session_lease(LEASE_ID, 1000, 1000, dict(plan(), mode="routes"), cancelled, None)
        self.assertEqual(operations[:1], installed)
        self.assertEqual(operations[:1], rolled_back)

    def start(self, route_plan, network=None, bridge=None, operations=None, interrupted=False,
              rollback=None, restore_failure=None, cancel_event=None, add_result=None):
        network = network or mock.Mock()
        bridge = bridge or mock.Mock()
        operations = operations if operations is not None else []
        with mock.patch.object(helper.os.path, "lexists", return_value=False), \
                mock.patch.object(helper, "ensure_no_route_lease"), \
                mock.patch.object(helper, "find_active_hev_lease", return_value={"uuid": "tunnel"}) as hev, \
                mock.patch.object(helper, "find_active_fptn_tun_lease", return_value={"uuid": "fptn"}) as fptn, \
                mock.patch.object(helper, "find_active_urnetwork_tun_lease", return_value={"uuid": "urnet"}) as urnet, \
                mock.patch.object(helper, "find_active_singbox_tun_lease", return_value={"uuid": "singbox"}) as singbox, \
                mock.patch.object(helper, "ensure_singbox_tun_interface") as ensure_singbox, \
                mock.patch.object(helper, "ensure_tun_interface") as ensure_tun, \
                mock.patch.object(helper, "validate_bridge_route_tables_available", side_effect=bridge), \
                mock.patch.object(helper, "validate_route_network_state", side_effect=network) as validate_network, \
                mock.patch.object(helper, "validate_handoff_connections", side_effect=lambda rows: rows), \
                mock.patch.object(helper, "write_state") as write, \
                mock.patch.object(helper, "planned_route_operations", return_value=operations), \
                mock.patch.object(helper, "add_route_operation", return_value=add_result) as add, \
                mock.patch.object(helper, "rollback_routes", side_effect=rollback) as rollback_routes, \
                mock.patch.object(helper, "restore_managed_vpns", side_effect=restore_failure) as restore, \
                mock.patch.object(helper, "remove_state") as remove, \
                mock.patch.object(helper, "STOP_REQUESTED", interrupted):
            try:
                helper.start_routes(LEASE_ID, 1000, route_plan, cancel_event)
            except helper.HelperError as failure:
                return failure, (hev, fptn, urnet, singbox, ensure_singbox, ensure_tun, validate_network,
                                 write, add, rollback_routes, restore, remove)
        return None, (hev, fptn, urnet, singbox, ensure_singbox, ensure_tun, validate_network,
                      write, add, rollback_routes, restore, remove)

    def test_start_routes_selects_the_owned_tunnel_and_commits_operations(self):
        ops = [{"kind": "tunnel_route", "value": "0.0.0.0/0"}]
        failure, calls = self.start(plan(), operations=ops)
        self.assertIsNone(failure)
        hev, fptn, urnet, singbox, ensure_singbox, ensure_tun, _, write, add, rollback, _, _ = calls
        hev.assert_called_once_with(1000, "ozero0")
        fptn.assert_not_called()
        urnet.assert_not_called()
        singbox.assert_not_called()
        ensure_singbox.assert_not_called()
        ensure_tun.assert_called_once_with("ozero0", plan())
        add.assert_called_once_with(ops[0], plan(), None, 42, LEASE_ID)
        rollback.assert_not_called()
        self.assertEqual("active", write.call_args.args[0]["phase"])

    def test_owned_nft_dns_snapshot_is_journaled_for_non_policy_tunnels(self):
        operation = {"kind": "dns", "servers": ["9.9.9.9"]}
        fingerprint = "a" * 64
        for interface, external in (("ozero0", False), (helper.POLICY_TUN_INTERFACE, True),
                                    ("ozero-fptn", True), ("ozero-urnet", True)):
            with self.subTest(interface=interface), mock.patch.object(helper, "warp_dns_backend", return_value="nftables"):
                failure, calls = self.start(plan(interfaceName=interface, externalTunnel=external),
                                            operations=[operation], add_result=fingerprint)
                self.assertIsNone(failure)
                state = calls[7].call_args.args[0]
                self.assertEqual("active", state["phase"])
                self.assertEqual(fingerprint, state["dnsGuardFingerprint"])
                self.assertEqual([operation], state["applied"])

    def test_preflight_failure_honors_pending_yield_before_restore(self):
        cancelled = threading.Event()
        cancelled.begin_rollback = lambda: True

        def handoff_then_fail(_interface, allow_managed_vpn_handover, on_handoff, **_kwargs):
            on_handoff({"uuid": "vpn-id", "type": "vpn", "device": "tun9"})
            raise helper.HelperError("network conflict")

        failure, calls = self.start(plan(consentHandover=True), network=handoff_then_fail, cancel_event=cancelled)
        self.assertRegex(str(failure), "network conflict")
        restored_state = calls[10].call_args.args[0]
        self.assertEqual([], restored_state["handoffConnections"])
        calls[10].assert_called_once_with(restored_state, preserve_on_conflict=True)
        calls[11].assert_called_once_with(LEASE_ID)

    def test_start_routes_resolves_each_external_tunnel_kind(self):
        cases = (
            ("ozero-fptn", "fptn"),
            (helper.POLICY_TUN_INTERFACE, "singbox"),
            ("ozero-urnet", "urnet"),
        )
        for interface, owner in cases:
            with self.subTest(interface=interface):
                failure, calls = self.start(plan(interfaceName=interface, externalTunnel=True))
                self.assertIsNone(failure)
                hev, fptn, urnet, singbox, ensure_singbox, _, _, write, _, _, _, _ = calls
                self.assertEqual(owner == "fptn", fptn.called)
                self.assertEqual(owner == "urnet", urnet.called)
                self.assertEqual(owner == "singbox", singbox.called)
                self.assertEqual(owner == "singbox", ensure_singbox.called)
                self.assertEqual(owner not in {"fptn", "urnet", "singbox"}, hev.called)
                self.assertEqual(owner, write.call_args.args[0]["tunnelUuid"])

    def test_start_routes_preflight_and_route_failures_restore_journaled_state(self):
        failure, calls = self.start(plan(), bridge=helper.HelperError("tables busy"))
        self.assertRegex(str(failure), "tables busy")
        calls[6].assert_not_called()

        def handoff_then_fail(_interface, allow_managed_vpn_handover, on_handoff, **_kwargs):
            self.assertTrue(allow_managed_vpn_handover)
            on_handoff({"uuid": "vpn-id", "type": "vpn", "device": "tun9"})
            raise helper.HelperError("network conflict")

        failure, calls = self.start(
            plan(consentHandover=True), network=handoff_then_fail,
        )
        self.assertRegex(str(failure), "network conflict")
        calls[10].assert_called_once_with(mock.ANY, preserve_on_conflict=True)
        calls[11].assert_called_once_with(LEASE_ID)

        failure, _ = self.start(
            plan(consentHandover=True), network=handoff_then_fail,
            restore_failure=helper.HelperError("restore failed"),
        )
        self.assertRegex(str(failure), "could not be restored")

        failure, calls = self.start(plan(), operations=[{"kind": "mark_rule"}], interrupted=True)
        self.assertRegex(str(failure), "interrupted")
        calls[9].assert_called_once_with(mock.ANY)

        failure, _ = self.start(
            plan(), operations=[{"kind": "mark_rule"}], interrupted=True,
            rollback=helper.HelperError("rollback failed"),
        )
        self.assertRegex(str(failure), "rollback is incomplete")


class HelperWarpLeaseCoverageTest(unittest.TestCase):
    def request(self, egress_only=False):
        return {
            "interfaceName": "ozero0",
            "profile": "[Interface]\nPrivateKey = test\n",
            **({"egressFamilies": [4]} if egress_only else {}),
            "plan": {"mtu": 1380, "addresses": ["10.0.0.1/32"], "egressOnly": egress_only},
            "dnsServers": ["9.9.9.9"],
            "consentHandover": True,
            "handoverIdentity": {
                "interfaceName": "tun0", "interfaceIndex": 7, "manager": "systemd-wg-quick",
            },
        }

    def start_with_mocks(self, request, cancel_event=None, wait_ready=True, cleanup_failure=None,
                         active=True, route_preflight=None, dns_backend="nftables"):
        listener = mock.Mock()
        process = mock.Mock(pid=42)
        process.poll.return_value = None
        snapshots = []
        fingerprint = "a" * 64 if dns_backend == "nftables" else None
        with contextlib.ExitStack() as stack:
            stack.enter_context(mock.patch.object(helper.os.path, "lexists", return_value=False))
            stack.enter_context(mock.patch.object(helper, "lease_files", return_value=[]))
            stack.enter_context(mock.patch.object(helper, "ensure_awg_uapi_directory"))
            stack.enter_context(mock.patch.object(helper, "ensure_no_route_lease"))
            write = stack.enter_context(mock.patch.object(
                helper, "write_state", side_effect=lambda state, **_: snapshots.append(copy.deepcopy(state)),
            ))
            create_tun = stack.enter_context(mock.patch.object(helper, "create_warp_tun", return_value=7))
            stack.enter_context(mock.patch.object(helper.socket, "socket", return_value=listener))
            stack.enter_context(mock.patch.object(helper.socket, "if_nametoindex", return_value=42))
            stack.enter_context(mock.patch.object(helper.os, "chmod"))
            stack.enter_context(mock.patch.object(helper.os, "set_inheritable"))
            stack.enter_context(mock.patch.object(helper.os, "close"))
            stack.enter_context(mock.patch.object(helper, "start_warp_process", return_value=(process, 12)))
            stack.enter_context(mock.patch.object(helper, "wait_for_warp_process_privileges", return_value=wait_ready))
            configure = stack.enter_context(mock.patch.object(helper, "configure_awg"))
            run_ip = stack.enter_context(mock.patch.object(helper, "run_ip"))
            stack.enter_context(mock.patch.object(helper, "active_interface", return_value=active))
            stack.enter_context(mock.patch.object(helper, "ensure_tun_interface"))
            validate_routes = stack.enter_context(mock.patch.object(
                helper, "validate_route_network_state", side_effect=route_preflight,
            ))
            apply_routes = stack.enter_context(mock.patch.object(helper, "apply_warp_routes"))
            stack.enter_context(mock.patch.object(helper, "warp_dns_backend", return_value=dns_backend))
            apply_dns = stack.enter_context(mock.patch.object(helper, "apply_warp_dns", return_value=fingerprint))
            def verify_handshake(*_args):
                expected = None if request["plan"]["egressOnly"] else fingerprint
                self.assertEqual(expected, snapshots[-1].get("dnsGuardFingerprint"))
            handshake = stack.enter_context(mock.patch.object(
                helper, "verify_warp_handshake", side_effect=verify_handshake,
            ))
            cleanup = stack.enter_context(mock.patch.object(
                helper, "cleanup_warp_state", side_effect=cleanup_failure,
            ))
            try:
                result = helper.start_warp_lease(LEASE_ID, 1000, 1000, request, cancel_event)
                failure = None
            except helper.HelperError as error:
                result, failure = None, error
        return result, failure, (listener, process, write, create_tun, configure, run_ip,
                                 validate_routes, apply_routes, apply_dns, handshake, cleanup)

    def test_start_warp_lease_runs_tun_handshake_dns_and_returns_active_process(self):
        for egress_only in (False, True):
            with self.subTest(egress_only=egress_only):
                result, failure, calls = self.start_with_mocks(self.request(egress_only))
                self.assertIsNone(failure)
                listener, process, write, tun, configure, run_ip, validate, routes, dns, handshake, cleanup = calls
                self.assertEqual((process, 12), result)
                self.assertEqual("active", write.call_args.args[0]["phase"])
                tun.assert_called_once_with("ozero0")
                configure.assert_called_once_with("ozero0", self.request(egress_only)["profile"], process, None)
                self.assertEqual(3, run_ip.call_count)
                validate.assert_called_once_with("ozero0", allow_managed_vpn_handover=True, on_handoff=mock.ANY,
                                                 early_capture=True,
                                                 expected_handover_identity={"interfaceName": "tun0",
                                                     "interfaceIndex": 7, "manager": "systemd-wg-quick"})
                routes.assert_called_once()
                self.assertEqual(not egress_only, dns.called)
                self.assertEqual([4] if egress_only else None, write.call_args.args[0].get("egressFamilies"))
                handshake.assert_called_once_with("ozero0", process, None, self.request(egress_only)["profile"], mock.ANY)
                self.assertGreater(handshake.call_args.args[4], 0)
                cleanup.assert_not_called()
                listener.close.assert_called_once_with()

    def test_resolved_warp_lease_does_not_record_nft_guard_fingerprint(self):
        result, failure, calls = self.start_with_mocks(self.request(), dns_backend="resolved")
        self.assertIsNone(failure)
        self.assertIsNotNone(result)
        state = calls[2].call_args.args[0]
        self.assertEqual("resolved", state["dnsBackend"])
        self.assertNotIn("dnsGuardFingerprint", state)

    def test_start_warp_lease_cancellation_and_failed_preflight_clean_up(self):
        cancelled = threading.Event()
        cancelled.set()
        result, failure, calls = self.start_with_mocks(self.request(), cancelled)
        self.assertIsNone(result)
        self.assertRegex(str(failure), "cancelled")
        calls[3].assert_not_called()
        calls[10].assert_called_once()

        result, failure, calls = self.start_with_mocks(self.request(), wait_ready=False)
        self.assertIsNone(result)
        self.assertRegex(str(failure), "could not be verified")
        calls[10].assert_called_once()

        result, failure, calls = self.start_with_mocks(
            self.request(), cancel_event=cancelled, cleanup_failure=helper.HelperError("dirty"),
        )
        self.assertRegex(str(failure), "cleanup is incomplete")

    def test_start_warp_lease_checks_resource_conflicts_and_cleans_partial_start(self):
        request = self.request()
        with mock.patch.object(helper.os.path, "lexists", return_value=True), \
                self.assertRaisesRegex(helper.HelperError, "lease with this ID already exists"):
            helper.start_warp_lease(LEASE_ID, 1000, 1000, request)

        with mock.patch.object(helper.os.path, "lexists", side_effect=[False, False, False]), \
                mock.patch.object(helper, "lease_files", return_value=["other"]), \
                mock.patch.object(helper, "read_state", return_value={"uid": 1000}), \
                self.assertRaisesRegex(helper.HelperError, "Another Ozero tunnel session"):
            helper.start_warp_lease(LEASE_ID, 1000, 1000, request)

        with mock.patch.object(helper.os.path, "lexists", side_effect=[False, True]), \
                mock.patch.object(helper, "lease_files", return_value=[]), \
                self.assertRaisesRegex(helper.HelperError, "requested WARP interface already exists"):
            helper.start_warp_lease(LEASE_ID, 1000, 1000, request)

        with mock.patch.object(helper.os.path, "lexists", side_effect=[False, False, True]), \
                mock.patch.object(helper, "lease_files", return_value=[]), \
                mock.patch.object(helper, "ensure_awg_uapi_directory"), \
                self.assertRaisesRegex(helper.HelperError, "UAPI socket already exists"):
            helper.start_warp_lease(LEASE_ID, 1000, 1000, request)

        cancel = mock.Mock()
        cancel.is_set.side_effect = [False, True]
        result, failure, calls = self.start_with_mocks(request, cancel_event=cancel)
        self.assertRegex(str(failure), "cancelled")
        self.assertIsNone(result)
        calls[0].close.assert_called_once_with()
        self.assertTrue(calls[1].poll.called is False)

        result, failure, calls = self.start_with_mocks(request, active=False)
        self.assertRegex(str(failure), "interface did not become ready")
        calls[6].assert_not_called()

    def test_start_warp_lease_journals_consented_handover_before_route_setup(self):
        handoff = {"uuid": "11111111-1111-4111-8111-111111111111", "type": "vpn", "device": "tun9"}

        def report_handoff(_interface, allow_managed_vpn_handover, on_handoff, **_kwargs):
            self.assertTrue(allow_managed_vpn_handover)
            on_handoff(handoff)

        result, failure, calls = self.start_with_mocks(self.request(), route_preflight=report_handoff)
        self.assertIsNone(failure)
        self.assertIsNotNone(result)
        self.assertEqual([handoff], calls[2].call_args.args[0]["handoffConnections"])


class HelperHevSupervisorCoverageTest(unittest.TestCase):
    def run_with(self, stop=False, process_exit=None, readable=None, chunk=b"", identity=True,
                 interface=True, state=None, time_values=None, output=None, poll_values=None):
        process = mock.Mock(pid=42)
        process.poll.return_value = process_exit
        if poll_values is not None:
            process.poll.side_effect = poll_values
        stdin = mock.Mock()
        stdin.fileno.return_value = 23
        output = output or io.StringIO()
        with mock.patch.object(helper, "STOP_REQUESTED", stop), \
                mock.patch.object(helper.sys, "stdin", stdin), \
                mock.patch.object(helper.sys, "stdout", output), \
                mock.patch.object(helper.signal, "signal"), \
                mock.patch.object(helper.select, "select", side_effect=readable or [([], [], [])]), \
                mock.patch.object(helper.os, "read", return_value=chunk), \
                mock.patch.object(helper, "verify_hev_process_privileges", return_value=identity), \
                mock.patch.object(helper, "active_interface", return_value=interface), \
                mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                mock.patch.object(helper, "read_state", return_value=state), \
                mock.patch.object(helper, "write_state") as write, \
                mock.patch.object(helper, "stop_current_hev") as stop_current, \
                mock.patch.object(helper, "mark_hev_failed") as mark_failed, \
                mock.patch.object(helper, "cleanup_started_tunnel_after_failure") as cleanup, \
                mock.patch.object(helper.time, "monotonic", side_effect=time_values or [0, 0, 0, 1]), \
                mock.patch.object(helper, "HEV_STARTUP_TIMEOUT_SECONDS", 1), \
                mock.patch.object(helper, "HEV_HEALTH_CHECK_INTERVAL_SECONDS", 0):
            try:
                result = helper.supervise_hev(LEASE_ID, 1000, 1000, process, 12, "ozero0")
                failure = None
            except helper.HelperError as error:
                result, failure = None, error
        return result, failure, (process, output, write, stop_current, mark_failed, cleanup)

    def test_supervisor_stops_on_shutdown_exit_and_control_eof(self):
        result, failure, calls = self.run_with(stop=True)
        self.assertEqual(0, result)
        self.assertIsNone(failure)
        calls[3].assert_called_once()

        result, failure, calls = self.run_with(process_exit=0)
        self.assertEqual(1, result)
        self.assertIsNone(failure)
        calls[3].assert_called_once()

        result, failure, calls = self.run_with(process_exit=5)
        self.assertEqual(5, result)
        calls[3].assert_called_once()

        state = {"mode": "hev", "uid": 1000, "pid": 42, "startTicks": 12, "phase": "starting"}
        result, failure, calls = self.run_with(
            identity=True, interface=True, state=state, readable=[([], [], []), ([23], [], [])], chunk=b"",
        )
        self.assertEqual(0, result)
        self.assertIsNone(failure)
        self.assertIn("READY", calls[1].getvalue())
        calls[2].assert_called_once_with(state)
        calls[3].assert_called_once()

    def test_supervisor_rejects_control_data_mismatched_lease_and_startup_failures(self):
        result, failure, calls = self.run_with(readable=[([23], [], [])], chunk=b"unexpected")
        self.assertIsNone(result)
        self.assertRegex(str(failure), "unexpected data")
        calls[3].assert_called_once()

        result, failure, calls = self.run_with(
            identity=True, interface=True, state=None, readable=[([], [], [])],
        )
        self.assertEqual(1, result)
        self.assertIsNone(failure)
        calls[3].assert_called_once()

        result, failure, calls = self.run_with(identity=False, interface=False, time_values=[0, 2])
        self.assertIsNone(result)
        self.assertRegex(str(failure), "did not become ready")
        calls[5].assert_called_once()

        output = mock.Mock()
        output.write.side_effect = OSError("closed")
        state = {"mode": "hev", "uid": 1000, "pid": 42, "startTicks": 12, "phase": "starting"}
        result, failure, calls = self.run_with(identity=True, interface=True, state=state, output=output)
        self.assertEqual(1, result)
        self.assertIsNone(failure)
        calls[3].assert_called_once()

    def test_supervisor_handles_shutdown_exit_and_control_data_after_ready(self):
        state = {"mode": "hev", "uid": 1000, "pid": 42, "startTicks": 12, "phase": "starting"}
        result, failure, calls = self.run_with(
            stop=_StopFlag([False, True]), identity=True, interface=True, state=state,
        )
        self.assertEqual(0, result)
        self.assertIsNone(failure)
        calls[3].assert_called_once()

        result, failure, calls = self.run_with(
            identity=True, interface=True, state=state, poll_values=[None, 9],
        )
        self.assertEqual(9, result)
        self.assertIsNone(failure)
        calls[4].assert_called_once_with(LEASE_ID, 1000)

        result, failure, calls = self.run_with(
            identity=True, interface=True, state=state,
            readable=[([], [], []), ([23], [], [])], chunk=b"unexpected",
        )
        self.assertIsNone(result)
        self.assertRegex(str(failure), "unexpected data")
        calls[3].assert_called_once()


class _StopFlag:
    def __init__(self, values):
        self.values = iter(values)

    def __bool__(self):
        return next(self.values)


if __name__ == "__main__":
    unittest.main()
