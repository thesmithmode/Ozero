"""Pinned sing-tun auxiliary table ownership; every host operation is mocked."""
import contextlib
import json
import threading
import unittest
from unittest import mock

from test_singbox_run_mode import CLASSIFIER_ID, POLICY_ID, helper, run_request, socks_config


def policy_state():
    return {
        "version": helper.STATE_VERSION, "uuid": POLICY_ID, "uid": 1000,
        "mode": "singbox-tun", "phase": "active", "interfaceName": helper.POLICY_TUN_INTERFACE,
        "addresses": helper.POLICY_TUN_ADDRESSES, "mtu": helper.POLICY_TUN_MTU, "parentUuid": None,
        "classifierUuid": CLASSIFIER_ID,
        "classifierAuxiliary": {"table": helper.CLASSIFIER_IPV6_ROUTE_TABLE, "linkIndex": 8},
    }


def owned_rule(priority=10000):
    return {
        "priority": priority, "src": "all", "oif": "ozero-sbox", "table": str(helper.CLASSIFIER_IPV6_ROUTE_TABLE),
    }


def owned_route():
    return {"dst": "default", "gateway": "fd89::2", "dev": "ozero-sbox", "metric": 1024, "pref": "medium"}


class ClassifierAuxiliaryRouteTest(unittest.TestCase):
    def test_journal_only_admits_fixed_table_and_exact_link_identity_for_ipv6_classifier(self):
        state = policy_state()
        self.assertEqual(state, helper.validate_singbox_tun_state(state, POLICY_ID))
        for auxiliary in (
            None, {"table": 20280, "linkIndex": 8}, {"table": 20282, "linkIndex": True},
            {"table": 20282, "linkIndex": 0}, {"table": 20282, "linkIndex": 8, "unexpected": 1},
        ):
            with self.subTest(auxiliary=auxiliary), self.assertRaises(helper.HelperError):
                helper.validate_singbox_tun_state(dict(state, classifierAuxiliary=auxiliary), POLICY_ID)
        for fields in ({"classifierUuid": None}, {"addresses": helper.POLICY_TUN_IPV4_ADDRESSES}):
            with self.assertRaises(helper.HelperError):
                helper.validate_singbox_tun_state(dict(state, **fields), POLICY_ID)
        legacy = dict(state)
        del legacy["classifierAuxiliary"]
        self.assertEqual(legacy, helper.validate_singbox_tun_state(legacy, POLICY_ID))

    def test_classifier_claim_preflights_both_families_and_journals_before_native_launch(self):
        fake = policy_state()
        del fake["classifierUuid"]
        del fake["classifierAuxiliary"]
        raw = socks_config()
        original = helper.validate_singbox_run_request(run_request(raw))
        process = mock.Mock(pid=4321)
        events = []
        def persist(state):
            events.append(("journal", state["classifierAuxiliary"]))
        def start(uid, gid, config, **kwargs):
            self.assertEqual(20282, json.loads(config)["inbounds"][0]["iproute2_table_index"])
            events.append(("launch",))
            return process, 77
        with mock.patch.object(helper, "validate_installation"), \
                mock.patch.object(helper, "lease_lock", side_effect=contextlib.nullcontext), \
                mock.patch.object(helper, "validate_singbox_run_leases", return_value=fake), \
                mock.patch.object(helper, "classifier_auxiliary_state", return_value=([], [])) as inventory, \
                mock.patch.object(helper.socket, "if_nametoindex", return_value=8), \
                mock.patch.object(helper, "classifier_auxiliary_link_live", return_value=True), \
                mock.patch.object(helper, "write_state", side_effect=persist), \
                mock.patch.object(helper, "start_singbox_process", side_effect=start), \
                mock.patch.object(helper, "wait_for_singbox_process_privileges", return_value=True), \
                mock.patch.object(helper, "monitor_managed_process", return_value=None):
            helper.start_singbox_run_lease(CLASSIFIER_ID, 1000, 1000, original, threading.Event())
        self.assertEqual([mock.call(4), mock.call(6)], inventory.call_args_list)
        self.assertEqual([("journal", {"table": 20282, "linkIndex": 8}), ("launch",)], events)
        self.assertNotIn("iproute2_table_index", json.loads(original["config"])["inbounds"][0])
        raw["inbounds"][0]["iproute2_table_index"] = 20282
        with self.assertRaises(helper.HelperError):
            helper.validate_singbox_run_request(run_request(raw))

    def test_classifier_cannot_enable_unjournaled_ipv6_on_an_ipv4_only_or_replaced_tun(self):
        state = dict(policy_state(), addresses=helper.POLICY_TUN_IPV4_ADDRESSES)
        with mock.patch.object(helper, "find_active_singbox_tun_lease", return_value=state), \
                mock.patch.object(helper, "ensure_singbox_tun_interface") as ensure:
            with self.assertRaisesRegex(helper.HelperError, "addresses do not match"):
                helper.validate_singbox_run_leases(1000, None, helper.POLICY_TUN_ADDRESSES)
            ensure.assert_not_called()
            self.assertIs(state, helper.validate_singbox_run_leases(1000, None, helper.POLICY_TUN_IPV4_ADDRESSES))
            ensure.assert_called_once_with(state, state)
        state = policy_state()
        del state["classifierUuid"]
        del state["classifierAuxiliary"]
        with mock.patch.object(helper, "require_classifier_auxiliary_empty"), \
                mock.patch.object(helper.socket, "if_nametoindex", return_value=8), \
                mock.patch.object(helper, "classifier_auxiliary_link_live", return_value=False), \
                mock.patch.object(helper, "write_state") as write, \
                self.assertRaisesRegex(helper.HelperError, "link is unavailable"):
            helper.claim_singbox_classifier(state, CLASSIFIER_ID)
        write.assert_not_called()

    def test_foreign_rule_even_after_tunnel_guard_or_route_blocks_initial_claim_without_writes(self):
        state = policy_state()
        del state["classifierUuid"]
        del state["classifierAuxiliary"]
        for foreign in (([], [owned_rule(32765)]), ([owned_route()], [])):
            with mock.patch.object(helper, "classifier_auxiliary_state", side_effect=[([], []), foreign]), \
                    mock.patch.object(helper, "write_state") as write, \
                    self.assertRaisesRegex(helper.HelperError, "already in use"):
                helper.claim_singbox_classifier(state, CLASSIFIER_ID)
            write.assert_not_called()

    def test_retained_owned_addresses_allow_loss_not_replacement_and_never_mutate_network(self):
        state = policy_state()
        v4 = {"local": "10.89.0.1", "prefixlen": 30, "scope": "global"}
        v6 = {"local": "fd89::1", "prefixlen": 126, "scope": "global"}
        local = {"local": "fe80::1234", "prefixlen": 64, "scope": "link"}
        for addresses, missing in (([v4, v6, local], set()), ([v4, dict(v6, tentative=True)], {
            helper.ipaddress.ip_interface("fd89::1/126"),
        }), ([local], {
            helper.ipaddress.ip_interface("10.89.0.1/30"), helper.ipaddress.ip_interface("fd89::1/126"),
        })):
            with mock.patch.object(helper, "query_ip_json", return_value=[
                {"ifname": "ozero-sbox", "addr_info": addresses}, {"ifname": "foreign0", "addr_info": []},
            ]), mock.patch.object(helper, "run_ip") as mutate:
                self.assertEqual(missing, helper.classifier_missing_addresses(state))
            mutate.assert_not_called()
        # A still-present tentative address must delay READY, not authorize
        # repair of supposedly kernel-removed routes.
        with mock.patch.object(helper, "query_ip_json", return_value=[
            {"ifname": "ozero-sbox", "addr_info": [v4, dict(v6, tentative=True)]},
        ]):
            self.assertEqual(set(), helper.classifier_missing_addresses(state, require_ready=False))
        invalid = (
            ([dict(v4, prefixlen=24)], []),
            ([dict(v4, address="10.89.0.2")], []),
            ([dict(v4, scope="host")], []),
            ([dict(v6, dadfailed=True)], []),
            ([v4, v4], []),
            ([{"local": "192.0.2.10", "prefixlen": 24, "scope": "global"}], []),
            ([v6], [v4]),
        )
        for own, foreign in invalid:
            with self.subTest(own=own, foreign=foreign), mock.patch.object(helper, "query_ip_json", return_value=[
                {"ifname": "ozero-sbox", "addr_info": own}, {"ifname": "foreign0", "addr_info": foreign},
            ]), mock.patch.object(helper, "run_ip") as mutate, self.assertRaises(helper.HelperError):
                helper.classifier_missing_addresses(state)
            mutate.assert_not_called()

    def test_ready_waits_for_both_owned_auxiliary_resources_and_respects_cancellation(self):
        state = policy_state()
        process = mock.Mock(pid=4321)
        process.poll.return_value = None
        rule = owned_rule(9998)
        cancel = threading.Event()
        with mock.patch.object(helper, "verify_tunnel_process_privileges", return_value=True), \
                mock.patch.object(helper, "classifier_missing_addresses", return_value=set()), \
                mock.patch.object(helper, "classifier_auxiliary_link_live", return_value=True), \
                mock.patch.object(helper, "classifier_auxiliary_state", side_effect=[
                    ([], []), ([], []),  # native process has opened the TUN
                    ([], []), ([owned_route()], []),  # route inserted, rule still missing
                    ([], []), ([owned_route()], [rule]),
                ]), mock.patch.object(helper.time, "sleep") as sleep:
            self.assertTrue(helper.wait_for_singbox_process_privileges(process, 77, 1000, 1000, cancel, state))
        self.assertEqual(2, sleep.call_count)
        with mock.patch.object(helper, "verify_tunnel_process_privileges", return_value=True), \
                mock.patch.object(helper, "classifier_missing_addresses", return_value=set()), \
                mock.patch.object(helper, "classifier_auxiliary_link_live", return_value=True), \
                mock.patch.object(helper, "classifier_auxiliary_state", return_value=([], [])), \
                mock.patch.object(helper.time, "sleep", side_effect=lambda _: cancel.set()):
            self.assertFalse(helper.wait_for_singbox_process_privileges(process, 77, 1000, 1000, cancel, state))
        with mock.patch.object(helper, "verify_tunnel_process_privileges", return_value=True), \
                mock.patch.object(helper, "classifier_missing_addresses", return_value=set()), \
                mock.patch.object(helper, "classifier_auxiliary_link_live", return_value=True), \
                mock.patch.object(helper, "classifier_auxiliary_state", side_effect=[
                    ([], []), ([dict(owned_route(), dev="foreign0")], [rule]),
                ]), self.assertRaisesRegex(helper.HelperError, "unowned route"):
            helper.wait_for_singbox_process_privileges(process, 77, 1000, 1000, threading.Event(), state)

    def test_stale_aux_rule_and_exact_gateway_are_only_resources_retired(self):
        state = policy_state()
        for priority in (2, 8999, 9998, 9999, 10000, 32765):
            rule = owned_rule(priority)
            with mock.patch.object(helper, "classifier_auxiliary_link_live", return_value=True), \
                    mock.patch.object(helper, "classifier_auxiliary_state", side_effect=[([], []), ([owned_route()], [rule])]):
                rules, commands = helper.prepare_classifier_auxiliary_cleanup(state)
            self.assertEqual([rule], rules)
            self.assertEqual([
                ["-6", "rule", "del", "priority", str(priority), "oif", "ozero-sbox", "lookup", "20282"],
                ["-6", "route", "del", "table", "20282", "default", "via", "fd89::2",
                 "dev", "ozero-sbox", "metric", "1024"],
            ], commands)
            with mock.patch.object(helper, "run_ip") as ip, \
                    mock.patch.object(helper, "require_classifier_auxiliary_empty") as empty:
                helper.retire_classifier_auxiliary_routes(state, commands)
            self.assertEqual([mock.call(command, allow_missing=True) for command in commands], ip.call_args_list)
            empty.assert_called_once()

        detached = dict(owned_rule(32765), oif_detached=None)
        with mock.patch.object(helper, "classifier_auxiliary_link_live", return_value=False), \
                mock.patch.object(helper, "classifier_auxiliary_state", side_effect=[([], []), ([], [detached])]):
            self.assertEqual([detached], helper.prepare_classifier_auxiliary_cleanup(state)[0])

    def test_unknown_resources_fail_closed_without_deleting_any_rule_or_route(self):
        state = policy_state()
        invalid = [
            (([], [owned_rule()]), ([], [])),
            (([], []), ([dict(owned_route(), gateway="fd89::3")], [owned_rule()])),
            (([], []), ([dict(owned_route(), dev="foreign0")], [owned_rule()])),
            (([], []), ([dict(owned_route(), src="fd89::1")], [owned_rule()])),
            (([], []), ([owned_route(), owned_route()], [owned_rule()])),
            (([], []), ([owned_route()], [dict(owned_rule(), fwmark="0x1b6")])),
            (([], []), ([owned_route()], [dict(owned_rule(), oif="foreign0")])),
            (([], []), ([owned_route()], [owned_rule(1)])),
            (([], []), ([owned_route()], [owned_rule(0x100000000)])),
            (([], []), ([owned_route()], [owned_rule(), owned_rule(32765)])),
        ]
        for v4, v6 in invalid:
            with self.subTest(v4=v4, v6=v6), \
                    mock.patch.object(helper, "classifier_auxiliary_link_live", return_value=True), \
                    mock.patch.object(helper, "classifier_auxiliary_state", side_effect=[v4, v6]), \
                    mock.patch.object(helper, "run_ip") as ip, self.assertRaises(helper.HelperError):
                helper.retire_classifier_auxiliary_routes(state)
            ip.assert_not_called()
        for index, alias in ((9, "Ozero sing-box " + POLICY_ID), (8, "foreign")):
            with mock.patch.object(helper.socket, "if_nametoindex", return_value=index), \
                    mock.patch.object(helper, "query_ip_json", return_value=[
                        {"ifindex": index, "ifalias": alias, "linkinfo": {"info_kind": "tun"}},
                    ]), self.assertRaisesRegex(helper.HelperError, "link identity changed"):
                helper.classifier_auxiliary_link_live(state, state["classifierAuxiliary"])

    def test_graceful_address_loss_repairs_only_missing_journaled_routes_under_complete_guard(self):
        state = policy_state()
        operation = {"kind": "tunnel_route", "family": 4, "value": "0.0.0.0/1"}
        ipv6 = {"kind": "tunnel_route", "family": 6, "value": "::/1"}
        route = {
            "plan": {"interfaceName": "ozero-sbox"}, "linkIndex": 8, "applied": [operation, ipv6],
        }
        guard = {"type": "unreachable", "dst": "default", "metric": helper.ROUTE_GUARD_METRIC}
        tunnel = {"dst": "0.0.0.0/1", "dev": "ozero-sbox"}
        expected_command = ["-4", "route", "add", "table", str(helper.ROUTE_TABLE), "0.0.0.0/1", "dev", "ozero-sbox"]
        def rules():
            return [
                {"priority": 0, "src": "all", "table": "local"},
                {"priority": helper.MARK_PRIORITY, "src": "all", "fwmark": hex(helper.FWMARK), "table": "main"},
                {"priority": helper.TUNNEL_PRIORITY, "src": "all", "table": str(helper.ROUTE_TABLE)},
                {"priority": 32766, "src": "all", "table": "main"},
            ]
        for scenario in ("repair", "missing-guard", "foreign-route", "foreign-rule", "no-address-loss", "v6-route-loss", "add-fails"):
            with self.subTest(scenario=scenario):
                v4_routes = [guard] if scenario != "missing-guard" else []
                v6_routes = [dict(guard, dev="lo"), {"dst": "::/1", "dev": "ozero-sbox"}]
                v4_rules = rules()
                if scenario == "foreign-route":
                    v4_routes.append({"dst": "203.0.113.0/24", "dev": "foreign0"})
                if scenario == "foreign-rule":
                    v4_rules.append({"priority": 100, "src": "all", "table": "main"})
                if scenario == "v6-route-loss":
                    v6_routes.pop()
                missing = {helper.ipaddress.ip_interface("10.89.0.1/30")} if scenario != "no-address-loss" else set()
                added = []
                def query(arguments, **kwargs):
                    family = 4 if "-4" in arguments else 6
                    if "rule" in arguments:
                        return v4_rules if family == 4 else rules()
                    self.assertIn(str(helper.ROUTE_TABLE), arguments)
                    return v4_routes if family == 4 else v6_routes
                def add(command, **kwargs):
                    self.assertEqual(expected_command, command)
                    self.assertIn(guard, v4_routes)
                    added.append(command)
                    if scenario == "add-fails":
                        raise helper.HelperError("simulated route insertion failure")
                    v4_routes.append(tunnel)
                with mock.patch.object(helper, "find_policy_route_guard", return_value=route), \
                        mock.patch.object(helper, "tunnel_link_matches", return_value=True), \
                        mock.patch.object(helper, "ensure_singbox_tun_interface", return_value=missing), \
                        mock.patch.object(helper, "require_retained_dns_guard") as dns, \
                        mock.patch.object(helper, "find_owned_full_warp_relay", return_value=None), \
                        mock.patch.object(helper, "prepare_classifier_auxiliary_cleanup", return_value=([], [])), \
                        mock.patch.object(helper, "query_ip_json", side_effect=query), \
                        mock.patch.object(helper, "run_ip", side_effect=add):
                    self.check_address_loss_scenario(scenario, state, expected_command, added, guard, tunnel, v4_routes, dns)

    def check_address_loss_scenario(self, scenario, state, expected_command, added, guard, tunnel, v4_routes, dns):
        if scenario == "repair":
            helper.require_retained_classifier_guard(state, 1000)
            self.assertEqual([expected_command], added)
            self.assertEqual([guard, tunnel], v4_routes)
            self.assertEqual(2, dns.call_count)
        else:
            with self.assertRaises(helper.HelperError):
                helper.require_retained_classifier_guard(state, 1000)
            self.assertEqual([expected_command] if scenario == "add-fails" else [], added)
            if scenario == "add-fails":
                self.assertEqual([guard], v4_routes)

    def test_guard_allows_only_the_journaled_oif_rule_before_retirement_then_rechecks(self):
        state = policy_state()
        route = {"plan": {"interfaceName": "ozero-sbox"}, "linkIndex": 8, "applied": []}
        aux = owned_rule()
        commands = [["-6", "rule", "del", "priority", "10000", "oif", "ozero-sbox", "lookup", "20282"]]
        events = []
        def verify(family, applied, relay, **kwargs):
            events.append(("guard", family, kwargs.get("bridge_rules", [])))
        def retire(*_):
            events.append(("retire",))
        with mock.patch.object(helper, "find_policy_route_guard", return_value=route), \
                mock.patch.object(helper, "tunnel_link_matches", return_value=True), \
                mock.patch.object(helper, "ensure_singbox_tun_interface"), \
                mock.patch.object(helper, "require_retained_dns_guard"), \
                mock.patch.object(helper, "find_owned_full_warp_relay", return_value=None), \
                mock.patch.object(helper, "prepare_classifier_auxiliary_cleanup", return_value=([aux], commands)), \
                mock.patch.object(helper, "require_retained_guard_family", side_effect=verify), \
                mock.patch.object(helper, "retire_classifier_auxiliary_routes", side_effect=retire):
            helper.require_retained_classifier_guard(state, 1000)
        self.assertEqual([
            ("guard", 4, []), ("guard", 6, [aux]), ("retire",), ("guard", 4, []), ("guard", 6, []),
        ], events)

    def test_initial_policy_preflight_admits_exact_already_owned_oif_only_without_ignoring_foreign_rules(self):
        owned = owned_rule()
        standard = [{"priority": 0, "src": "all", "table": "255"}]
        def inspect(arguments, **_):
            if "rule" in arguments:
                self.assertEqual("-N" in arguments, "-6" in arguments)
                return standard + ([owned] if "-6" in arguments else [])
            return []
        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=inspect), \
                mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None), \
                mock.patch.object(helper, "describe_main_route_conflict", return_value=None), \
                mock.patch.object(helper, "describe_fakeip_address_conflict", return_value=None):
            helper.validate_route_network_state("ozero-sbox", owned_classifier_auxiliary=[owned])
        for changed in (dict(owned, oif="foreign0"), dict(owned, src="2001:db8::/32")):
            with mock.patch.object(helper.os.path, "exists", return_value=True), \
                    mock.patch.object(helper, "query_ip_json", side_effect=lambda args, **kw:
                                      standard + ([changed] if "-6" in args else []) if "rule" in args else []), \
                    mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None), \
                    mock.patch.object(helper, "describe_main_route_conflict", return_value=None), \
                    mock.patch.object(helper, "describe_fakeip_address_conflict", return_value=None), \
                    self.assertRaises(helper.HelperError):
                helper.validate_route_network_state("ozero-sbox", owned_classifier_auxiliary=[owned])

    def test_stop_refuses_to_remove_the_guard_if_auxiliary_ownership_cleanup_fails(self):
        state = policy_state()
        with mock.patch.object(helper, "lease_lock", side_effect=contextlib.nullcontext), \
                mock.patch.object(helper, "read_state", return_value=state), \
                mock.patch.object(helper, "retire_classifier_auxiliary_routes", side_effect=helper.HelperError("foreign")), \
                mock.patch.object(helper, "stop_owned_lease") as stop, self.assertRaisesRegex(helper.HelperError, "foreign"):
            helper.cleanup_singbox_policy_tun(POLICY_ID, 1000, CLASSIFIER_ID)
        stop.assert_not_called()
