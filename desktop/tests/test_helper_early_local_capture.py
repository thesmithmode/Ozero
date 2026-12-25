"""Early local policy routing keeps ordinary foreign RPDB rules behind the classifier."""

import copy
import json
import unittest
from unittest import mock

from test_singbox_run_mode import helper
from desktop.tests.test_helper_policy_fakeip_ipv6 import policy_request


class EarlyLocalCaptureTest(unittest.TestCase):
    def test_rule_commands_preserve_endpoint_marks_and_bridge_forwarding(self):
        operation = {"kind": "early_capture", "family": 4}
        self.assertEqual(
            ["-4", "rule", "add", "priority", str(helper.EARLY_CAPTURE_PRIORITY),
             "iif", "lo", "lookup", str(helper.ROUTE_TABLE)],
            helper.early_local_rule_command(operation, "add"),
        )
        bypass = {"kind": "early_bypass", "family": 4, "value": "100.64.0.5/32"}
        self.assertEqual(
            ["-4", "rule", "add", "priority", str(helper.EARLY_BYPASS_PRIORITY), "to", "100.64.0.5/32",
             "goto", str(helper.EARLY_CONTINUE_PRIORITY)],
            helper.early_local_rule_command(bypass, "add"),
        )
        for mark in (helper.FWMARK, helper.TGWSS_FWMARK):
            operation = {"kind": "early_mark", "family": 4, "value": mark}
            self.assertIn(str(mark) + "/0xffffffff", helper.early_local_rule_command(operation, "add"))
            self.assertEqual(str(helper.EARLY_CONTINUE_PRIORITY), helper.early_local_rule_command(operation, "add")[-1])

    def test_retained_readback_matches_exact_rule_and_rejects_changed_selectors(self):
        cases = [
            ({"kind": "early_capture", "family": 4},
             {"priority": helper.EARLY_CAPTURE_PRIORITY, "src": "all", "iif": "lo", "table": helper.ROUTE_TABLE}),
            ({"kind": "early_continue", "family": 4},
             {"priority": helper.EARLY_CONTINUE_PRIORITY, "src": "all", "nop": None}),
            ({"kind": "early_bypass", "family": 4, "value": "100.64.0.5/32"},
             {"priority": helper.EARLY_BYPASS_PRIORITY, "src": "all", "dst": "100.64.0.5",
              "goto": helper.EARLY_CONTINUE_PRIORITY}),
            ({"kind": "early_mark", "family": 4, "value": helper.FWMARK},
             {"priority": helper.EARLY_MARK_PRIORITY, "src": "all", "fwmark": hex(helper.FWMARK),
              "goto": helper.EARLY_CONTINUE_PRIORITY}),
        ]
        for operation, rule in cases:
            with self.subTest(operation=operation):
                self.assertTrue(helper.retained_early_local_rule_matches(rule, operation, 4))
                for change in ({"src": "10.0.0.0/8"}, {"not": None}, {"priority": 4}):
                    self.assertFalse(helper.retained_early_local_rule_matches(dict(rule, **change), operation, 4))
        capture, rule = cases[0]
        self.assertFalse(helper.retained_early_local_rule_matches(dict(rule, iif="eth0"), capture, 4))
        mark, rule = cases[-1]
        self.assertFalse(helper.retained_early_local_rule_matches(dict(rule, fwmask="0xff"), mark, 4))
        self.assertFalse(helper.retained_early_local_rule_matches(dict(rule, goto=9000), mark, 4))

    def test_rule_matchers_reject_inexact_actions_and_accept_json_variants(self):
        capture = {"kind": "early_capture", "family": 6}
        capture_rule = {"priority": helper.EARLY_CAPTURE_PRIORITY, "iif": "lo", "lookup": str(helper.ROUTE_TABLE)}
        self.assertTrue(helper.retained_early_local_rule_matches(capture_rule, capture, 6))
        for change in ({"table": helper.ROUTE_TABLE}, {"lookup": "main"}, {"oif": "eth0"}, {"iif": "eth0"}):
            self.assertFalse(helper.retained_early_local_rule_matches(dict(capture_rule, **change), capture, 6))
        reject = {"kind": "early_reject", "family": 6}
        rejected = {"priority": helper.EARLY_REJECT_PRIORITY, "iif": "lo", "action": "unreachable"}
        numeric = dict(rejected, src="all", action="7")
        self.assertTrue(helper.retained_early_local_rule_matches(numeric, reject, 6))
        for change in ({"action": "6"}, {"action": "8"}, {"action": "07"}, {"action": None},
                       {"unreachable": None}, {"iif": "eth0"}, {"table": "7"}, {"action": ["7"]}):
            self.assertFalse(helper.retained_early_local_rule_matches({**numeric, **change}, reject, 6))
        self.assertTrue(helper.retained_early_local_rule_matches(rejected, reject, 6))
        self.assertTrue(helper.retained_early_local_rule_matches(
            {"priority": helper.EARLY_REJECT_PRIORITY, "iif": "lo", "unreachable": None}, reject, 6))
        self.assertFalse(helper.retained_early_local_rule_matches(dict(rejected, iif="eth0"), reject, 6))
        continuation = {"kind": "early_continue", "family": 6}
        self.assertTrue(helper.retained_early_local_rule_matches(
            {"priority": helper.EARLY_CONTINUE_PRIORITY, "action": "nop"}, continuation, 6))
        for change in ({"action": "goto"}, {"nop": None, "action": "nop"}, {"iif": "lo"}):
            row = {"priority": helper.EARLY_CONTINUE_PRIORITY, "action": "nop"}
            row.update(change)
            self.assertFalse(helper.retained_early_local_rule_matches(row, continuation, 6))
        bypass = {"kind": "early_bypass", "family": 6, "value": "2001:db8::/32"}
        row = {"priority": helper.EARLY_BYPASS_PRIORITY, "dst": "2001:db8::", "dstlen": 32,
               "action": "goto", "goto": helper.EARLY_CONTINUE_PRIORITY}
        self.assertTrue(helper.retained_early_local_rule_matches(row, bypass, 6))
        for change in ({"dstlen": 33}, {"dst": "broken"}, {"goto": "103"}, {"action": "unreachable"},
                       {"fwmark": "0x1"}, {"priority": 99}):
            self.assertFalse(helper.retained_early_local_rule_matches(dict(row, **change), bypass, 6))
        mark = {"kind": "early_mark", "family": 4, "value": helper.FWMARK}
        row = {"priority": helper.EARLY_MARK_PRIORITY, "fwmark": hex(helper.FWMARK) + "/0xffffffff",
               "goto": helper.EARLY_CONTINUE_PRIORITY}
        self.assertTrue(helper.retained_early_local_rule_matches(row, mark, 4))
        for change in ({"fwmask": "0xff"}, {"fwmark": "0x0/0xffffffff"}, {"priority": 99}, {"dst": "1.1.1.1"}):
            self.assertFalse(helper.retained_early_local_rule_matches(dict(row, **change), mark, 4))
        self.assertFalse(helper.retained_early_local_rule_matches(row, {"kind": "early_unknown", "family": 4}, 4))
        with self.assertRaises(helper.HelperError):
            helper.early_local_rule_command({"kind": "early_unknown", "family": 4}, "add")

    def test_add_and_remove_capture_read_back_and_fail_closed_without_link_identity(self):
        plan = {"interfaceName": "ozero-sbox"}
        operation = {"kind": "early_capture", "family": 4}
        with mock.patch.object(helper, "run_ip") as run, \
                mock.patch.object(helper, "require_early_local_guard") as verify:
            helper.add_route_operation(operation, plan, link_index=42)
            self.assertEqual([mock.call(plan, 4, include_capture=False), mock.call(plan, 4, include_capture=True)],
                             verify.call_args_list)
            run.assert_called_once_with(helper.early_local_rule_command(operation, "add"))
            helper.remove_route_operation(operation, plan, link_index=42)
            run.assert_called_with(helper.early_local_rule_command(operation, "del"), allow_missing=True)
        with mock.patch.object(helper, "run_ip") as run, mock.patch.object(helper, "query_ip_json", return_value=[]):
            helper.remove_route_operation(operation, plan, link_index=None)
            run.assert_not_called()
        for rules in (None, [{}], [{"priority": helper.EARLY_CAPTURE_PRIORITY}]):
            with self.subTest(rules=rules), mock.patch.object(helper, "query_ip_json", return_value=rules), \
                    self.assertRaisesRegex(helper.HelperError, "ownership cannot be established"):
                helper.remove_route_operation(operation, plan, link_index=None)

    def test_readback_rejects_missing_duplicate_and_preempting_rules(self):
        plan = {"bridgeRouteTables": [], "tunnelRoutes": ["0.0.0.0/1", "128.0.0.0/1"],
                "bypassRoutes": ["100.64.0.5/32"], "bypassLan": False, "dnsServers": []}
        rows = [
            {"priority": 0, "src": "all", "table": 255},
            {"priority": helper.EARLY_BYPASS_PRIORITY, "src": "all", "dst": "100.64.0.5",
             "goto": helper.EARLY_CONTINUE_PRIORITY},
            *[{"priority": helper.EARLY_MARK_PRIORITY, "src": "all", "fwmark": hex(mark),
               "goto": helper.EARLY_CONTINUE_PRIORITY} for mark in (helper.FWMARK, helper.TGWSS_FWMARK)],
            {"priority": helper.EARLY_CAPTURE_PRIORITY, "src": "all", "iif": "lo", "table": helper.ROUTE_TABLE},
            {"priority": helper.EARLY_REJECT_PRIORITY, "src": "all", "iif": "lo", "action": "unreachable"},
            {"priority": helper.EARLY_CONTINUE_PRIORITY, "src": "all", "nop": None},
        ]
        with mock.patch.object(helper, "query_ip_json", return_value=rows):
            helper.require_early_local_guard(plan, 4, include_capture=True)
        without_capture = [row for row in rows if row["priority"] != helper.EARLY_CAPTURE_PRIORITY]
        with mock.patch.object(helper, "query_ip_json", return_value=without_capture):
            helper.require_early_local_guard(plan, 4, include_capture=False)
        for broken in (None, [{}], rows[:-1], rows + [rows[1]],
                       rows + [{"priority": 99, "src": "all", "table": "main"}]):
            with self.subTest(rules=broken), mock.patch.object(helper, "query_ip_json", return_value=broken), \
                    self.assertRaises(helper.HelperError):
                helper.require_early_local_guard(plan, 4, include_capture=True)

    def test_retained_guard_rejects_foreign_preemption_and_missing_early_rule(self):
        plan = {"bridgeRouteTables": [], "tunnelRoutes": ["0.0.0.0/1", "128.0.0.0/1"],
                "bypassRoutes": ["100.64.0.5/32"], "bypassLan": False, "dnsServers": []}
        operations = helper.planned_route_operations(plan, early_capture=True)
        rules = [
            {"priority": 0, "src": "all", "table": 255},
            {"priority": helper.EARLY_BYPASS_PRIORITY, "src": "all", "dst": "100.64.0.5",
             "goto": helper.EARLY_CONTINUE_PRIORITY},
            *[{"priority": helper.EARLY_MARK_PRIORITY, "src": "all", "fwmark": hex(mark),
               "goto": helper.EARLY_CONTINUE_PRIORITY} for mark in (helper.FWMARK, helper.TGWSS_FWMARK)],
            {"priority": helper.EARLY_CAPTURE_PRIORITY, "src": "all", "iif": "lo", "table": helper.ROUTE_TABLE},
            {"priority": helper.EARLY_REJECT_PRIORITY, "src": "all", "iif": "lo", "action": "unreachable"},
            {"priority": helper.EARLY_CONTINUE_PRIORITY, "src": "all", "nop": None},
            {"priority": helper.BYPASS_PRIORITY, "src": "all", "dst": "100.64.0.5", "table": "main"},
            {"priority": helper.MARK_PRIORITY, "src": "all", "fwmark": hex(helper.FWMARK), "table": "main"},
            {"priority": helper.TUNNEL_PRIORITY, "src": "all", "table": helper.ROUTE_TABLE},
        ]
        with mock.patch.object(helper, "require_retained_route_table"), \
                mock.patch.object(helper, "query_ip_json", return_value=rules):
            helper.require_retained_guard_family(4, operations, None)
        for bad in (rules[:4] + rules[5:], rules + [{"priority": 99, "src": "all", "table": "main"}]):
            with self.subTest(rules=bad), mock.patch.object(helper, "require_retained_route_table"), \
                    mock.patch.object(helper, "query_ip_json", return_value=bad), \
                    self.assertRaises(helper.HelperError):
                helper.require_retained_guard_family(4, operations, None)

    @staticmethod
    def retained_lookup_fixture(foreign_rules):
        plan = {"bridgeRouteTables": [], "tunnelRoutes": ["0.0.0.0/1", "128.0.0.0/1"],
                "bypassRoutes": [], "bypassLan": False, "dnsServers": []}
        operations = helper.planned_route_operations(plan, early_capture=True)
        no_capture = helper.planned_route_operations(plan, early_capture=False)
        early_rules = [
            {"priority": helper.EARLY_CONTINUE_PRIORITY, "src": "all", "action": "nop"},
            {"priority": helper.EARLY_MARK_PRIORITY, "src": "all", "action": "goto", "goto": helper.EARLY_CONTINUE_PRIORITY,
             "fwmark": hex(helper.FWMARK)},
            {"priority": helper.EARLY_MARK_PRIORITY, "src": "all", "action": "goto", "goto": helper.EARLY_CONTINUE_PRIORITY,
             "fwmark": hex(helper.TGWSS_FWMARK)},
            {"priority": helper.EARLY_CAPTURE_PRIORITY, "src": "all", "iif": "lo", "table": helper.ROUTE_TABLE},
            {"priority": helper.EARLY_REJECT_PRIORITY, "src": "all", "iif": "lo", "action": "unreachable"},
        ]
        rules = [
            {"priority": 0, "src": "all", "table": 255}, *early_rules, *foreign_rules,
            {"priority": helper.MARK_PRIORITY, "src": "all", "fwmark": hex(helper.FWMARK), "table": "main"},
            {"priority": helper.TUNNEL_PRIORITY, "src": "all", "table": helper.ROUTE_TABLE},
        ]
        return operations, no_capture, early_rules, rules

    def test_retained_guard_requires_safe_tailscale_table_and_early_capture(self):
        operations, no_capture, early_rules, rules = self.retained_lookup_fixture([
            {"priority": 5200, "src": "all", "not": True, "fwmark": "0x80000/0xff0000", "table": 52},
            {"priority": 5210, "src": "all", "fwmark": "0x80000/0xff0000", "table": "main", "protocol": "boot"},
            {"priority": 5230, "src": "all", "fwmark": "0x80000/0xff0000", "table": "default"},
            {"priority": 5250, "src": "all", "fwmark": "0x80000/0xff0000", "action": "unreachable"},
            {"priority": 5270, "src": "all", "table": 52},
        ])
        routes = [{"dst": "100.64.0.0/10", "dev": "tailscale0"}]

        def check(ops, table_routes):
            def query(arguments, **_kwargs):
                if "rule" in arguments:
                    return rules if ops is operations else [r for r in rules if r not in early_rules]
                if "table" in arguments and arguments[-1] == "52":
                    return table_routes
                return []
            with mock.patch.object(helper, "require_retained_route_table"), \
                    mock.patch.object(helper, "query_ip_json", side_effect=query):
                return helper.require_retained_guard_family(4, ops, None)

        check(operations, routes)
        with self.assertRaises(helper.HelperError):
            check(no_capture, [])
        with self.assertRaises(helper.HelperError):
            check(no_capture, routes)
        with self.assertRaises(helper.HelperError):
            check(operations, [{"dst": "default", "dev": "tailscale0"}])

    def test_foreign_lookup_at_mesh_priority_is_rechecked_at_handoff(self):
        for family, priority in ((4, 5270), (6, 5200)):
            rule = {"priority": priority, "src": "all", "table": 12345}
            operations, no_capture, early, rules = self.retained_lookup_fixture([rule])
            table = []
            snapshot = [rule]

            def query(arguments, **_kwargs):
                if "-" + str(family) not in arguments:
                    return []
                if "rule" in arguments:
                    return snapshot
                if arguments[-2:] == ["table", "12345"]:
                    return table
                return []

            with self.subTest(family=family, priority=priority), \
                    mock.patch.object(helper, "query_ip_json", side_effect=query), \
                    mock.patch.object(helper, "describe_fakeip_address_conflict", return_value=None), \
                    mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None), \
                    mock.patch.object(helper, "require_retained_route_table"):
                self.assertTrue(helper.validate_route_network_state(None, before_tunnel=True, early_capture=True))
                self.assertFalse(helper.validate_route_network_state(None, before_tunnel=True))
                with self.assertRaises(helper.ResidualRoutingPolicyError):
                    helper.validate_route_network_state(None, before_tunnel=True, reject_foreign_lookups=True)
                snapshot = [row for row in rules if row not in early]
                helper.require_retained_guard_family(family, no_capture, None)
                snapshot = rules
                helper.require_retained_guard_family(family, operations, None)
                for destination in ("default", "100.64.0.0/10" if family == 4 else "fd7a:115c:a1e0::/48"):
                    table[:] = [{"dst": destination, "dev": "eth0"}]
                    with self.assertRaisesRegex(helper.HelperError, "table=12345"):
                        helper.require_retained_guard_family(family, operations, None)

    def test_malformed_mesh_rule_cannot_fall_back_to_an_empty_table(self):
        for rule in ({"priority": 5200, "table": 52}, {"priority": 5270, "table": 52, "fwmark": "0x1"}):
            with self.subTest(rule=rule), mock.patch.object(helper, "query_ip_json", return_value=[]):
                self.assertFalse(helper.admitted_early_lookup(rule, 4, allow_routed=True))

    def test_preflight_requests_capture_only_for_a_mutable_foreign_lookup(self):
        def check(rules, table_routes):
            def query(arguments, **_kwargs):
                if "rule" in arguments and "-4" in arguments:
                    return rules
                if arguments[-2:] == ["table", "52"]:
                    return table_routes
                return []
            with mock.patch.object(helper.os.path, "exists", return_value=True), \
                    mock.patch.object(helper, "query_ip_json", side_effect=query), \
                    mock.patch.object(helper, "describe_conflicting_tunnel", return_value=None), \
                    mock.patch.object(helper, "describe_fakeip_address_conflict", return_value=None), \
                    mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None):
                return helper.validate_route_network_state("ozero-sbox", early_capture=True)
        self.assertFalse(check([], []))
        self.assertFalse(check([{"priority": 9010, "nop": None}], []))
        rule = {
            "priority": 5230,
            "src": "all",
            "not": True,
            "fwmark": "0x80000/0xff0000",
            "table": 52,
        }
        self.assertTrue(check([rule], []))
        self.assertTrue(check([rule], [{"dst": "100.64.0.0/10", "dev": "tailscale0"}]))

    def test_tailscale_mesh_preflight_requests_capture_and_rejects_guardless_modes(self):
        rules = [
            {"priority": 5200, "src": "all", "not": True, "fwmark": "0x80000/0xff0000", "table": "tailscale"},
            {"priority": 5270, "src": "all", "table": "tailscale"},
        ]
        numeric_rules = [dict(rule, table=52) for rule in rules]

        def query(arguments, **_kwargs):
            if "rule" in arguments:
                return numeric_rules if "-N" in arguments else rules
            if "table" in arguments and arguments[-1] == "52":
                return ([{"dst": "100.64.0.0/10", "dev": "tailscale0"}] if "-4" in arguments else
                        [{"dst": "fd7a:115c:a1e0::/48", "dev": "tailscale0"}])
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

    def test_lan_bypass_rejects_foreign_lookup_even_while_its_table_is_empty(self):
        def query(arguments, **_kwargs):
            if "rule" in arguments and "-4" in arguments:
                return [{"priority": 5230, "src": "all", "table": 52}]
            return []
        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=query), \
                mock.patch.object(helper, "describe_conflicting_tunnel", return_value=None), \
                self.assertRaises(helper.ResidualRoutingPolicyError):
            helper.validate_route_network_state("ozero-sbox", reject_foreign_lookups=True)

    def test_classifier_lan_bypass_remains_available_without_unsafe_earlier_lookup(self):
        plan = helper.validate_routes_request(policy_request(False))
        lease = "12345678-1234-4234-8234-123456789abc"
        writes = []
        with mock.patch.object(helper.os.path, "lexists", return_value=False), \
                mock.patch.object(helper, "ensure_no_route_lease"), \
                mock.patch.object(helper, "find_active_singbox_tun_lease", return_value={"uuid": lease}), \
                mock.patch.object(helper, "ensure_singbox_tun_interface"), \
                mock.patch.object(helper, "validate_policy_group_route_plan"), \
                mock.patch.object(helper, "ensure_tun_interface"), \
                mock.patch.object(helper, "validate_bridge_route_tables_available"), \
                mock.patch.object(helper, "find_owned_full_warp_relay", return_value=None), \
                mock.patch.object(helper, "prepare_classifier_auxiliary_cleanup", return_value=([], [])), \
                mock.patch.object(helper, "validate_route_network_state", return_value=False) as preflight, \
                mock.patch.object(helper, "tunnel_link_index", return_value=42), \
                mock.patch.object(helper, "write_state", side_effect=lambda state, **_: writes.append(copy.deepcopy(state))), \
                mock.patch.object(helper, "add_route_operation"), \
                mock.patch.object(helper, "warp_dns_backend", return_value="resolved"):
            helper.start_routes(lease, 1000, plan)
        self.assertFalse(preflight.call_args.kwargs["early_capture"])
        self.assertTrue(preflight.call_args.kwargs["reject_foreign_lookups"])
        self.assertEqual("active", writes[-1]["phase"])
        self.assertNotIn("earlyLocalCapture", writes[-1])
        self.assertTrue(any(op["kind"] == "bypass_rule" for op in writes[-1]["applied"]))


    def test_route_journal_adds_early_guard_only_when_preflight_requires_it(self):
        request = policy_request(False)
        request.update(bypassLan=False, tunnelRoutes=["0.0.0.0/1", "128.0.0.0/1"])
        request.pop("policyFakeIpV6")
        plan = helper.validate_routes_request(request)
        lease = "12345678-1234-4234-8234-123456789abc"
        for needed in (False, True):
            writes = []
            with self.subTest(needed=needed), mock.patch.object(helper.os.path, "lexists", return_value=False), \
                    mock.patch.object(helper, "ensure_no_route_lease"), \
                    mock.patch.object(helper, "find_active_singbox_tun_lease", return_value={"uuid": lease}), \
                    mock.patch.object(helper, "ensure_singbox_tun_interface"), \
                    mock.patch.object(helper, "validate_policy_group_route_plan"), \
                    mock.patch.object(helper, "ensure_tun_interface"), \
                    mock.patch.object(helper, "validate_bridge_route_tables_available"), \
                    mock.patch.object(helper, "find_owned_full_warp_relay", return_value=None), \
                    mock.patch.object(helper, "prepare_classifier_auxiliary_cleanup", return_value=([], [])), \
                    mock.patch.object(helper, "apply_bound_egress", return_value="a" * 64) as packet_guard, \
                    mock.patch.object(helper, "validate_route_network_state", return_value=needed), \
                    mock.patch.object(helper, "tunnel_link_index", return_value=42), \
                    mock.patch.object(helper, "write_state", side_effect=lambda state, **_: writes.append(copy.deepcopy(state))), \
                    mock.patch.object(helper, "add_route_operation"), \
                    mock.patch.object(helper, "warp_dns_backend", return_value="resolved"):
                helper.start_routes(lease, 1000, plan)
            self.assertEqual(needed, packet_guard.called)
            self.assertEqual("a" * 64 if needed else None, writes[-1].get("boundGuardFingerprint"))
            self.assertEqual(needed, writes[-1].get("earlyLocalCapture", False))
            self.assertEqual(needed, any(op["kind"] == "early_capture" for op in writes[-1]["applied"]))

    def test_foreign_priority_before_needed_capture_fails_closed(self):
        low = {"priority": 1, "src": "all", "nop": None}
        routed = {"priority": 5270, "src": "all", "table": 52}
        def query(arguments, **_kwargs):
            if "rule" in arguments and "-4" in arguments:
                return [low, routed]
            if arguments[-2:] == ["table", "52"]:
                return [{"dst": "100.64.0.0/10", "dev": "tailscale0"}]
            return []
        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=query), \
                mock.patch.object(helper, "describe_conflicting_tunnel", return_value=None), \
                mock.patch.object(helper, "describe_fakeip_address_conflict", return_value=None), \
                mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None):
            with self.assertRaisesRegex(helper.HelperError, "local route guard"):
                helper.validate_route_network_state("ozero-sbox", early_capture=True)

    def test_bound_guard_filters_local_private_output_and_preserves_only_declared_exceptions(self):
        plan = {"interfaceName": "ozero-sbox", "bridgeRouteTables": [], "tunnelRoutes": ["0.0.0.0/1"],
                "bypassRoutes": ["100.64.0.5/32", "fd00::5/128"], "dnsServers": []}
        rules = helper.bound_egress_ruleset(plan, ["ozero-fptn"])
        self.assertIn("type filter hook output", rules)
        self.assertNotIn("hook forward", rules)
        self.assertIn('meta oifname "ozero-sbox" return', rules)
        self.assertIn('meta oifname "ozero-fptn" return', rules)
        self.assertIn(f"meta mark {{ {helper.FWMARK}, {helper.TGWSS_FWMARK} }} return", rules)
        self.assertIn("100.64.0.0/10 } drop", rules)
        self.assertLess(rules.index("100.64.0.5/32 return"), rules.index("100.64.0.0/10"))
        self.assertNotIn("fd00::5", rules)
        with self.assertRaises(helper.HelperError):
            helper.bound_egress_ruleset(plan, ['lan0" accept'])

    def test_bound_guard_requires_active_native_parents_and_exact_owner(self):
        tunnel = {"parentUuids": ["parent"]}
        original = {"mode": "fptn-tun", "phase": "active", "uid": 1000, "interfaceName": "ozero-fptn"}
        with mock.patch.object(helper, "read_state", return_value=original):
            self.assertEqual(["ozero-fptn"], helper.bound_egress_parents(tunnel, 1000))
        for parent in (None, dict(original, uid=2), dict(original, phase="starting"),
                       dict(original, mode="hev"), dict(original, nativeIdentityRequired=True)):
            with self.subTest(parent=parent), mock.patch.object(helper, "read_state", return_value=parent), \
                    self.assertRaises(helper.HelperError):
                helper.bound_egress_parents(tunnel, 1000)

    def test_bound_guard_journal_requires_complete_fingerprint_only_for_installed_guard(self):
        op = [{"kind": "bound_egress"}]
        key = "boundGuardFingerprint"
        self.assertEqual({}, helper.bound_guard_journal({"phase": "starting"}, True, op))
        self.assertEqual({}, helper.bound_guard_journal({"phase": "active"}, False, []))
        with self.assertRaises(helper.HelperError):
            helper.bound_guard_journal({"phase": "active"}, True, op)
        for digest, active, applied in (("a" * 64, False, op), ("a" * 64, True, []), (4, True, op), ("g" * 64, True, op)):
            with self.subTest(digest=digest, active=active, applied=applied), self.assertRaises(helper.HelperError):
                helper.bound_guard_journal({key: digest}, active, applied)

    def test_foreign_or_mutated_bound_table_is_never_deleted(self):
        owner = "12345678-1234-4234-8234-123456789abc"
        marker = "ozero_" + owner.replace("-", "")
        table = helper.NFT_BOUND_TABLE
        plan = {"interfaceName": "ozero-sbox", "bridgeRouteTables": [], "tunnelRoutes": [],
                "bypassRoutes": [], "dnsServers": []}
        state = {"uuid": owner, "earlyLocalCapture": True}
        entries = [{"table": {"name": table, "handle": 42, "family": "inet"}},
                   {"chain": {"name": marker, "table": table, "family": "inet"}}]
        commands = []

        def nft(args, **opts):
            commands.append(args)
            if args == ["-f", "-"]:
                self.assertIn(f"create table inet {table}", opts["input_text"])
                self.assertIn(f"add chain inet {table} {marker}", opts["input_text"])
            return mock.Mock(returncode=0, stdout=json.dumps({"nftables": entries}).encode())

        with mock.patch.object(helper.os.path, "lexists", return_value=True), mock.patch.object(helper, "run_nft", nft):
            state["boundGuardFingerprint"] = helper.apply_bound_egress(plan, owner)
            helper.require_bound_egress({})
            helper.require_bound_egress(state)
            for name in ("foreign", marker):
                entries[1]["chain"]["name"] = name
                entries.append({"rule": {"handle": 39}})
                with self.assertRaises(helper.HelperError):
                    helper.require_bound_egress(state)
                with self.assertRaises(helper.HelperError):
                    helper.remove_bound_egress(state)
                self.assertIn("boundGuardFingerprint", state)
                entries.pop()
            self.assertFalse(any(cmd[0] == "delete" for cmd in commands))
            helper.remove_bound_egress(state)
            self.assertEqual(["delete", "table", "inet", "handle", "42"], commands[-1])
            self.assertNotIn("boundGuardFingerprint", state)

    def test_warp_packet_guard_is_journalled_before_activation_and_removed_in_reverse_order(self):
        plan = {"interfaceName": "ozero1", "bridgeRouteTables": [], "tunnelRoutes": ["0.0.0.0/1"],
                "bypassRoutes": [], "dnsServers": []}
        state = {"earlyLocalCapture": True, "uuid": "12345678-1234-4234-8234-123456789abc",
                 "phase": "starting", "applied": [], "plan": plan}
        actions = []
        writes = []
        with mock.patch.object(helper, "add_route_operation", side_effect=lambda op, *_: actions.append(op["kind"])), \
                mock.patch.object(helper, "remove_route_operation", side_effect=lambda op, *_: actions.append(op["kind"])), \
                mock.patch.object(helper, "write_state", side_effect=lambda row: writes.append(copy.deepcopy(row))), \
                mock.patch.object(helper, "apply_bound_egress", return_value="b" * 64), \
                mock.patch.object(helper, "remove_owned_nft_table") as remove:
            helper.apply_warp_routes(state, plan)
            first = next(row for row in writes if row["applied"][-1]["kind"] == "bound_egress")
            self.assertNotIn("boundGuardFingerprint", first)
            self.assertEqual("b" * 64, state["boundGuardFingerprint"])
            helper.rollback_warp_routes(state)
            remove.assert_called_once_with(helper.bound_egress_handle, state["uuid"], "b" * 64)
            self.assertEqual([], state["applied"])
            self.assertEqual(actions, actions[::-1])
            self.assertNotIn("boundGuardFingerprint", state)



if __name__ == "__main__":
    unittest.main()
