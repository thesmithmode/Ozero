import contextlib
import importlib.machinery
import importlib.util
import io
import json
from pathlib import Path
import signal
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_remaining_paths", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)

from desktop.tests.helper_source_module import load_helper_with_sources
from desktop.tests.helper_source_module import pin_systemd_resolved_dns_backend
source_helper = load_helper_with_sources(
    "request_validation.py", module_name="test_helper_remaining_validation_and_startup_request_source",
)


LEASE_ID = "01234567-89ab-cdef-0123-456789abcdef"


def route_plan(**overrides):
    value = {
        "version": helper.PLAN_VERSION,
        "mode": "routes",
        "interfaceName": "ozero0",
        "addresses": [],
        "mtu": 1500,
        "fwmark": helper.FWMARK,
        "tunnelRoutes": ["0.0.0.0/0"],
        "bypassRoutes": [],
    }
    value.update(overrides)
    return value


class HelperRemainingValidationTest(unittest.TestCase):
    helper = helper
    def test_new_handover_consent_requires_identity_but_legacy_journal_restores(self):
        consented = route_plan(consentHandover=True)
        with self.assertRaisesRegex(self.helper.HelperError, "confirmed interface owner"):
            self.helper.validate_routes_request(consented)
        restored = self.helper.validate_routes_request(consented, restoring=True)
        self.assertTrue(restored["consentHandover"])
        self.assertNotIn("handoverIdentity", restored)

    def test_route_request_accepts_external_dns_and_owned_bridge_tables(self):
        normalized = self.helper.validate_routes_request(route_plan(
            interfaceName=self.helper.POLICY_TUN_INTERFACE,
            externalTunnel=True,
            dnsServers=["2001:4860:4860::8888", "9.9.9.9"],
            bridgeRouteTables=[self.helper.BRIDGE_TABLE_INDEX_BASE],
            consentHandover=True,
            handoverIdentity={"interfaceName": "tun0", "interfaceIndex": 7, "manager": "systemd-wg-quick"},
        ))
        self.assertEqual(["2001:4860:4860::8888", "9.9.9.9"], normalized["dnsServers"])
        self.assertEqual([self.helper.BRIDGE_TABLE_INDEX_BASE], normalized["bridgeRouteTables"])
        self.assertTrue(normalized["consentHandover"])

    def test_route_request_rejects_schema_flags_and_bridge_table_errors(self):
        invalid = (
            ({"mode": "routes"}, "schema is invalid"),
            (route_plan(version=True), "version or mode is unsupported"),
            (route_plan(mode="other"), "version or mode is unsupported"),
            (route_plan(mtu=True), "MTU is invalid"),
            (route_plan(fwmark=True), "fwmark is unsupported"),
            (route_plan(externalTunnel="yes"), "external tunnel is invalid"),
            (route_plan(interfaceName="ozero0", externalTunnel=True), "external tunnel is invalid"),
            (route_plan(bridgeRouteTables=[True]), "Bridge tables are invalid"),
            (route_plan(bridgeRouteTables=[self.helper.BRIDGE_TABLE_INDEX_BASE] * 2), "Bridge tables are invalid"),
            (route_plan(bridgeRouteTables=[self.helper.BRIDGE_TABLE_INDEX_BASE]), "Bridge route tables require"),
        )
        for value, message in invalid:
            with self.subTest(message=message), self.assertRaisesRegex(self.helper.HelperError, message):
                self.helper.validate_routes_request(value)

    def test_route_request_rejects_invalid_dns_and_repeated_addresses_or_routes(self):
        invalid = (
            (route_plan(dnsServers=["1.1.1.1"]), "DNS servers are invalid"),
            (route_plan(externalTunnel=True, interfaceName="ozero-fptn", dnsServers=["1.1.1.1 "]), "DNS servers are invalid"),
            (route_plan(externalTunnel=True, interfaceName="ozero-fptn", dnsServers=["1.1.1.1%eth0"]), "DNS servers are invalid"),
            (route_plan(externalTunnel=True, interfaceName="ozero-fptn", dnsServers=["not-an-ip"]), "DNS servers are invalid"),
            (route_plan(externalTunnel=True, interfaceName="ozero-fptn", dnsServers=["1.1.1.1", "1.1.1.1"]), "contain duplicates"),
            (route_plan(bypassLan=1), "LAN bypass setting is invalid"),
            (route_plan(egressOnly="true"), "egress-only setting is invalid"),
            (route_plan(consentHandover=1), "handover consent is invalid"),
            (route_plan(addresses=["10.0.0.1/32", "10.0.0.1/32"]), "duplicate addresses"),
            (route_plan(tunnelRoutes=["10.0.0.0/24", "10.0.0.0/24"]), "duplicate tunnel routes"),
            (route_plan(bypassRoutes=["192.0.2.1/32", "192.0.2.1/32"]), "duplicate bypass routes"),
        )
        for value, message in invalid:
            with self.subTest(message=message), self.assertRaisesRegex(self.helper.HelperError, message):
                self.helper.validate_routes_request(value)

    def test_route_request_enforces_egress_only_and_lan_bypass_route_sets(self):
        valid_egress = route_plan(egressOnly=True, tunnelRoutes=[])
        self.assertTrue(self.helper.validate_routes_request(valid_egress, allow_egress_only=True)["egressOnly"])
        with self.assertRaisesRegex(self.helper.HelperError, "not allowed"):
            self.helper.validate_routes_request(valid_egress)
        for value in (
            route_plan(egressOnly=True, tunnelRoutes=["0.0.0.0/0"]),
            route_plan(
                egressOnly=True, tunnelRoutes=[], externalTunnel=True,
                interfaceName="ozero-fptn", dnsServers=["1.1.1.1"],
            ),
            route_plan(
                egressOnly=True, tunnelRoutes=[], externalTunnel=True,
                interfaceName=self.helper.POLICY_TUN_INTERFACE,
                bridgeRouteTables=[self.helper.BRIDGE_TABLE_INDEX_BASE],
            ),
        ):
            with self.assertRaisesRegex(self.helper.HelperError, "Egress-only route plans"):
                self.helper.validate_routes_request(value, allow_egress_only=True)

        lan_routes = sorted(self.helper.LAN_PUBLIC_IPV4)
        self.assertTrue(self.helper.validate_routes_request(route_plan(tunnelRoutes=lan_routes, bypassLan=True))["bypassLan"])
        self.assertTrue(self.helper.validate_routes_request(
            route_plan(tunnelRoutes=lan_routes + ["2000::/3"], bypassLan=True),
        )["bypassLan"])
        with self.assertRaisesRegex(self.helper.HelperError, "validated public-unicast"):
            self.helper.validate_routes_request(route_plan(tunnelRoutes=["0.0.0.0/0"], bypassLan=True))

    def test_live_fakeip_host_bypass_is_refused_but_old_exact_cleanup_remains_readable(self):
        # A normal main-table host exception would take precedence over the
        # classifier's FakeIP route. Current admission must deny both ranges.
        plan = route_plan(interfaceName=self.helper.POLICY_TUN_INTERFACE, externalTunnel=True,
                          addresses=self.helper.POLICY_TUN_ADDRESSES, bypassLan=True,
                          tunnelRoutes=list(self.helper.LAN_PUBLIC_IPV4) + ["2000::/3"],
                          policyFakeIpV6=True)
        valid = self.helper.validate_routes_request(dict(plan, bypassRoutes=["198.20.0.1/32", "fc00:4000::1/128"]))
        self.assertEqual(["198.20.0.1/32", "fc00:4000::1/128"], valid["bypassRoutes"])
        for host in ("198.18.0.42/32", "fc00::42/128"):
            with self.subTest(host=host), self.assertRaisesRegex(self.helper.HelperError, "cannot target FakeIP"):
                self.helper.validate_routes_request(dict(plan, bypassRoutes=[host]))
            old = dict(plan, bypassRoutes=[host])
            old.pop("policyFakeIpV6")
            # Exactly the old rule can be read for cleanup; never admit it as a new start.
            self.assertEqual([host], self.helper.validate_routes_request(old, restoring=True)["bypassRoutes"])
            with self.assertRaisesRegex(self.helper.HelperError, "requires FakeIP protection"):
                self.helper.validate_routes_request(old)
        for bad, message in ((dict(plan, policyFakeIpV6=1), "Invalid policy TUN FakeIP protection"),
                             (dict(plan, addresses=self.helper.POLICY_TUN_IPV4_ADDRESSES),
                              "addresses and IPv6 routes do not match")):
            with self.subTest(bad=bad), self.assertRaisesRegex(self.helper.HelperError, message):
                self.helper.validate_routes_request(bad)

    def test_shared_address_and_network_parsers_reject_invalid_values(self):
        for value in (None, "", "10.0.0.1%eth0", "0.0.0.0/0", "224.0.0.1/32", "invalid"):
            with self.subTest(value=value), self.assertRaises(self.helper.HelperError):
                self.helper.parse_address(value)
        for value in (None, "", "10.0.0.0/8%eth0", "224.0.0.0/24", "invalid"):
            with self.subTest(value=value), self.assertRaises(self.helper.HelperError):
                self.helper.parse_network(value)
        for value in ("198.51.100.0/24", "0.0.0.0/32"):
            with self.subTest(value=value), self.assertRaises(self.helper.HelperError):
                self.helper.parse_network(value, host_only=True)
        for value in (None, [], ["value", "too many"]):
            with self.subTest(value=value), self.assertRaises(self.helper.HelperError):
                self.helper.require_list(value, 1, 1, "list is invalid")
        for value in ("eth0", "ozero" + "x" * 11):
            with self.subTest(value=value), self.assertRaises(self.helper.HelperError):
                self.helper.validate_interface_name(value)

    def test_state_validators_accept_supported_tun_lease_shapes_and_reject_corruption(self):
        fptn = {
            "version": self.helper.STATE_VERSION, "uuid": LEASE_ID, "uid": 1000,
            "mode": "fptn-tun", "phase": "active", "interfaceName": "ozero-fptn",
        }
        self.assertEqual("active", self.helper.validate_fptn_tun_state(fptn, LEASE_ID)["phase"])
        for key, value in (("version", True), ("uuid", "wrong"), ("uid", 0), ("phase", "unknown")):
            broken = dict(fptn, **{key: value})
            with self.subTest(key=key), self.assertRaisesRegex(self.helper.HelperError, "FPTN TUN lease state"):
                self.helper.validate_fptn_tun_state(broken, LEASE_ID)

        urnet = {
            "version": self.helper.STATE_VERSION, "uuid": LEASE_ID, "uid": 1000,
            "mode": "urnetwork-tun", "phase": "stopping", "interfaceName": "ozero-urnet",
            "addresses": ["100.64.0.1/32"], "mtu": 1400,
        }
        self.assertEqual(["100.64.0.1/32"], self.helper.validate_urnetwork_tun_state(urnet, LEASE_ID)["addresses"])
        with self.assertRaisesRegex(self.helper.HelperError, "URnetwork TUN lease state"):
            self.helper.validate_urnetwork_tun_state(dict(urnet, uid=0), LEASE_ID)

        singbox = {
            "version": self.helper.STATE_VERSION, "uuid": LEASE_ID, "uid": 1000,
            "mode": "singbox-tun", "phase": "starting", "interfaceName": self.helper.POLICY_TUN_INTERFACE,
            "addresses": self.helper.POLICY_TUN_IPV4_ADDRESSES, "mtu": self.helper.POLICY_TUN_MTU,
            "parentUuid": None,
        }
        self.assertIsNone(self.helper.validate_singbox_tun_state(singbox, LEASE_ID)["parentUuid"])
        parent_id = "11111111-1111-4111-8111-111111111111"
        self.assertEqual(parent_id, self.helper.validate_singbox_tun_state(
            dict(singbox, parentUuid=parent_id), LEASE_ID,
        )["parentUuid"])
        for broken in (dict(singbox, phase="unknown"), dict(singbox, uid=0), dict(singbox, parentUuid="bad")):
            with self.assertRaises(self.helper.HelperError):
                self.helper.validate_singbox_tun_state(broken, LEASE_ID)



class ExtractedHelperRemainingValidationTest(HelperRemainingValidationTest):
    helper = source_helper

class HelperRemainingStartupTest(unittest.TestCase):
    def setUp(self):
        pin_systemd_resolved_dns_backend(self, helper, source_helper)

    def test_create_warp_tun_attaches_the_requested_name_and_closes_on_failure(self):
        with mock.patch.object(helper, "validate_tun_device_access") as access, \
                mock.patch.object(helper.os, "open", return_value=17), \
                mock.patch.object(helper.fcntl, "ioctl") as ioctl:
            self.assertEqual(17, helper.create_warp_tun("ozero0"))
        access.assert_called_once_with(0, 0)
        self.assertEqual(helper.TUNSETIFF, ioctl.call_args.args[1])
        self.assertEqual((helper.IFF_TUN | helper.IFF_NO_PI), int.from_bytes(ioctl.call_args.args[2][16:18], "little"))

        with mock.patch.object(helper, "validate_tun_device_access"), \
                mock.patch.object(helper.os, "open", side_effect=OSError("missing")), \
                self.assertRaisesRegex(helper.HelperError, "TUN device could not be opened"):
            helper.create_warp_tun("ozero0")

        with mock.patch.object(helper, "validate_tun_device_access"), \
                mock.patch.object(helper.os, "open", return_value=18), \
                mock.patch.object(helper.fcntl, "ioctl", side_effect=OSError("denied")), \
                mock.patch.object(helper.os, "close") as close, \
                self.assertRaisesRegex(helper.HelperError, "TUN interface could not be created"):
            helper.create_warp_tun("ozero0")
        close.assert_called_once_with(18)

        def attach_wrong_name(_fd, _operation, request, _mutate):
            request[:16] = b"ozero-other\0\0\0\0\0"

        with mock.patch.object(helper, "validate_tun_device_access"), \
                mock.patch.object(helper.os, "open", return_value=19), \
                mock.patch.object(helper.fcntl, "ioctl", side_effect=attach_wrong_name), \
                mock.patch.object(helper.os, "close") as close, \
                self.assertRaisesRegex(helper.HelperError, "unexpected tunnel interface"):
            helper.create_warp_tun("ozero0")
        close.assert_called_once_with(19)

    def test_start_warp_process_sets_only_required_fds_and_tracks_child(self):
        listener = mock.Mock()
        listener.fileno.return_value = 8
        process = mock.Mock(pid=42)
        with mock.patch.object(helper, "launch_parent_bound_process", return_value=process) as launch, \
                mock.patch.object(helper, "proc_start_ticks", return_value=101):
            result = helper.start_warp_process(1000, 1000, "ozero0", 7, listener)
        self.assertEqual((process, 101), result)
        call = launch.call_args.kwargs
        self.assertEqual("7", call["env"]["WG_TUN_FD"])
        self.assertEqual("8", call["env"]["WG_UAPI_FD"])
        self.assertEqual(helper.SAFE_ENVIRONMENT, {
            key: value for key, value in call["env"].items() if key not in {"WG_TUN_FD", "WG_UAPI_FD"}
        })
        self.assertEqual((7, 8), call["pass_fds"])
        self.assertEqual(helper.AWG_GO_PATH, launch.call_args.args[0][-3])

        with mock.patch.object(helper, "launch_parent_bound_process", side_effect=OSError("failed")), \
                self.assertRaisesRegex(helper.HelperError, "runtime could not be started"):
            helper.start_warp_process(1000, 1000, "ozero0", 7, listener)

        with mock.patch.object(helper, "launch_parent_bound_process", return_value=process), \
                mock.patch.object(helper, "proc_start_ticks", return_value=None), \
                mock.patch.object(helper, "terminate_started_process") as terminate, \
                self.assertRaisesRegex(helper.HelperError, "process could not be tracked"):
            helper.start_warp_process(1000, 1000, "ozero0", 7, listener)
        terminate.assert_called_once_with(process)

    def test_cleanup_warp_delegates_dns_identity_check_for_legacy_journals(self):
        for link_exists, phase, preserve in ((True, None, True), (False, None, True), (True, "active", False)):
            state = {"uuid": LEASE_ID, "interfaceName": "ozero0", "dnsApplied": True, "applied": []}
            if phase is not None:
                state["phase"] = phase
            with self.subTest(link_exists=link_exists, phase=phase), \
                    mock.patch.object(helper, "write_state") as write, \
                    mock.patch.object(helper, "terminate_owned_process") as terminate, \
                    mock.patch.object(helper, "rollback_warp_routes") as rollback, \
                    mock.patch.object(helper.os.path, "exists", return_value=link_exists), \
                    mock.patch.object(helper, "revert_warp_dns") as revert, \
                    mock.patch.object(helper, "remove_awg_socket") as remove_socket, \
                    mock.patch.object(helper, "restore_managed_vpns") as restore, \
                    mock.patch.object(helper, "remove_state") as remove:
                helper.cleanup_warp_state(state)
            self.assertEqual("stopping", state["phase"])
            self.assertFalse(state["dnsApplied"])
            terminate.assert_called_once_with(state)
            rollback.assert_called_once_with(state)
            revert.assert_called_once_with("ozero0", None, None, LEASE_ID)
            remove_socket.assert_called_once_with("ozero0")
            restore.assert_called_once_with(state, preserve_on_conflict=preserve)
            remove.assert_called_once_with(LEASE_ID)
            self.assertGreaterEqual(write.call_count, 2)

    def test_fptn_and_urnetwork_tun_start_success_and_cleanup_failure(self):
        fptn_request = {"interfaceName": "ozero-fptn"}
        urnet_request = {
            "interfaceName": "ozero-urnet", "addresses": ["100.64.0.1/32"], "mtu": 1400,
        }
        for start, request, expected_commands in (
            (helper.start_fptn_tun, fptn_request, 5),
            (helper.start_urnetwork_tun, urnet_request, 4),
        ):
            with self.subTest(start=start.__name__), \
                    mock.patch.object(helper.os.path, "lexists", return_value=False), \
                    mock.patch.object(helper, "lease_files", return_value=[]), \
                    mock.patch.object(helper, "write_state") as write, \
                    mock.patch.object(helper, "tunnel_link_index", return_value=42), \
                    mock.patch.object(helper, "tunnel_link_matches", return_value=True), \
                    mock.patch.object(helper, "query_ip_json", return_value=[]), \
                    mock.patch.object(helper, "run_ip") as run_ip:
                start(LEASE_ID, 1000, 1000, request)
            self.assertEqual(expected_commands, run_ip.call_count)
            self.assertEqual("active", write.call_args.args[0]["phase"])

        for start, request in ((helper.start_fptn_tun, fptn_request), (helper.start_urnetwork_tun, urnet_request)):
            with self.subTest(start=start.__name__), \
                    mock.patch.object(helper.os.path, "lexists", return_value=False), \
                    mock.patch.object(helper, "lease_files", return_value=[]), \
                    mock.patch.object(helper, "write_state") as write, \
                    mock.patch.object(helper, "run_ip", side_effect=helper.HelperError("ip failed")), \
                    mock.patch.object(helper, "query_ip_json", return_value=[]), \
                    mock.patch.object(helper, "legacy_link_exists", return_value=True), \
                    mock.patch.object(helper, "remove_persistent_tun") as remove_tun, \
                    self.assertRaisesRegex(helper.HelperError, "cleanup must be retried"):
                start(LEASE_ID, 1000, 1000, request)
            remove_tun.assert_not_called()
            self.assertEqual("stopping", write.call_args.args[0]["phase"])


class HelperMainLifecycleTest(unittest.TestCase):
    def call_main(self, arguments):
        stdout = io.StringIO()
        stderr = io.StringIO()
        with mock.patch.object(helper.sys, "stdout", stdout), mock.patch.object(helper.sys, "stderr", stderr):
            result = helper.main(arguments)
        return result, stdout.getvalue(), stderr.getvalue()

    def test_main_rejects_bad_arguments_and_non_root_package_actions(self):
        result, _, error = self.call_main(["helper"])
        self.assertEqual(1, result)
        self.assertIn("could not be started", error)

        with mock.patch.object(helper.os, "geteuid", return_value=1000):
            result, _, _ = self.call_main(["helper", "shutdown"])
        self.assertEqual(1, result)

        result, _, _ = self.call_main(["helper", "unsupported"])
        self.assertEqual(1, result)

    def test_main_runs_shutdown_resume_and_session_broker_paths(self):
        for operation, action in (("shutdown", "shutdown_package_sessions"), ("resume", "resume_package_sessions")):
            with self.subTest(operation=operation), \
                    mock.patch.object(helper.os, "geteuid", return_value=0), \
                    mock.patch.object(helper, "validate_installation") as installation, \
                    mock.patch.object(helper, action) as callback:
                result, _, error = self.call_main(["helper", operation])
            self.assertEqual(0, result)
            self.assertEqual("", error)
            installation.assert_called_once_with()
            callback.assert_called_once_with()

        stdin = mock.Mock()
        stdin.fileno.return_value = 3
        stdout = io.StringIO()
        broker = mock.Mock()
        broker.run.return_value = 7
        with mock.patch.object(helper.sys, "stdin", stdin), \
                mock.patch.object(helper.sys, "stdout", stdout), \
                mock.patch.object(helper, "validate_caller_identity", return_value=(1000, 1000)), \
                mock.patch.object(helper, "install_user_authorization"), \
                mock.patch.object(helper, "validate_installation"), \
                mock.patch.object(helper.signal, "signal"), \
                mock.patch.object(helper, "SessionBroker", return_value=broker) as create:
            result = helper.main(["helper", "session"])
        self.assertEqual(7, result)
        self.assertIn('"event":"authorized"', stdout.getvalue())
        create.assert_called_once_with(1000, 1000, 3, stdout)
        broker.run.assert_called_once_with()

    def test_main_sanitizes_expected_and_unexpected_errors(self):
        for failure in (
            helper.HelperError("token=private"),
            ValueError("token=private"),
            RuntimeError("token=private"),
        ):
            with self.subTest(failure=type(failure).__name__), \
                    mock.patch.object(helper, "validate_caller_identity", side_effect=failure):
                result, _, error = self.call_main(["helper", "session"])
            self.assertEqual(1, result)
            self.assertIn("could not be started", error)
            self.assertNotIn("private", error)

    def test_main_logs_sanitized_startup_cause_and_stack(self):
        error = io.StringIO()
        failure = RuntimeError("token=private-value path=/home/private-user/config.json")
        with mock.patch.object(helper, "validate_caller_identity", side_effect=failure), \
                contextlib.redirect_stderr(error):
            result = helper.main(["helper", "session"])

        self.assertEqual(1, result)
        records = [json.loads(line) for line in error.getvalue().splitlines() if line.startswith("{")]
        self.assertEqual(1, len(records))
        self.assertEqual("diagnostic", records[0]["event"])
        self.assertEqual("request", records[0]["operation"])
        self.assertEqual("RuntimeError", records[0]["type"])
        self.assertIn("[redacted]", records[0]["message"])
        self.assertTrue(records[0]["stack"])
        self.assertNotIn("private-value", error.getvalue())
        self.assertNotIn("/home/private-user", error.getvalue())
        self.assertIn("The network helper session could not be started", error.getvalue())


if __name__ == "__main__":
    unittest.main()
