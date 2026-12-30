import importlib.machinery
import importlib.util
from pathlib import Path
import tempfile
import subprocess
import unittest
from unittest import mock
from desktop.tests.helper_source_module import pin_tunnel_link_index


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_split", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class SplitTunnelRouteFixture(unittest.TestCase):
    def setUp(self):
        pin_tunnel_link_index(self, helper)

    def bridge_route_plan(self, **overrides):
        plan = {
            "version": helper.PLAN_VERSION,
            "mode": "routes",
            "interfaceName": helper.POLICY_TUN_INTERFACE,
            "addresses": ["10.89.0.1/30", "fd89::1/126"],
            "mtu": helper.POLICY_TUN_MTU,
            "fwmark": helper.FWMARK,
            "tunnelRoutes": ["0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"],
            "bypassRoutes": [],
            "externalTunnel": True,
            "bridgeRouteTables": [helper.BRIDGE_TABLE_INDEX_BASE],
        }
        plan.update(overrides)
        if plan.get("consentHandover") is True and "handoverIdentity" not in plan:
            plan["handoverIdentity"] = {
                "interfaceName": "tun0", "interfaceIndex": 7, "manager": "systemd-wg-quick",
            }
        return plan


class SplitTunnelRouteTest(SplitTunnelRouteFixture):
    def test_route_plan_handover_consent_defaults_to_false_and_accepts_only_booleans(self):
        self.assertFalse(helper.validate_routes_request(self.bridge_route_plan())["consentHandover"])
        consented = helper.validate_routes_request(self.bridge_route_plan(consentHandover=True))
        self.assertTrue(consented["consentHandover"])

        for invalid in (None, 0, 1, "yes"):
            with self.subTest(invalid=invalid), self.assertRaises(helper.HelperError):
                helper.validate_routes_request(self.bridge_route_plan(consentHandover=invalid))

    def test_hev_state_validator_returns_the_owned_lease_identity(self):
        lease_id = "12345678-1234-4234-8234-123456789abc"
        state = {
            "version": helper.STATE_VERSION,
            "uuid": lease_id,
            "uid": 1000,
            "mode": "hev",
            "phase": "active",
            "interfaceName": "ozero123456789",
            "configName": "hev-" + lease_id + ".yaml",
            "pid": 4242,
            "startTicks": 87,
        }

        validated = helper.validate_hev_state(state, lease_id)

        self.assertEqual(validated["uuid"], lease_id)
        self.assertEqual(validated["uid"], 1000)
        self.assertEqual(validated["interfaceName"], "ozero123456789")
        self.assertEqual(validated["pid"], 4242)

    def test_restore_handed_off_vpn_verifies_uuid_even_when_device_name_changes(self):
        connection_uuid = "12345678-1234-4234-8234-123456789abc"
        active = [(connection_uuid, "vpn", "karing1")]
        state = {
            "handoffConnections": [
                {"uuid": connection_uuid, "type": "vpn", "device": "karing0"},
            ],
        }
        with (
            mock.patch.object(helper.os.path, "exists", return_value=False),
            mock.patch.object(helper, "active_network_manager_vpns", side_effect=[[], active]),
            mock.patch.object(
                helper, "network_manager_vpn_by_address", return_value=(connection_uuid, "vpn", "karing1")
            ) as resolve,
            mock.patch.object(helper.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, b"", b"")) as run,
            mock.patch.object(helper, "write_state"),
        ):
            helper.restore_network_manager_vpns(state)

        run.assert_called_once_with(
            [helper.NMCLI_PATH, "connection", "up", "uuid", connection_uuid],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=helper.IP_TIMEOUT_SECONDS,
            check=False,
            close_fds=True,
            env=helper.SAFE_ENVIRONMENT,
            shell=False,
        )
        resolve.assert_called_once_with(None, active, connection_uuid)
        self.assertEqual([], state["handoffConnections"])

    def test_restore_handed_off_vpn_keeps_journal_when_device_cannot_be_verified(self):
        connection_uuid = "12345678-1234-4234-8234-123456789abc"
        active = [(connection_uuid, "vpn", "karing1")]
        for already_active in (False, True):
            with self.subTest(already_active=already_active):
                connection = {"uuid": connection_uuid, "type": "vpn", "device": "karing0"}
                state = {"handoffConnections": [connection]}
                snapshots = [active] if already_active else [[], active]
                with (
                    mock.patch.object(helper.os.path, "exists", return_value=False),
                    mock.patch.object(helper, "active_network_manager_vpns", side_effect=snapshots),
                    mock.patch.object(helper, "network_manager_vpn_by_address", return_value=None) as resolve,
                    mock.patch.object(
                        helper.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, b"", b"")
                    ) as run,
                    mock.patch.object(helper, "write_state") as write,
                ):
                    with self.assertRaisesRegex(helper.HelperError, "device could not be verified"):
                        helper.restore_network_manager_vpns(state)

                resolve.assert_called_once_with(None, active, connection_uuid)
                self.assertEqual(run.call_count, 0 if already_active else 1)
                self.assertEqual(state["handoffConnections"], [connection])
                write.assert_not_called()

    def test_restore_handed_off_vpn_rejects_changed_identity_after_activation(self):
        connection_uuid = "12345678-1234-4234-8234-123456789abc"
        connection = {"uuid": connection_uuid, "type": "vpn", "device": "karing0"}
        for active in (
            [],
            [(connection_uuid, "wireguard", "karing0")],
            [(connection_uuid, "vpn", "karing0"), (connection_uuid, "vpn", "karing1")],
        ):
            with self.subTest(active=active):
                state = {"handoffConnections": [connection]}
                with (
                    mock.patch.object(helper.os.path, "exists", return_value=False),
                    mock.patch.object(helper, "active_network_manager_vpns", side_effect=[[], active]),
                    mock.patch.object(
                        helper.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, b"", b"")
                    ) as run,
                    mock.patch.object(helper, "network_manager_vpn_by_address") as resolve,
                    mock.patch.object(helper, "write_state") as write,
                ):
                    with self.assertRaisesRegex(helper.HelperError, "was not restored"):
                        helper.restore_network_manager_vpns(state)

                run.assert_called_once()
                resolve.assert_not_called()
                write.assert_not_called()
                self.assertEqual(state["handoffConnections"], [connection])

    def test_restore_handed_off_vpn_refuses_to_replace_another_active_profile(self):
        connection_uuid = "12345678-1234-4234-8234-123456789abc"
        state = {
            "handoffConnections": [
                {"uuid": connection_uuid, "type": "vpn", "device": "karing0"},
            ],
        }
        with (
            mock.patch.object(
                helper,
                "active_network_manager_vpns",
                return_value=[("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "wireguard", "karing0")],
            ),
            mock.patch.object(helper.subprocess, "run") as run,
        ):
            with self.assertRaisesRegex(helper.HelperError, "another NetworkManager VPN is active"):
                helper.restore_network_manager_vpns(state)

        run.assert_not_called()

    def test_route_lease_restores_handed_off_vpn_after_owned_routes_are_removed(self):
        plan = helper.validate_routes_request(self.bridge_route_plan())
        lease_id = "12345678-1234-4234-8234-123456789abc"
        connection_uuid = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        state = {
            "version": helper.STATE_VERSION,
            "uuid": lease_id,
            "uid": 1000,
            "tunnelUuid": "87654321-4321-4321-8321-cba987654321",
            "mode": "routes",
            "phase": "active",
            "plan": plan,
            "applied": [helper.planned_route_operations(plan)[0]],
            "handoffConnections": [{"uuid": connection_uuid, "type": "vpn", "device": "karing0"}],
        }
        events = []
        with (
            mock.patch.object(helper, "write_state"),
            mock.patch.object(helper, "remove_route_operation", side_effect=lambda *_: events.append("routes")),
            mock.patch.object(helper, "selected_full_tunnel_devices", return_value=set()),
            mock.patch.object(helper, "restore_network_manager_vpns", side_effect=lambda *_: events.append("vpn")),
            mock.patch.object(helper, "remove_state", side_effect=lambda *_: events.append("lease")),
        ):
            helper.rollback_routes(state)

        self.assertEqual(events, ["routes", "vpn", "lease"])

    def test_failed_route_preflight_restores_profile_recorded_before_handover(self):
        request = helper.validate_routes_request(self.bridge_route_plan(consentHandover=True))
        lease_id = "12345678-1234-4234-8234-123456789abc"
        tunnel_state = {"uuid": "87654321-4321-4321-8321-cba987654321"}
        connection = {"uuid": "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "type": "vpn", "device": "karing0"}
        events = []

        def preflight(_interface_name, *, allow_managed_vpn_handover, on_handoff, **_kwargs):
            self.assertTrue(allow_managed_vpn_handover)
            on_handoff(connection)
            events.append("deactivated")
            raise helper.HelperError("subsequent conflict")

        with (
            mock.patch.object(helper.os.path, "lexists", return_value=False),
            mock.patch.object(helper, "state_path", return_value="/run/ozero-vpn/routes.json"),
            mock.patch.object(helper, "ensure_no_route_lease"),
            mock.patch.object(helper, "find_active_singbox_tun_lease", return_value=tunnel_state),
            mock.patch.object(helper, "ensure_singbox_tun_interface"),
            mock.patch.object(helper, "ensure_tun_interface"),
            mock.patch.object(helper, "validate_bridge_route_tables_available"),
            mock.patch.object(helper, "validate_route_network_state", side_effect=preflight),
            mock.patch.object(helper, "write_state", side_effect=lambda state, create=False: events.append("journalled")),
            mock.patch.object(helper, "selected_full_tunnel_devices", return_value=set()),
            mock.patch.object(helper, "restore_network_manager_vpns", side_effect=lambda state: events.append("restored")),
            mock.patch.object(helper, "remove_state", side_effect=lambda _lease_id: events.append("lease removed")),
        ):
            with self.assertRaisesRegex(helper.HelperError, "subsequent conflict"):
                helper.start_routes(lease_id, 1000, request)

        self.assertEqual(events, ["journalled", "deactivated", "restored", "lease removed"])

    def test_route_lease_remains_retryable_when_handed_off_vpn_cannot_be_restored(self):
        plan = helper.validate_routes_request(self.bridge_route_plan())
        lease_id = "12345678-1234-4234-8234-123456789abc"
        state = {
            "version": helper.STATE_VERSION,
            "uuid": lease_id,
            "uid": 1000,
            "tunnelUuid": "87654321-4321-4321-8321-cba987654321",
            "mode": "routes",
            "phase": "active",
            "plan": plan,
            "applied": [],
            "handoffConnections": [{
                "uuid": "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                "type": "vpn",
                "device": "karing0",
            }],
        }
        with (
            mock.patch.object(helper, "write_state"),
            mock.patch.object(helper, "selected_full_tunnel_devices", return_value=set()),
            mock.patch.object(helper, "restore_network_manager_vpns", side_effect=helper.HelperError("restore failed")),
            mock.patch.object(helper, "remove_state") as remove_state,
        ):
            with self.assertRaisesRegex(helper.HelperError, "restore failed"):
                helper.rollback_routes(state)

        remove_state.assert_not_called()

    def test_tunnel_owner_is_mapped_from_matching_tun_fd_and_stable_process(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            process_directory = Path(temporary_directory) / "123"
            fdinfo_directory = process_directory / "fdinfo"
            fdinfo_directory.mkdir(parents=True)
            (process_directory / "fd").mkdir()
            (process_directory / "fd" / "7").touch()
            (process_directory / "stat").write_text(
                "123 (karing) " + " ".join(["S"] + ["0"] * 18 + ["42"]),
                encoding="ascii",
            )
            (process_directory / "comm").write_text("karing\n", encoding="utf-8")
            (process_directory / "status").write_text("Uid:\t1000\t1000\t1000\t1000\n", encoding="ascii")
            (fdinfo_directory / "7").write_text("pos:\t0\niff:\tkaring0\n", encoding="ascii")

            with mock.patch.object(helper, "tunnel_fd_is_device", return_value=True):
                owner = helper.find_tunnel_fd_owner("karing0", temporary_directory)

        self.assertEqual((1000, "karing"), owner)

    def test_missing_json_route_table_is_treated_as_empty_only_for_exact_kernel_error(self):
        for family, diagnostic, stdout in (
            ("-4", b"Error: ipv4: FIB table does not exist.\nDump terminated\n", b""),
            ("-4", b"Error: ipv4: FIB table does not exist.\nDump terminated\n", b"["),
            ("-4", b"Error: ipv4: FIB table does not exist.\nDump terminated\n", b"[]\n"),
            ("-6", b"Error: ipv6: FIB table does not exist.\nDump terminated\n", b""),
        ):
            with self.subTest(family=family, stdout=stdout), mock.patch.object(
                helper.subprocess,
                "run",
                return_value=subprocess.CompletedProcess([], 2, stdout, diagnostic),
            ):
                routes = helper.query_ip_json(
                    [family, "route", "show", "table", str(helper.ROUTE_TABLE)],
                    allow_missing=True,
                )
                self.assertEqual(routes, [])

        rejected_responses = (
            (2, b"invalid output", b"Error: ipv4: FIB table does not exist.\nDump terminated\n"),
            (2, b"", b"Error: ipv4: FIB table does not exist.\nUnexpected\n"),
            (1, b"", b"Error: ipv4: FIB table does not exist.\nDump terminated\n"),
        )
        for response in rejected_responses:
            with self.subTest(response=response), mock.patch.object(
                helper.subprocess,
                "run",
                return_value=subprocess.CompletedProcess([], *response),
            ):
                with self.assertRaises(helper.HelperError):
                    helper.query_ip_json(
                        ["-4", "route", "show", "table", str(helper.ROUTE_TABLE)],
                        allow_missing=True,
                    )

    def test_empty_main_and_local_fib_allow_only_exact_bridge_host_route_inspection(self):
        for family, address in ((4, "192.0.2.1/32"), (6, "2001:db8::1/128")):
            operation = {"family": family, "value": address}
            diagnostic = helper.MISSING_JSON_ROUTE_TABLE_STDERR["-" + str(family)]
            for stdout in helper.MISSING_JSON_ROUTE_TABLE_STDOUT:
                with mock.patch.object(
                    helper.subprocess, "run", return_value=subprocess.CompletedProcess([], 2, stdout, diagnostic),
                ):
                    self.assertEqual([], helper.bridge_return_routes(operation))
                    self.assertEqual([], helper.bridge_return_routes(operation, local=True))
                    self.assertEqual([], helper.bridge_return_routes(operation, owned_only=True))
            base = ["-" + str(family), "route", "show", "table", "254", "exact", address]
            with mock.patch.object(
                helper.subprocess, "run", return_value=subprocess.CompletedProcess([], 2, b"", diagnostic),
            ):
                invalid_queries = [
                    base + ["proto", "1"], base[:4] + ["20280"] + base[5:],
                    base[:-1] + ["192.0.2.0/24" if family == 4 else "2001:db8::/32"],
                    base[:4] + ["255"] + base[5:] + ["proto", str(helper.BRIDGE_RETURN_GUARD_PROTOCOL)],
                    base[:-1] + ["2001:db8::1/128" if family == 4 else "192.0.2.1/32"],
                ]
                for command in invalid_queries:
                    with self.subTest(command=command), self.assertRaises(helper.HelperError):
                        helper.query_ip_json(command, allow_missing=True)
                with self.assertRaises(helper.HelperError):
                    helper.query_ip_json(base, allow_missing=False)
            for response in (
                subprocess.CompletedProcess([], 1, b"", diagnostic),
                subprocess.CompletedProcess([], 2, b"invalid", diagnostic),
                subprocess.CompletedProcess([], 2, b"", diagnostic + b"extra error"),
                subprocess.CompletedProcess([], 2, b"", b"Error: Cannot find device invalid\n"),
            ):
                with mock.patch.object(helper.subprocess, "run", return_value=response):
                    with self.assertRaises(helper.HelperError):
                        helper.bridge_return_routes(operation)

    def test_missing_json_route_table_is_not_ignored_for_other_ip_queries(self):
        diagnostic = b"Error: ipv4: FIB table does not exist.\nDump terminated\n"
        with mock.patch.object(
            helper.subprocess,
            "run",
            return_value=subprocess.CompletedProcess([], 2, b"", diagnostic),
        ):
            with self.assertRaises(helper.HelperError):
                helper.query_ip_json(["-4", "rule", "show"], allow_missing=True)
            with self.assertRaises(helper.HelperError):
                helper.query_ip_json(
                    ["-4", "route", "show", "table", str(helper.ROUTE_TABLE)],
                    allow_missing=False,
                )

    def test_route_preflight_rejects_earlier_rule_that_can_route_around_tunnel(self):
        rules = [
            {"priority": 0, "src": "all", "table": "local"},
            {"priority": 1000, "src": "all", "table": "main"},
            {"priority": 32766, "src": "all", "table": "main"},
            {"priority": 32767, "src": "all", "table": "default"},
        ]
        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(helper, "query_ip_json", side_effect=[[], rules]),
        ):
            with self.assertRaisesRegex(
                helper.ResidualRoutingPolicyError,
                "An earlier routing policy rule can bypass the Ozero tunnel",
            ) as failure:
                helper.validate_route_network_state("ozero-sbox")
            message = helper.SessionBroker._safe_failure_message(failure.exception)
            self.assertEqual(
                ("ROUTING_POLICY_UNVERIFIED", {"family": 4, "priority": 1000}),
                helper.SessionBroker._safe_error_payload(message, failure.exception),
            )

    def test_route_preflight_identifies_karing_tunnel_without_mutating_it(self):
        karing_rules = [
            {"priority": priority, "lookup": 2022}
            for priority in range(9000, 9011)
        ]
        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(
                helper,
                "query_ip_json",
                side_effect=[[], karing_rules, [{"dst": "default", "dev": "karing0"}],
                             [{"ifname": "karing0", "linkinfo": {"info_kind": "tun"}}]],
            ),
            mock.patch.object(helper, "find_tunnel_fd_owner", return_value=(1000, "karing")),
            mock.patch.object(helper, "run_ip") as run_ip,
        ):
            with self.assertRaises(helper.RouteConflictError) as raised:
                helper.validate_route_network_state("ozero-sbox")

        self.assertIn("table 2022", raised.exception.safe_message)
        self.assertIn("karing0", raised.exception.safe_message)
        self.assertIn("karing uid=1000", raised.exception.safe_message)
        run_ip.assert_not_called()

    def test_route_preflight_identifies_another_tunnel_without_mutating_it(self):
        rules = [{"priority": 8000, "table": "wg-policy"}]
        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(
                helper,
                "query_ip_json",
                side_effect=[[], rules, [{"priority": 8000, "table": 1001}],
                             [{"dst": "default", "dev": "wg0"}],
                             [{"ifname": "wg0", "linkinfo": {"info_kind": "wireguard"}}]],
            ),
            mock.patch.object(helper, "find_tunnel_fd_owner", return_value=(1001, "wireguard-go")),
            mock.patch.object(helper, "run_ip") as run_ip,
        ):
            with self.assertRaises(helper.RouteConflictError) as raised:
                helper.validate_route_network_state("ozero-sbox")

        self.assertIn("table 1001", raised.exception.safe_message)
        self.assertIn("wg0", raised.exception.safe_message)
        self.assertIn("wireguard-go uid=1001", raised.exception.safe_message)
        run_ip.assert_not_called()

    def test_connect_handover_disconnects_only_the_unique_networkmanager_profile_for_tunnel(self):
        karing_rules = [{"priority": 9000, "lookup": 2022}]
        standard_rules = [
            {"priority": 0, "src": "all", "table": "local"},
            {"priority": 32766, "src": "all", "table": "main"},
            {"priority": 32767, "src": "all", "table": "default"},
        ]
        route_queries = [
            [], karing_rules,
            [{"dst": "default", "dev": "karing0"}],
            [{"ifname": "karing0", "linkinfo": {"info_kind": "tun"}}],
            [], standard_rules, [], [], [], standard_rules, [],
        ]
        profile_uuid = "12345678-1234-4234-8234-123456789abc"
        nmcli_results = [
            subprocess.CompletedProcess([], 0, f"{profile_uuid}:vpn:karing0\n".encode(), b""),
            subprocess.CompletedProcess([], 0, f"{profile_uuid}:vpn:karing0\n".encode(), b""),
            subprocess.CompletedProcess([], 0, b"Connection successfully deactivated\n", b""),
            subprocess.CompletedProcess([], 0, b"", b""),
        ]
        journal = mock.Mock()
        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(helper, "query_ip_json", side_effect=route_queries),
            mock.patch.object(helper, "find_tunnel_fd_owner", return_value=(1000, "karing")),
            mock.patch.object(helper, "network_manager_vpn_by_address", return_value=(profile_uuid, "vpn", "karing0")),
            mock.patch.object(helper, "handover_identity_is_current", return_value=True),
            mock.patch.object(helper.subprocess, "run", side_effect=nmcli_results) as run,
            mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None),
            mock.patch.object(helper, "run_ip") as run_ip,
        ):
            helper.validate_route_network_state(
                "ozero-sbox", allow_managed_vpn_handover=True, on_handoff=journal,
                expected_handover_identity={
                    "interfaceName": "karing0", "interfaceIndex": 11, "manager": "network-manager",
                },
            )

        self.assertEqual(
            [helper.NMCLI_PATH, "connection", "down", "uuid", profile_uuid],
            run.call_args_list[2].args[0],
        )
        journal.assert_called_once_with({"uuid": profile_uuid, "type": "vpn", "device": "karing0"})
        self.assertEqual(4, run.call_count)
        run_ip.assert_not_called()

    def test_connect_handover_does_not_disable_a_second_discovered_vpn(self):
        first = ("12345678-1234-4234-8234-123456789abc", "vpn", "tun0")
        second = ("12345678-1234-4234-8234-123456789abd", "wireguard", "wg0")
        rule = {"priority": 9000, "lookup": 2022}
        journal = []

        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(helper, "query_ip_json", side_effect=[[], [rule], [], [rule], [], [], [], []]),
            mock.patch.object(
                helper, "describe_conflicting_tunnel",
                side_effect=[("2022", first[2], None), ("2022", second[2], None)],
            ),
            mock.patch.object(helper, "active_network_manager_vpns", side_effect=[[first], [second]]),
            mock.patch.object(helper, "network_manager_vpn_by_address", return_value=first),
            mock.patch.object(helper, "handover_identity_is_current", return_value=True),
            mock.patch.object(helper, "disconnect_network_manager_vpn") as disconnect,
        ):
            with self.assertRaises(helper.RouteConflictError):
                helper.validate_route_network_state(
                    "ozero-sbox", allow_managed_vpn_handover=True, on_handoff=journal.append,
                    expected_handover_identity={
                        "interfaceName": first[2], "interfaceIndex": 12, "manager": "network-manager",
                    },
                )

        disconnect.assert_called_once_with(first[0], first[2], first[1])
        self.assertEqual([{"uuid": first[0], "type": "vpn", "device": first[2]}], journal)

    def test_connect_handover_leaves_non_networkmanager_tunnel_untouched(self):
        karing_rules = [{"priority": 9000, "lookup": 2022}]
        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(
                helper,
                "query_ip_json",
                side_effect=[[], karing_rules, [{"dst": "default", "dev": "karing0"}],
                             [{"ifname": "karing0", "linkinfo": {"info_kind": "tun"}}]],
            ),
            mock.patch.object(helper, "find_tunnel_fd_owner", return_value=(1000, "karing")),
            mock.patch.object(
                helper.subprocess,
                "run",
                return_value=subprocess.CompletedProcess([], 0, b"", b""),
            ) as run,
            mock.patch.object(helper, "run_ip") as run_ip,
        ):
            with self.assertRaises(helper.RouteConflictError) as raised:
                helper.validate_route_network_state("ozero-sbox", allow_managed_vpn_handover=True)

        self.assertIn("No unique active NetworkManager VPN", raised.exception.safe_message)
        self.assertEqual(1, run.call_count)
        self.assertTrue(all(call.args[0][0] == helper.NMCLI_PATH for call in run.call_args_list))
        run_ip.assert_not_called()

    def test_connect_handover_never_deactivates_ambiguous_networkmanager_profiles(self):
        profile_one = "12345678-1234-4234-8234-123456789abc"
        profile_two = "12345678-1234-4234-8234-123456789abd"
        with mock.patch.object(
            helper.subprocess,
            "run",
            return_value=subprocess.CompletedProcess(
                [], 0,
                f"{profile_one}:vpn:karing0\n{profile_two}:wireguard:karing0\n".encode(),
                b"",
            ),
        ) as run:
            self.assertIsNone(helper.network_manager_vpn_for_device("karing0"))

        run.assert_called_once()

    def test_connect_handover_does_not_deactivate_a_profile_replaced_after_detection(self):
        old_uuid = "12345678-1234-4234-8234-123456789abc"
        new_uuid = "12345678-1234-4234-8234-123456789abd"
        with (
            mock.patch.object(
                helper,
                "active_network_manager_vpns",
                return_value=[(new_uuid, "wireguard", "karing0")],
            ),
            mock.patch.object(helper.subprocess, "run") as run,
        ):
            with self.assertRaisesRegex(helper.HelperError, "changed before handover"):
                helper.disconnect_network_manager_vpn(old_uuid, "karing0", "vpn")

        run.assert_not_called()

    def test_connect_handover_refuses_failed_manager_deactivation_without_route_changes(self):
        karing_rules = [{"priority": 9000, "lookup": 2022}]
        profile_uuid = "12345678-1234-4234-8234-123456789abc"
        nmcli_results = [
            subprocess.CompletedProcess([], 0, f"{profile_uuid}:vpn:karing0\n".encode(), b""),
            subprocess.CompletedProcess([], 0, f"{profile_uuid}:vpn:karing0\n".encode(), b""),
            subprocess.CompletedProcess([], 1, b"", b"deactivation refused"),
        ]
        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(
                helper,
                "query_ip_json",
                side_effect=[[], karing_rules, [{"dst": "default", "dev": "karing0"}],
                             [{"ifname": "karing0", "linkinfo": {"info_kind": "tun"}}], [{"ifindex": 7}]],
            ),
            mock.patch.object(helper, "find_tunnel_fd_owner", return_value=(1000, "karing")),
            mock.patch.object(helper, "network_manager_vpn_by_address", return_value=(profile_uuid, "vpn", "karing0")),
            mock.patch.object(helper.subprocess, "run", side_effect=nmcli_results),
            mock.patch.object(helper, "run_ip") as run_ip,
        ):
            with self.assertRaises(helper.RouteConflictError) as raised:
                helper.validate_route_network_state(
                    "ozero-sbox", allow_managed_vpn_handover=True, on_handoff=mock.Mock(),
                    expected_handover_identity={
                        "interfaceName": "karing0", "interfaceIndex": 7, "manager": "network-manager",
                    },
                )

        self.assertIn("could not disconnect it safely", raised.exception.safe_message)
        run_ip.assert_not_called()


class SplitTunnelRoutePreflightTest(SplitTunnelRouteFixture):
    def test_standard_non_tunnel_rule_does_not_inspect_owner(self):
        standard_rules = [
            {"priority": 0, "src": "all", "table": "local"},
            {"priority": 32766, "src": "all", "table": "main"},
            {"priority": 32767, "src": "all", "table": "default"},
        ]
        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(
                helper,
                "query_ip_json",
                side_effect=[[], standard_rules, [], [], [], standard_rules, []],
            ),
            mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None),
            mock.patch.object(helper, "find_tunnel_fd_owner") as owner_lookup,
        ):
            helper.validate_route_network_state("ozero-sbox")

        owner_lookup.assert_not_called()

    def test_physical_default_interface_is_not_classified_as_a_conflicting_tunnel(self):
        with mock.patch.object(
            helper,
            "query_ip_json",
            side_effect=[
                [{"dst": "default", "dev": "enp1s0"}],
                [{"ifname": "enp1s0", "linkinfo": {"info_kind": "ether"}}],
            ],
        ):
            conflict = helper.describe_conflicting_tunnel({"table": "main"}, 4)

        self.assertIsNone(conflict)

    def test_main_table_def1_route_through_foreign_tunnel_blocks_start(self):
        rules = [
            {"priority": 0, "src": "all", "table": "local"},
            {"priority": 32766, "src": "all", "table": "main"},
            {"priority": 32767, "src": "all", "table": "default"},
        ]
        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(
                helper,
                "query_ip_json",
                side_effect=[
                    [],
                    rules,
                    [
                        {"dst": "default", "dev": "enp1s0"},
                        {"dst": "0.0.0.0/1", "dev": "tun0"},
                    ],
                ],
            ),
            mock.patch.object(
                helper,
                "describe_tunnel_route",
                return_value=("main", "tun0", "openvpn uid=0"),
            ),
            mock.patch.object(helper, "run_ip") as run_ip,
        ):
            with self.assertRaises(helper.RouteConflictError) as raised:
                helper.validate_route_network_state("ozero-sbox")

        self.assertIn("table main device tun0", raised.exception.safe_message)
        self.assertEqual("tun0", raised.exception.interface_name)
        run_ip.assert_not_called()

    def test_main_default_route_through_foreign_tunnel_blocks_start(self):
        rules = [
            {"priority": 0, "src": "all", "table": "local"},
            {"priority": 32766, "src": "all", "table": "main"},
            {"priority": 32767, "src": "all", "table": "default"},
        ]
        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(
                helper,
                "query_ip_json",
                side_effect=[[], rules, [{"dst": "default", "dev": "tailscale0"}]],
            ),
            mock.patch.object(
                helper,
                "describe_tunnel_route",
                return_value=("main", "tailscale0", "tailscaled uid=0"),
            ),
        ):
            with self.assertRaises(helper.RouteConflictError) as raised:
                helper.validate_route_network_state("ozero-sbox")

        self.assertIn("tailscale0", raised.exception.safe_message)

    def test_tailscale_cgnat_only_table_does_not_block_default_route_preflight(self):
        rules = [
            {"priority": 5200, "not": True, "fwmark": "0x80000/0xff0000", "table": 52},
            {"priority": 5210, "fwmark": "0x80000/0xff0000", "table": "main", "protocol": "boot"},
            {"priority": 5230, "fwmark": "0x80000/0xff0000", "table": "default"},
            {"priority": 5250, "fwmark": "0x80000/0xff0000", "action": "unreachable"},
            {"priority": 5270, "table": 52},
        ]
        def query(arguments, **_kwargs):
            if "rule" in arguments:
                return rules
            if "table" in arguments and arguments[-1] == "52":
                return ([{"dst": "100.64.0.0/10", "dev": "tailscale0"}] if "-4" in arguments else
                        [{"dst": "fd7a:115c:a1e0::/48", "dev": "tailscale0"}])
            if "link" in arguments:
                return [{"ifname": "tailscale0", "linkinfo": {"info_kind": "tun"}}]
            return []
        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=query), \
                mock.patch.object(helper, "describe_fakeip_address_conflict", return_value=None), \
                mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None):
            self.assertTrue(helper.validate_route_network_state("ozero-sbox", early_capture=True))
            with self.assertRaises(helper.ResidualRoutingPolicyError):
                helper.validate_route_network_state("ozero-sbox")
            with self.assertRaises(helper.ResidualRoutingPolicyError):
                helper.validate_route_network_state("ozero-sbox", reject_foreign_lookups=True)

    def test_fakeip_address_on_foreign_tunnel_is_reported_as_conflict(self):
        with (
            mock.patch.object(
                helper,
                "query_ip_json",
                return_value=[
                    {
                        "ifname": "clash0",
                        "addr_info": [
                            {"family": "inet", "local": "198.18.0.1", "prefixlen": 32},
                        ],
                    },
                ],
            ),
            mock.patch.object(
                helper,
                "describe_tunnel_device",
                return_value=("FakeIP", "clash0", "mihomo uid=1000"),
            ) as describe_tunnel,
        ):
            conflict = helper.describe_fakeip_address_conflict("ozero")

        self.assertEqual(("FakeIP", "clash0", "mihomo uid=1000"), conflict)
        describe_tunnel.assert_called_once_with("FakeIP", "clash0")

    def test_resolved_route_only_root_domain_on_tunnel_is_reported(self):
        status = {
            "Interfaces": [
                {
                    "Index": 12,
                    "Name": "vpn0",
                    "Domains": [{"Name": ".", "RouteOnly": True}],
                },
            ],
        }
        with (
            mock.patch.object(
                helper.subprocess,
                "run",
                return_value=subprocess.CompletedProcess(
                    [],
                    0,
                    helper.json.dumps(status).encode(),
                    b"",
                ),
            ) as run,
            mock.patch.object(
                helper,
                "describe_tunnel_device",
                return_value=("DNS", "vpn0", "openvpn uid=0"),
            ),
        ):
            conflict = helper.conflicting_resolved_dns_tunnel("ozero")

        self.assertEqual(("DNS", "vpn0", "openvpn uid=0"), conflict)
        self.assertEqual(
            [helper.RESOLVECTL_PATH, "--json=short", "status"],
            run.call_args.args[0],
        )

    def test_resolved_text_status_parser_finds_root_route_domain_per_link(self):
        output = """Global
       Protocols: -LLMNR
       DNS Domain: example.net

Link 2 (enp1s0)
       Current Scopes: DNS
       Protocols: +DefaultRoute
       DNS Domain: lan

Link 7 (vpn0)
       Current Scopes: DNS
       Protocols: -DefaultRoute
       DNS Domain: corp.example ~.
"""

        self.assertEqual(
            ["vpn0"],
            helper.resolved_dns_root_route_devices_from_text(output),
        )

    def test_route_destination_matcher_covers_def1_fakeip_tailscale_and_ipv6(self):
        cases = (
            ({"dst": "0.0.0.0/1"}, 4, True),
            ({"dst": "128.0.0.0/1"}, 4, True),
            ({"dst": "198.18.0.1/32"}, 4, True),
            ({"dst": "100.64.0.0/10"}, 4, False),
            ({"dst": "::/1"}, 6, True),
            ({"dst": "8000::/1"}, 6, True),
            ({"dst": "10.0.0.0/8"}, 4, False),
            ({"dst": "198.18.0.0/15"}, 6, False),
        )
        for route, family, expected in cases:
            with self.subTest(route=route, family=family):
                self.assertEqual(
                    expected,
                    helper.route_matches_competing_tunnel_destination(route, family),
                )

    def test_route_preflight_preserves_standard_local_main_and_default_rules(self):
        standard_rules = [
            {"priority": 0, "src": "all", "table": "local"},
            {"priority": 32766, "src": "all", "table": "main"},
            {"priority": 32767, "src": "all", "table": "default"},
        ]
        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(
                helper,
                "query_ip_json",
                side_effect=[[], standard_rules, [], [], [], standard_rules, []],
            ) as query_ip_json,
            mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None),
        ):
            helper.validate_route_network_state("ozero-sbox")
        query_ip_json.assert_any_call(
            ["-4", "route", "show", "table", str(helper.ROUTE_TABLE)],
            allow_missing=True,
        )

    def test_route_preflight_rejects_unknown_or_unsupported_earlier_rules(self):
        earlier_rules = (
            {"priority": 1000, "uidrange": "1000-1000", "table": "main"},
            {"priority": 1000, "fwmark": "0x1", "table": "main"},
            {"priority": "unknown", "table": "main"},
            {"priority": 0, "src": "all", "table": "main"},
        )
        for rule in earlier_rules:
            with self.subTest(rule=rule):
                with (
                    mock.patch.object(helper.os.path, "exists", return_value=True),
                    mock.patch.object(helper, "query_ip_json", side_effect=[[], [rule]]),
                ):
                    with self.assertRaises(helper.HelperError):
                        helper.validate_route_network_state("ozero-sbox")

    def test_route_preflight_rejects_rules_between_bypass_and_tunnel_priorities(self):
        for priority in (
            helper.BYPASS_PRIORITY + 3,
            helper.BRIDGE_RULE_INDEX_BASE + 2,
            helper.TUNNEL_PRIORITY - 1,
        ):
            rule = {"priority": priority, "src": "all", "table": "main"}
            with self.subTest(priority=priority), mock.patch.object(
                helper.os.path, "exists", return_value=True
            ), mock.patch.object(helper, "query_ip_json", side_effect=[[], [rule]]):
                with self.assertRaisesRegex(
                    helper.HelperError,
                    "An earlier routing policy rule can bypass the Ozero tunnel",
                ):
                    helper.validate_route_network_state("ozero-sbox")

    def test_bridge_policy_rule_slots_precede_the_policy_tunnel_rule(self):
        self.assertEqual(19_000, helper.TUNNEL_PRIORITY)
        self.assertLess(helper.BRIDGE_RULE_INDEX_BASE + 1, helper.TUNNEL_PRIORITY)
        self.assertNotIn(
            helper.TUNNEL_PRIORITY,
            {
                helper.BYPASS_PRIORITY,
                helper.MARK_PRIORITY,
                helper.BRIDGE_RULE_INDEX_BASE,
                helper.BRIDGE_RULE_INDEX_BASE + 1,
            },
        )

    def test_existing_bridge_policy_rules_block_late_tunnel_lease_creation(self):
        rules = [
            {"priority": 0, "src": "all", "table": "local"},
            {"priority": helper.BRIDGE_RULE_INDEX_BASE, "lookup": helper.BRIDGE_TABLE_INDEX_BASE},
            {"priority": helper.BRIDGE_RULE_INDEX_BASE + 1, "lookup": helper.BRIDGE_TABLE_INDEX_BASE},
            {"priority": 32766, "src": "all", "table": "main"},
            {"priority": 32767, "src": "all", "table": "default"},
        ]
        with (
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(helper, "query_ip_json", side_effect=[[], rules]),
        ):
            with self.assertRaisesRegex(
                helper.HelperError,
                "An earlier routing policy rule can bypass the Ozero tunnel",
            ):
                helper.validate_route_network_state(helper.POLICY_TUN_INTERFACE)


class SplitTunnelBridgeRouteTest(SplitTunnelRouteFixture):
    def test_bridge_route_table_is_bound_to_singbox_external_tun_and_reserved_index(self):
        plan = helper.validate_routes_request(self.bridge_route_plan())
        operations = helper.planned_route_operations(plan)
        self.assertEqual(
            operations[0],
            {"kind": "bridge_route_table", "value": helper.BRIDGE_TABLE_INDEX_BASE},
        )

        for invalid in (
            self.bridge_route_plan(bridgeRouteTables=[helper.BRIDGE_TABLE_INDEX_BASE + 1]),
            self.bridge_route_plan(bridgeRouteTables=[True]),
            self.bridge_route_plan(interfaceName="ozero123456789"),
            self.bridge_route_plan(externalTunnel=False),
            self.bridge_route_plan(bridgeRouteTables=[helper.BRIDGE_TABLE_INDEX_BASE] * 2),
        ):
            with self.subTest(invalid=invalid), self.assertRaises(helper.HelperError):
                helper.validate_routes_request(invalid)

    def test_bridge_table_preflight_rejects_foreign_routes_and_rules_without_flushing(self):
        with (
            mock.patch.object(helper, "bridge_route_table_routes", side_effect=[[{"dst": "default"}]]),
            mock.patch.object(helper, "run_ip") as run_ip,
        ):
            with self.assertRaises(helper.HelperError):
                helper.validate_bridge_route_tables_available({
                    "bridgeRouteTables": [helper.BRIDGE_TABLE_INDEX_BASE],
                })
        run_ip.assert_not_called()

        with (
            mock.patch.object(helper, "bridge_route_table_routes", return_value=[]),
            mock.patch.object(helper, "query_ip_json", return_value=[{"priority": helper.BRIDGE_RULE_INDEX_BASE}]),
        ):
            with self.assertRaises(helper.HelperError):
                helper.validate_bridge_route_tables_available({
                    "bridgeRouteTables": [helper.BRIDGE_TABLE_INDEX_BASE],
                })

    def test_bridge_return_guard_preflight_and_exact_protocol_owned_cleanup(self):
        plan = helper.validate_routes_request(self.bridge_route_plan())
        guard4, guard6 = helper.planned_bridge_return_guards(plan)
        with mock.patch.object(helper, "query_ip_json", return_value=[]) as query:
            helper.validate_bridge_return_ports_available(plan)
        self.assertEqual([
            mock.call(["-4", "route", "show", "table", "254", "exact", guard4["value"]], allow_missing=True),
            mock.call(["-4", "route", "show", "table", "255", "exact", guard4["value"]], allow_missing=True),
            mock.call(["-6", "route", "show", "table", "254", "exact", guard6["value"]], allow_missing=True),
            mock.call(["-6", "route", "show", "table", "255", "exact", guard6["value"]], allow_missing=True),
        ], query.call_args_list)
        with mock.patch.object(helper, "query_ip_json", return_value=[{"dst": "192.0.2.1", "dev": "foreign0"}]), \
                mock.patch.object(helper, "run_ip") as run, self.assertRaisesRegex(helper.HelperError, "already routed"):
            helper.validate_bridge_return_ports_available(plan)
        run.assert_not_called()
        # Priority-0 local lookup beats all main-table guards, including
        # unicast addresses assigned to a physical interface from a /24 or /64.
        for responses in ([[], [{"type": "local", "dst": "192.0.2.1", "dev": "foreign0"}]],
                          [[], [], [], [{"type": "local", "dst": "2001:db8::1", "dev": "foreign0"}]]):
            with mock.patch.object(helper, "query_ip_json", side_effect=responses), \
                    mock.patch.object(helper, "run_ip") as run, self.assertRaisesRegex(helper.HelperError, "already routed"):
                helper.validate_bridge_return_ports_available(plan)
            run.assert_not_called()

        for operation in (guard4, guard6):
            family = operation["family"]
            route = {"type": "unreachable", "dst": operation["value"].split("/")[0],
                     "metric": helper.ROUTE_GUARD_METRIC}
            if family == 6:
                route["dev"] = "lo"
            with mock.patch.object(helper, "query_ip_json", side_effect=[[route], []]) as query, \
                    mock.patch.object(helper, "run_ip") as run:
                helper.add_route_operation(operation, plan)
                helper.remove_route_operation(operation, plan)
            arguments = [
                "-" + str(family), "route", "show", "table", "254", "exact", operation["value"],
                "proto", str(helper.BRIDGE_RETURN_GUARD_PROTOCOL),
            ]
            self.assertEqual([mock.call(arguments, allow_missing=True), mock.call(arguments, allow_missing=True)], query.call_args_list)
            self.assertEqual([
                mock.call(helper.bridge_return_guard_command(operation, "add")),
                mock.call(helper.bridge_return_guard_command(operation, "del"), allow_missing=True),
            ], run.call_args_list)

            for invalid in (
                dict(route, type="unicast"), dict(route, metric=1), dict(route, dev="foreign0"),
                dict(route, gateway="192.0.2.2"), dict(route, src="192.0.2.3"), dict(route, dst="invalid"),
            ):
                with self.subTest(invalid=invalid), mock.patch.object(helper, "query_ip_json", return_value=[invalid]), \
                        mock.patch.object(helper, "run_ip") as run, self.assertRaises(helper.HelperError):
                    helper.remove_route_operation(operation, plan)
                run.assert_not_called()

        with mock.patch.object(helper, "query_ip_json", return_value=[]), mock.patch.object(helper, "run_ip") as run:
            helper.remove_route_operation(guard4, plan)
        run.assert_not_called()
        with mock.patch.object(helper, "query_ip_json", return_value=[{
            "type": "unreachable", "dst": "192.0.2.1", "metric": helper.ROUTE_GUARD_METRIC,
        }]), mock.patch.object(helper, "run_ip"), self.assertRaisesRegex(helper.HelperError, "remains"):
            helper.remove_route_operation(guard4, plan)

    def test_detached_bridge_rule_is_removable_only_when_the_upstream_link_is_gone(self):
        rule = {"priority": helper.BRIDGE_RULE_INDEX_BASE, "src": "all", "iif": "bridge0",
                "table": helper.BRIDGE_TABLE_INDEX_BASE, "iif_detached": None}
        with mock.patch.object(helper.os.path, "exists", return_value=False):
            self.assertEqual(["-4", "rule", "del", "priority", "18000", "iif", "bridge0", "lookup", "20300"],
                             helper.bridge_rule_delete_arguments(rule, helper.BRIDGE_TABLE_INDEX_BASE, 4))
            for invalid in (dict(rule, iif="foreign0"), dict(rule, iif_detached=True), dict(rule, fwmark="0x1")):
                self.assertIsNone(helper.bridge_rule_delete_arguments(invalid, helper.BRIDGE_TABLE_INDEX_BASE, 4))
        with mock.patch.object(helper.os.path, "exists", return_value=True):
            self.assertIsNone(helper.bridge_rule_delete_arguments(rule, helper.BRIDGE_TABLE_INDEX_BASE, 4))

    def test_missing_bridge_fib_table_accepts_only_exact_iproute_json_responses(self):
        expected_stderr = b"Error: ipv4: FIB table does not exist.\nDump terminated\n"
        for stdout in (b"", b"[]", b"[]\n", b"["):
            with self.subTest(stdout=stdout), mock.patch.object(
                helper.subprocess,
                "run",
                return_value=mock.Mock(returncode=2, stdout=stdout, stderr=expected_stderr),
            ):
                self.assertEqual(
                    helper.bridge_route_table_routes(helper.BRIDGE_TABLE_INDEX_BASE, 4),
                    [],
                )

        for returncode, stdout, stderr, expected_error in (
            (2, b"[", expected_stderr + b"unexpected", "iproute2 exited with status 2"),
            (2, b"[", b"Error: ipv4: permission denied.\n", "iproute2 exited with status 2"),
            (0, b"[", b"", "iproute2 returned invalid route JSON"),
        ):
            with self.subTest(returncode=returncode, stdout=stdout, stderr=stderr), mock.patch.object(
                helper.subprocess,
                "run",
                return_value=mock.Mock(returncode=returncode, stdout=stdout, stderr=stderr),
            ):
                with self.assertRaisesRegex(helper.HelperError, expected_error):
                    helper.bridge_route_table_routes(helper.BRIDGE_TABLE_INDEX_BASE, 4)

    def test_bridge_route_table_inspection_errors_identify_safe_failure_class(self):
        for failure, expected in (
            (FileNotFoundError(), "iproute2 could not be executed"),
            (helper.subprocess.TimeoutExpired("ip", 1), "iproute2 route-table query timed out"),
        ):
            with self.subTest(expected=expected), mock.patch.object(
                helper.subprocess,
                "run",
                side_effect=failure,
            ):
                with self.assertRaisesRegex(helper.HelperError, expected):
                    helper.bridge_route_table_routes(helper.BRIDGE_TABLE_INDEX_BASE, 4)

        with mock.patch.object(
            helper.subprocess,
            "run",
            return_value=mock.Mock(returncode=0, stdout=b"[", stderr=b""),
        ):
            with self.assertRaisesRegex(helper.HelperError, "iproute2 returned invalid route JSON"):
                helper.bridge_route_table_routes(helper.BRIDGE_TABLE_INDEX_BASE, 4)

        with mock.patch.object(
            helper.subprocess,
            "run",
            return_value=mock.Mock(returncode=0, stdout=b"{}", stderr=b""),
        ):
            with self.assertRaisesRegex(helper.HelperError, "iproute2 returned an unexpected route JSON shape"):
                helper.bridge_route_table_routes(helper.BRIDGE_TABLE_INDEX_BASE, 4)

    def test_bridge_cleanup_preserves_foreign_route_added_after_preflight(self):
        foreign_route = {"dst": "default", "dev": "other0", "protocol": "static"}
        with (
            mock.patch.object(helper, "bridge_route_table_routes", side_effect=[
                [], [], [foreign_route], [],
            ]),
            mock.patch.object(helper, "bridge_route_table_rules", return_value=[]),
            mock.patch.object(helper, "query_ip_json", return_value=[]),
            mock.patch.object(helper, "run_ip") as run_ip,
        ):
            helper.validate_bridge_route_tables_available({
                "bridgeRouteTables": [helper.BRIDGE_TABLE_INDEX_BASE],
            })
            with self.assertRaisesRegex(
                helper.HelperError,
                "ipv4 Bridge routes remain without provable sing-box ownership",
            ):
                helper.cleanup_bridge_route_table(helper.BRIDGE_TABLE_INDEX_BASE)

        run_ip.assert_not_called()
        with mock.patch.object(helper, "run_ip") as run_ip:
            with self.assertRaises(helper.HelperError):
                helper.cleanup_bridge_route_table(helper.BRIDGE_TABLE_INDEX_BASE + helper.BRIDGE_TABLE_INDEX_COUNT)
        run_ip.assert_not_called()

    def test_bridge_cleanup_removes_exact_routes_on_reserved_egress_and_blackhole_defaults(self):
        ipv4_routes = [
            {"dst": "default", "dev": "ozero-warp", "protocol": "static"},
            {"dst": "10.254.254.0/24", "dev": "ozero-warp", "scope": "link", "protocol": "kernel"},
        ]
        ipv6_routes = [
            {"type": "blackhole", "dst": "default", "dev": "lo", "metric": 1024, "pref": "medium"},
        ]

        with (
            mock.patch.object(helper, "bridge_route_table_routes", side_effect=[
                ipv4_routes, ipv6_routes, [], [],
            ]),
            mock.patch.object(helper, "bridge_route_table_rules", return_value=[]),
            mock.patch.object(helper, "run_ip") as run_ip,
        ):
            helper.cleanup_bridge_route_table(helper.BRIDGE_TABLE_INDEX_BASE)

        self.assertEqual(
            [call.args[0] for call in run_ip.call_args_list],
            [
                ["-4", "route", "del", "default", "table", "20300", "dev", "ozero-warp"],
                ["-4", "route", "del", "10.254.254.0/24", "table", "20300", "dev", "ozero-warp"],
                ["-6", "route", "del", "blackhole", "default", "table", "20300", "dev", "lo", "metric", "1024"],
            ],
        )

    def test_bridge_cleanup_rejects_an_unsupported_route_before_deleting_owned_siblings(self):
        routes = [
            {"dst": "default", "dev": "ozero-warp"},
            {"dst": "198.51.100.0/24", "dev": "other0", "protocol": "static"},
            {"dst": "203.0.113.0/24", "dev": "ozero-warp", "nexthops": [{"dev": "other0"}]},
        ]
        with (
            mock.patch.object(helper, "bridge_route_table_routes", side_effect=[routes, [], [], []]),
            mock.patch.object(helper, "bridge_route_table_rules", return_value=[]),
            mock.patch.object(helper, "run_ip") as run_ip,
        ):
            with self.assertRaisesRegex(
                helper.HelperError,
                "ipv4 Bridge routes remain without provable sing-box ownership",
            ):
                helper.cleanup_bridge_route_table(helper.BRIDGE_TABLE_INDEX_BASE)

        run_ip.assert_not_called()

    def test_bridge_rule_cleanup_fails_closed_without_deleting_unmatched_rules(self):
        bridge_rules = mock.Mock(side_effect=[
            [{"priority": helper.BRIDGE_RULE_INDEX_BASE}],
            [{"priority": helper.BRIDGE_RULE_INDEX_BASE}],
            [],
            [],
        ])
        with (
            mock.patch.object(helper, "bridge_route_table_routes", return_value=[]),
            mock.patch.object(helper, "bridge_route_table_rules", bridge_rules),
            mock.patch.object(helper, "run_ip") as run_ip,
        ):
            with self.assertRaisesRegex(helper.HelperError, "ipv4 Bridge policy rules remain"):
                helper.cleanup_bridge_route_table(helper.BRIDGE_TABLE_INDEX_BASE)
        self.assertEqual(bridge_rules.call_count, 4)
        run_ip.assert_not_called()

    def test_bridge_rule_cleanup_deletes_only_complete_singbox_rule_shapes(self):
        ipv4_bridge_iif = {
            "priority": helper.BRIDGE_RULE_INDEX_BASE,
            "src": "all",
            "iif": "sb-bridge0",
            "table": helper.BRIDGE_TABLE_INDEX_BASE,
        }
        ipv4_bridge_destination = {
            "priority": helper.BRIDGE_RULE_INDEX_BASE + 1,
            "src": "all",
            "dst": "198.18.0.10",
            "table": "main",
        }
        foreign_priority = {
            "priority": helper.BRIDGE_RULE_INDEX_BASE,
            "src": "all",
            "iif": "other0",
            "table": helper.BRIDGE_TABLE_INDEX_BASE,
            "fwmark": "0x2/0xff",
        }
        foreign_table_rule = {
            "priority": helper.BRIDGE_RULE_INDEX_BASE + 4,
            "src": "all",
            "iif": "other0",
            "table": helper.BRIDGE_TABLE_INDEX_BASE,
        }
        bridge_rules = mock.Mock(side_effect=[
            [ipv4_bridge_iif, ipv4_bridge_destination, foreign_priority, foreign_table_rule],
            [foreign_priority, foreign_table_rule],
            [],
            [foreign_priority, foreign_table_rule],
        ])
        with (
            mock.patch.object(helper, "bridge_route_table_routes", return_value=[]),
            mock.patch.object(helper, "bridge_route_table_rules", bridge_rules),
            mock.patch.object(helper, "run_ip") as run_ip,
        ):
            with self.assertRaisesRegex(helper.HelperError, "ipv6 Bridge policy rules remain"):
                helper.cleanup_bridge_route_table(helper.BRIDGE_TABLE_INDEX_BASE)

        self.assertEqual(
            [call.args[0] for call in run_ip.call_args_list],
            [
                ["-4", "rule", "del", "priority", "18000", "iif", "sb-bridge0", "lookup", "20300"],
                ["-4", "rule", "del", "priority", "18001", "to", "198.18.0.10/32", "lookup", "main"],
            ],
        )

    def test_bridge_rule_cleanup_rejects_rules_with_extra_kernel_selectors(self):
        cases = (
            ({"priority": 18000, "iif": "sb-bridge0", "table": 20300, "fwmark": "0x1"}, 4),
            ({"priority": 18001, "dst": "198.18.0.10", "table": "main", "protocol": "static"}, 4),
            ({"priority": 18001, "dst": "198.18.0.10/32", "table": "main"}, 6),
            ({"priority": 18001, "dst": "198.18.0.0/24", "table": "main"}, 4),
        )
        for rule, family in cases:
            with self.subTest(rule=rule, family=family):
                self.assertIsNone(helper.bridge_rule_delete_arguments(
                    rule, helper.BRIDGE_TABLE_INDEX_BASE, family,
                ))

    def test_bridge_table_cleanup_is_bound_to_the_route_lease_journal(self):
        plan = helper.validate_routes_request(self.bridge_route_plan())
        lease_id = "12345678-1234-4234-8234-123456789abc"
        state = {
            "version": helper.STATE_VERSION,
            "uuid": lease_id,
            "uid": 1000,
            "tunnelUuid": "87654321-4321-4321-8321-cba987654321",
            "mode": "routes",
            "phase": "active",
            "plan": plan,
            "applied": helper.planned_route_operations(plan),
        }
        validated = helper.validate_route_state(state, lease_id)
        self.assertEqual(validated["plan"]["bridgeRouteTables"], [helper.BRIDGE_TABLE_INDEX_BASE])
        self.assertEqual(validated["applied"][0], {
            "kind": "bridge_route_table",
            "value": helper.BRIDGE_TABLE_INDEX_BASE,
        })
        with self.assertRaises(helper.HelperError):
            helper.validate_route_state(dict(state, applied=[]), lease_id)

    def test_bridge_preflight_failure_does_not_create_a_cleanup_lease(self):
        request = helper.validate_routes_request(self.bridge_route_plan())
        lease_id = "12345678-1234-4234-8234-123456789abc"
        tunnel_state = {"uuid": "87654321-4321-4321-8321-cba987654321"}
        with (
            mock.patch.object(helper.os.path, "lexists", return_value=False),
            mock.patch.object(helper, "state_path", return_value="/run/ozero-vpn/routes.json"),
            mock.patch.object(helper, "ensure_no_route_lease"),
            mock.patch.object(helper, "find_active_singbox_tun_lease", return_value=tunnel_state),
            mock.patch.object(helper, "ensure_singbox_tun_interface"),
            mock.patch.object(helper, "ensure_tun_interface"),
            mock.patch.object(helper, "validate_route_network_state") as validate_routes,
            mock.patch.object(helper, "validate_bridge_route_tables_available", side_effect=helper.HelperError("foreign table")),
            mock.patch.object(helper, "write_state") as write_state,
        ):
            with self.assertRaisesRegex(helper.HelperError, "foreign table"):
                helper.start_routes(lease_id, 1000, request)
        write_state.assert_not_called()
        validate_routes.assert_not_called()


class SplitTunnelRouteRollbackTest(SplitTunnelRouteFixture):
    def test_cancel_during_route_preflight_does_not_disconnect_foreign_vpn(self):
        import threading

        request = helper.validate_routes_request(dict(
            self.bridge_route_plan(), consentHandover=True,
            handoverIdentity={"interfaceName": "wg0", "interfaceIndex": 4, "manager": "systemd-wg-quick"},
        ))
        lease_id = "12345678-1234-4234-8234-123456789abc"
        tunnel_state = {"uuid": "87654321-4321-4321-8321-cba987654321"}
        cancelled = threading.Event()

        def find_vpn(_device):
            cancelled.set()
            return ("vpn-uuid", "wireguard", "wg0")

        with (
            mock.patch.object(helper.os.path, "lexists", return_value=False),
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(helper, "ensure_no_route_lease"),
            mock.patch.object(helper, "find_active_singbox_tun_lease", return_value=tunnel_state),
            mock.patch.object(helper, "ensure_singbox_tun_interface"),
            mock.patch.object(helper, "ensure_tun_interface"),
            mock.patch.object(helper, "validate_bridge_route_tables_available"),
            mock.patch.object(helper, "query_ip_json", side_effect=[[], [{"priority": 1000, "table": 52}]]),
            mock.patch.object(helper, "describe_conflicting_tunnel", return_value=("52", "wg0", "wireguard")),
            mock.patch.object(helper, "network_manager_vpn_for_device", side_effect=find_vpn),
            mock.patch.object(helper, "disconnect_network_manager_vpn") as disconnect,
            mock.patch.object(helper, "write_state") as write_state,
        ):
            with self.assertRaises(helper.HelperError):
                helper.start_routes(lease_id, 1000, request, cancelled)

        disconnect.assert_not_called()
        write_state.assert_not_called()

    def test_route_conflict_after_bridge_preflight_does_not_journal_a_lease(self):
        request = helper.validate_routes_request(self.bridge_route_plan())
        lease_id = "12345678-1234-4234-8234-123456789abc"
        tunnel_state = {"uuid": "87654321-4321-4321-8321-cba987654321"}
        with (
            mock.patch.object(helper.os.path, "lexists", return_value=False),
            mock.patch.object(helper, "state_path", return_value="/run/ozero-vpn/routes.json"),
            mock.patch.object(helper, "ensure_no_route_lease"),
            mock.patch.object(helper, "find_active_singbox_tun_lease", return_value=tunnel_state),
            mock.patch.object(helper, "ensure_singbox_tun_interface"),
            mock.patch.object(helper, "ensure_tun_interface"),
            mock.patch.object(
                helper,
                "validate_route_network_state",
                side_effect=helper.HelperError("An earlier routing policy rule can bypass the Ozero tunnel"),
            ),
            mock.patch.object(helper, "validate_bridge_route_tables_available") as validate_bridge,
            mock.patch.object(helper, "write_state") as write_state,
        ):
            with self.assertRaisesRegex(
                helper.HelperError,
                "An earlier routing policy rule can bypass the Ozero tunnel",
            ):
                helper.start_routes(lease_id, 1000, request)
        validate_bridge.assert_called_once_with(request)
        write_state.assert_not_called()

    def test_route_preflight_cannot_adopt_replacement_native_tun_after_handover(self):
        from copy import deepcopy

        lease = "12345678-1234-4234-8234-123456789abc"
        parent = "87654321-4321-4321-8321-cba987654321"
        connection = {"uuid": "00000000-0000-4000-8000-000000000001", "type": "wireguard", "device": "wg0"}
        for interface_name, find in (("ozero-fptn", "find_active_fptn_tun_lease"),
                                     ("ozero-urnet", "find_active_urnetwork_tun_lease")):
            plan = helper.validate_routes_request(dict(self.bridge_route_plan(), interfaceName=interface_name,
                bridgeRouteTables=[], addresses=[], consentHandover=True,
                handoverIdentity={"interfaceName": "wg0", "interfaceIndex": 4, "manager": "systemd-wg-quick"}))
            native = {"uuid": parent, "linkIndex": 42, "nativeIdentityRequired": True}
            observed = 42
            writes = []

            def preflight(_interface, *, on_handoff, **_kwargs):
                nonlocal observed
                on_handoff(connection)
                observed = 99

            with self.subTest(interface=interface_name), \
                    mock.patch.object(helper.os.path, "lexists", return_value=False), \
                    mock.patch.object(helper, "ensure_no_route_lease"), \
                    mock.patch.object(helper, find, return_value=native), \
                    mock.patch.object(helper, "ensure_tun_interface"), \
                    mock.patch.object(helper, "validate_bridge_route_tables_available"), \
                    mock.patch.object(helper, "validate_route_network_state", side_effect=preflight), \
                    mock.patch.object(helper, "tunnel_link_index", side_effect=lambda _: observed), \
                    mock.patch.object(helper, "write_state", side_effect=lambda state, **_: writes.append(deepcopy(state))), \
                    mock.patch.object(helper, "add_route_operation") as add, \
                    mock.patch.object(helper, "remove_route_operation") as remove_routes, \
                    mock.patch.object(helper, "restore_managed_vpns") as restore, \
                    mock.patch.object(helper, "remove_state") as remove:
                with self.assertRaisesRegex(helper.HelperError, "identity changed during route preflight"):
                    helper.start_routes(lease, 1000, plan)
            add.assert_not_called()
            remove_routes.assert_not_called()
            self.assertFalse(any("linkIndex" in state or state["applied"] for state in writes))
            self.assertEqual("stopping", writes[-1]["phase"])
            self.assertEqual([connection], writes[-1]["handoffConnections"])
            restore.assert_called_once_with(writes[-1], preserve_on_conflict=True)
            remove.assert_called_once_with(lease)

    def test_mid_start_routing_failure_rolls_back_bridge_and_tunnel_operations_in_reverse(self):
        request = helper.validate_routes_request(self.bridge_route_plan())
        lease_id = "12345678-1234-4234-8234-123456789abc"
        tunnel_state = {"uuid": "87654321-4321-4321-8321-cba987654321"}
        plan_operations = helper.planned_route_operations(request, True)
        failed_index = next(
            index for index, operation in enumerate(plan_operations)
            if operation["kind"] == "tunnel_rule"
        )
        attempted = []
        removed = []
        saved_state = []

        def add_operation(operation, _plan, _backend, link_index, owner):
            self.assertEqual((42, lease_id), (link_index, owner))
            attempted.append(operation)
            if operation["kind"] == "tunnel_rule":
                raise helper.HelperError("simulated tunnel rule setup failure")

        def write_state(state, create=False):
            if not saved_state:
                saved_state.append(state)

        with (
            mock.patch.object(helper.os.path, "lexists", return_value=False),
            mock.patch.object(helper, "state_path", return_value="/run/ozero-vpn/routes.json"),
            mock.patch.object(helper, "ensure_no_route_lease"),
            mock.patch.object(helper, "find_active_singbox_tun_lease", return_value=tunnel_state),
            mock.patch.object(helper, "ensure_singbox_tun_interface"),
            mock.patch.object(helper, "ensure_tun_interface"),
            mock.patch.object(helper, "validate_route_network_state") as validate_routes,
            mock.patch.object(helper, "validate_bridge_route_tables_available"),
            mock.patch.object(helper, "write_state", side_effect=write_state),
            mock.patch.object(helper, "remove_state") as remove_state,
            mock.patch.object(helper, "add_route_operation", side_effect=add_operation),
            mock.patch.object(
                helper,
                "remove_route_operation",
                side_effect=lambda operation, _plan, _backend, _index, _owner, **kwargs: removed.append(operation),
            ),
        ):
            with self.assertRaisesRegex(helper.HelperError, "simulated tunnel rule setup failure"):
                helper.start_routes(lease_id, 1000, request)

        expected_attempted = plan_operations[:failed_index + 1]
        self.assertEqual(expected_attempted, attempted)
        self.assertEqual(list(reversed(expected_attempted)), removed)
        self.assertEqual([], saved_state[0]["applied"])
        remove_state.assert_called_once_with(lease_id)
        validate_routes.assert_called_once_with(
            request["interfaceName"],
            allow_managed_vpn_handover=False,
            on_handoff=mock.ANY,
            expected_handover_identity=None,
            early_capture=True,
        )

    def test_failed_start_rollback_keeps_the_route_journal_for_retry(self):
        request = helper.validate_routes_request(self.bridge_route_plan())
        lease_id = "12345678-1234-4234-8234-123456789abc"
        tunnel_state = {"uuid": "87654321-4321-4321-8321-cba987654321"}
        saved_state = []
        cleanup_calls = []

        def write_state(state, create=False):
            if not saved_state:
                saved_state.append(state)

        def add_operation(operation, _plan, _backend, link_index, owner):
            self.assertEqual((42, lease_id), (link_index, owner))
            if operation["kind"] == "tunnel_rule":
                raise helper.HelperError("simulated tunnel rule setup failure")

        def failed_cleanup(operation, _plan, _backend, link_index, owner):
            self.assertEqual((42, lease_id), (link_index, owner))
            cleanup_calls.append(operation)
            raise helper.HelperError("simulated route rollback failure")

        with (
            mock.patch.object(helper.os.path, "lexists", return_value=False),
            mock.patch.object(helper, "state_path", return_value="/run/ozero-vpn/routes.json"),
            mock.patch.object(helper, "ensure_no_route_lease"),
            mock.patch.object(helper, "find_active_singbox_tun_lease", return_value=tunnel_state),
            mock.patch.object(helper, "ensure_singbox_tun_interface"),
            mock.patch.object(helper, "ensure_tun_interface"),
            mock.patch.object(helper, "validate_route_network_state"),
            mock.patch.object(helper, "validate_bridge_route_tables_available"),
            mock.patch.object(helper, "write_state", side_effect=write_state),
            mock.patch.object(helper, "remove_state") as remove_state,
            mock.patch.object(helper, "add_route_operation", side_effect=add_operation),
            mock.patch.object(helper, "remove_route_operation", side_effect=failed_cleanup),
        ):
            with self.assertRaisesRegex(
                helper.HelperError,
                "Route setup failed; rollback is incomplete and stop must be retried",
            ):
                helper.start_routes(lease_id, 1000, request)

        retained = saved_state[0]
        expected_plan = helper.planned_route_operations(request, True)
        self.assertIs(True, retained["bridgeReturnGuards"])
        failed_tunnel_rule = expected_plan.index(
            next(operation for operation in expected_plan if operation["kind"] == "tunnel_rule")
        )
        self.assertEqual(expected_plan[:failed_tunnel_rule + 1], retained["applied"])
        self.assertEqual([expected_plan[failed_tunnel_rule]], cleanup_calls)
        remove_state.assert_not_called()

        with (
            mock.patch.object(helper, "write_state"),
            mock.patch.object(helper, "remove_route_operation") as remove_route,
            mock.patch.object(helper, "remove_state") as remove_state_retry,
        ):
            helper.rollback_routes(retained)

        self.assertEqual(list(reversed(expected_plan[:failed_tunnel_rule + 1])), [
            call.args[0] for call in remove_route.call_args_list
        ])
        remove_state_retry.assert_called_once_with(lease_id)

    def test_unowned_bridge_route_keeps_lease_for_retry_and_blocks_parent_stop(self):
        plan = helper.validate_routes_request(self.bridge_route_plan())
        lease_id = "12345678-1234-4234-8234-123456789abc"
        bridge_operation = {"kind": "bridge_route_table", "value": helper.BRIDGE_TABLE_INDEX_BASE}
        state = {
            "version": helper.STATE_VERSION,
            "uuid": lease_id,
            "uid": 1000,
            "tunnelUuid": "87654321-4321-4321-8321-cba987654321",
            "mode": "routes",
            "phase": "stopping",
            "plan": plan,
            "linkIndex": 42,
            "applied": [bridge_operation],
        }
        foreign_route = {"dst": "198.51.100.0/24", "dev": "other0", "protocol": "static"}
        with (
            mock.patch.object(helper, "write_state"),
            mock.patch.object(helper, "remove_state") as remove_state,
            mock.patch.object(helper, "bridge_route_table_routes", side_effect=[
                [foreign_route], [], [], [], [], [],
            ]),
            mock.patch.object(helper, "bridge_route_table_rules", return_value=[]),
            mock.patch.object(helper, "run_ip") as run_ip,
        ):
            with self.assertRaisesRegex(
                helper.HelperError,
                "ipv4 Bridge routes remain without provable sing-box ownership",
            ):
                helper.rollback_routes(state)
            self.assertEqual(state["applied"], [bridge_operation])
            remove_state.assert_not_called()
            run_ip.assert_not_called()

            parent_id = state["tunnelUuid"]
            parent = {
                "uuid": parent_id,
                "uid": 1000,
                "mode": "singbox-tun",
                "phase": "active",
                "interfaceName": helper.POLICY_TUN_INTERFACE,
            }
            with (
                mock.patch.object(helper, "read_state", side_effect=[parent, state]),
                mock.patch.object(helper, "lease_files", return_value=[parent_id, lease_id]),
            ):
                with self.assertRaisesRegex(
                    helper.HelperError,
                    "Tunnel routes must be removed before its TUN device",
                ):
                    helper.stop_lease(parent_id, 1000)

            helper.rollback_routes(state)
            self.assertEqual(state["applied"], [])
            remove_state.assert_called_once_with(lease_id)

    def test_validated_lan_mode_preserves_full_tunnel_safety_for_public_networks(self):
        plan = {
            "version": helper.PLAN_VERSION,
            "mode": "routes",
            "interfaceName": "ozero123456789",
            "addresses": ["10.0.0.2/32"],
            "mtu": 1400,
            "fwmark": helper.FWMARK,
            "tunnelRoutes": list(helper.LAN_PUBLIC_IPV4),
            "bypassRoutes": ["198.51.100.7/32"],
            "bypassLan": True,
        }
        validated = helper.validate_routes_request(plan)
        operations = helper.planned_route_operations(validated)
        bypasses = [
            op["value"] for op in operations
            if op["kind"] == "bypass_rule" and op["value"] != "198.51.100.7/32"
        ]

        self.assertIn("10.0.0.0/8", bypasses)
        self.assertIn("192.168.0.0/16", bypasses)
        self.assertTrue(all(route not in helper.LAN_PUBLIC_IPV4 for route in bypasses))

    def test_lan_mode_rejects_caller_supplied_route_sets(self):
        plan = {
            "version": helper.PLAN_VERSION,
            "mode": "routes",
            "interfaceName": "ozero123456789",
            "addresses": ["10.0.0.2/32"],
            "mtu": 1400,
            "fwmark": helper.FWMARK,
            "tunnelRoutes": ["0.0.0.0/0"],
            "bypassRoutes": ["198.51.100.7/32"],
            "bypassLan": True,
        }
        with self.assertRaises(helper.HelperError):
            helper.validate_routes_request(plan)


if __name__ == "__main__":
    unittest.main()
