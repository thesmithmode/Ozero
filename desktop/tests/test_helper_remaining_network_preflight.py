import contextlib
import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_network_preflight", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperTgwssRoutePreflightTest(unittest.TestCase):
    def inspect(self, routes=None, rules=None, active=True):
        with mock.patch.object(helper, "active_interface", return_value=active), \
                mock.patch.object(helper, "query_ip_json", side_effect=[routes, rules]) as query, \
                mock.patch.object(helper, "validate_tgwss_local_routes") as validate_local:
            result = None
            failure = None
            try:
                result = helper.validate_tgwss_route_network_state("ozero-warp0")
            except helper.HelperError as error:
                failure = error
        return result, failure, query, validate_local

    def test_route_table_and_rule_observation_fail_closed(self):
        _, failure, query, _ = self.inspect(active=False)
        self.assertIn("interface is unavailable", str(failure))
        query.assert_not_called()

        for routes in (None, "invalid", [{"dst": "default"}]):
            with self.subTest(routes=routes):
                _, failure, _, _ = self.inspect(routes=routes, rules=[])
                self.assertIn("route table is already in use", str(failure))

        _, failure, _, _ = self.inspect(routes=[], rules=None)
        self.assertIn("rules could not be inspected", str(failure))

    def test_rule_schema_priority_and_guard_conflicts(self):
        invalid_rules = (
            [None],
            [{"priority": "bad"}],
            [{"priority": helper.TGWSS_MARK_PRIORITY}],
            [{"priority": 10, "flags": "not-a-list"}],
            [{"priority": 10, "not": 1}],
            [{"priority": 10, "not": None}],
            [{"priority": 10, "not": True}],
            [{"priority": 10, "flags": ["not"]}],
        )
        for rules in invalid_rules:
            with self.subTest(rules=rules):
                _, failure, _, _ = self.inspect(routes=[], rules=rules)
                self.assertIsNotNone(failure)

        later_rule = [{"priority": helper.TGWSS_MARK_PRIORITY + 1, "table": "main"}]
        _, failure, _, _ = self.inspect(routes=[], rules=later_rule)
        self.assertIsNone(failure)

        marked = [{"priority": 100, "fwmark": "0x1/0xffffffff"}]
        with mock.patch.object(helper, "rule_matches_tgwss_mark", return_value=False):
            _, failure, _, _ = self.inspect(routes=[], rules=marked)
        self.assertIsNone(failure)

        with mock.patch.object(helper, "rule_matches_tgwss_mark", return_value=True):
            _, failure, _, _ = self.inspect(routes=[], rules=marked)
        self.assertIn("bypass the Telegram WARP route guard", str(failure))

    def test_local_rule_is_checked_before_accepting_and_unknown_early_rule_conflicts(self):
        local = [{"priority": 0, "src": "all", "table": "local"}]
        _, failure, _, validate_local = self.inspect(routes=[], rules=local)
        self.assertIsNone(failure)
        validate_local.assert_called_once_with()

        unmarked = [{"priority": 1000, "table": "main"}]
        _, failure, _, _ = self.inspect(routes=[], rules=unmarked)
        self.assertIn("earlier unmarked rule", str(failure))


class HelperStartPayloadDispatchTest(unittest.TestCase):
    def test_dispatches_all_known_modes_through_their_validator(self):
        modes = {
            "routes": "validate_routes_request",
            "warp": "validate_warp_request",
            "hev": "parse_hev_request",
            "byedpi": "parse_bydpi_request",
            "fptn-tun": "validate_fptn_tun_request",
            "urnetwork-tun": "validate_urnetwork_tun_request",
            "singbox-tun": "validate_singbox_tun_request",
            "singbox-run": "validate_singbox_run_request",
        }
        for mode, validator in modes.items():
            with self.subTest(mode=mode), mock.patch.object(
                helper, validator, return_value={"validated": mode},
            ) as validate:
                self.assertEqual({"validated": mode}, helper.validate_session_start_payload({"mode": mode}, 1000))
                validate.assert_called_once()

        for mode in ("tgwss-underlay", "tgwss-warp-egress"):
            with self.subTest(mode=mode), mock.patch.object(
                helper, "validate_tgwss_underlay_request", return_value={"mode": mode},
            ) as validate:
                self.assertEqual({"mode": mode}, helper.validate_session_start_payload({"mode": mode}, 1000))
                validate.assert_called_once_with({"mode": mode}, 1000)

        with mock.patch.object(helper, "validate_tgwss_underlay_request", return_value={"mode": "tgwss-underlay"}), \
                self.assertRaisesRegex(helper.HelperError, "does not match"):
            helper.validate_session_start_payload({"mode": "tgwss-warp-egress"}, 1000)
        with self.assertRaisesRegex(helper.HelperError, "mode is unsupported"):
            helper.validate_session_start_payload({"mode": "unsupported"}, 1000)


class HelperTunRequestValidationTest(unittest.TestCase):
    def test_urnetwork_tun_request_canonicalizes_and_rejects_bad_fields(self):
        request = {
            "version": helper.PLAN_VERSION, "mode": "urnetwork-tun", "interfaceName": "ozero-urnet",
            "addresses": ["100.64.0.2/32"], "mtu": 1400,
        }
        self.assertEqual(request, helper.validate_urnetwork_tun_request(request))
        invalid = (
            None,
            {**request, "extra": True},
            dict(request, version=True),
            dict(request, mode="wrong"),
            dict(request, interfaceName="eth0"),
            dict(request, mtu=True),
            dict(request, addresses=["100.64.0.2/32", "100.64.0.2/32"]),
        )
        for value in invalid:
            with self.subTest(value=value), self.assertRaises(helper.HelperError):
                helper.validate_urnetwork_tun_request(value)

    def test_singbox_tun_request_checks_fixed_addresses_and_optional_parent(self):
        request = {
            "version": helper.PLAN_VERSION, "mode": "singbox-tun",
            "interfaceName": helper.POLICY_TUN_INTERFACE, "addresses": helper.POLICY_TUN_IPV4_ADDRESSES,
            "mtu": helper.POLICY_TUN_MTU,
        }
        self.assertIsNone(helper.validate_singbox_tun_request(request)["parentLeaseId"])
        parent = "87654321-4321-4321-4321-cba987654321"
        self.assertEqual(parent, helper.validate_singbox_tun_request(dict(request, parentLeaseId=parent))["parentLeaseId"])
        invalid = (
            None,
            {**request, "extra": True},
            dict(request, version=True),
            dict(request, interfaceName="ozero-other"),
            dict(request, mtu=1400),
            dict(request, addresses=["not-an-address"]),
            dict(request, addresses=[*helper.POLICY_TUN_IPV4_ADDRESSES, *helper.POLICY_TUN_IPV4_ADDRESSES]),
            dict(request, parentLeaseId="bad-uuid"),
        )
        for value in invalid:
            with self.subTest(value=value), self.assertRaises(helper.HelperError):
                helper.validate_singbox_tun_request(value)


class HelperTgwssLocalRouteValidationTest(unittest.TestCase):
    def test_local_routes_fail_closed_and_protect_target_addresses(self):
        with mock.patch.object(helper, "query_ip_json", return_value=None), \
                self.assertRaisesRegex(helper.HelperError, "could not be inspected"):
            helper.validate_tgwss_local_routes()
        for routes in ([None], [{"type": "local"}], [{"dst": "not-a-route"}]):
            with self.subTest(routes=routes), mock.patch.object(helper, "query_ip_json", return_value=routes), \
                    self.assertRaisesRegex(helper.HelperError, "could not be inspected"):
                helper.validate_tgwss_local_routes()

        target = next(iter(helper.TGWSS_SOCKS_IPS))
        with mock.patch.object(helper, "query_ip_json", return_value=[{"type": "local", "dst": target + "/32"}]), \
                self.assertRaisesRegex(helper.HelperError, "overlaps a Telegram WARP target"):
            helper.validate_tgwss_local_routes()
        with mock.patch.object(helper, "query_ip_json", return_value=[{"type": "unicast", "dst": "10.0.0.0/8"}]):
            helper.validate_tgwss_local_routes()


class HelperRouteLeaseGuardTest(unittest.TestCase):
    def test_existing_non_route_leases_do_not_block_route_guard(self):
        for state in (None, {"mode": "warp"}, {"mode": "hev"}):
            with self.subTest(state=state), mock.patch.object(helper, "lease_files", return_value=["lease"]), \
                    mock.patch.object(helper, "read_state", return_value=state):
                helper.ensure_no_route_lease()
        with mock.patch.object(helper, "lease_files", return_value=["routes"]), \
                mock.patch.object(helper, "read_state", return_value={"mode": "routes"}), \
                self.assertRaisesRegex(helper.HelperError, "route lease is already active"):
            helper.ensure_no_route_lease()

    def test_warp_cannot_join_a_classifier_after_its_routes_are_active(self):
        route_id = "11111111-1111-4111-8111-111111111111"
        parent_id = "22222222-2222-4222-8222-222222222222"
        policy_id = "33333333-3333-4333-8333-333333333333"
        group_id = "44444444-4444-4444-8444-444444444444"
        route = {"uuid": route_id, "mode": "routes", "uid": 1000,
                 "phase": "active", "tunnelUuid": policy_id}
        parent = {"uuid": parent_id, "mode": "fptn-tun", "uid": 1000,
                  "phase": "active", "policyGroupId": group_id}
        policy = {"uuid": policy_id, "mode": "singbox-tun", "uid": 1000,
                  "phase": "active", "parentUuids": [parent_id]}
        states = {route_id: route, policy_id: policy, parent_id: parent}
        with mock.patch.object(helper, "lease_files", return_value=list(states)), \
                mock.patch.object(helper, "read_state", side_effect=states.get), \
                mock.patch.object(helper, "native_parent_identity_current", return_value=True), \
                mock.patch.object(helper.os.path, "lexists", return_value=False), \
                mock.patch.object(helper, "write_state") as write_state:
            request = {"policyGroupId": group_id, "interfaceName": "ozero123456789",
                       "plan": {"egressOnly": True}}
            with self.assertRaisesRegex(helper.HelperError, "tunnel session is already active"):
                helper.start_warp_lease("55555555-5555-4555-8555-555555555555", 1000, 1000, request)
            write_state.assert_not_called()
            with self.assertRaisesRegex(helper.HelperError, "route lease is already active"):
                helper.ensure_no_route_lease()

    def test_bridge_rule_lookup_normalizes_json_numbers_and_checks_table_or_priority(self):
        table = helper.BRIDGE_TABLE_INDEX_BASE
        priority = str(helper.BRIDGE_RULE_INDEX_BASE)
        rules = [
            {"priority": priority, "table": "main"},
            {"pref": "200", "lookup": str(table)},
            {"priority": "bad", "table": "main"},
        ]
        with mock.patch.object(helper, "query_ip_json", return_value=rules):
            self.assertEqual(rules[:2], helper.bridge_route_table_rules(table, 4))
        with mock.patch.object(helper, "query_ip_json", return_value=[None]), \
                self.assertRaisesRegex(helper.HelperError, "rules could not be inspected"):
            helper.bridge_route_table_rules(table, 4)


NETWORK_MANAGER_TUN = {"interfaceName": "tun9", "interfaceIndex": 49, "manager": "network-manager"}


def query_handover_links(arguments, **_kwargs):
    if arguments == ["-d", "link", "show", "dev", "tun9"]:
        return [{"ifname": "tun9", "ifindex": 49}]
    if arguments == ["-d", "link", "show", "dev", "wg0"]:
        return [{"ifname": "wg0", "ifindex": 43}]
    return []


class HelperNetworkConflictRetryTest(unittest.TestCase):
    def test_fakeip_and_dns_conflicts_can_be_journaled_and_retried_after_handover(self):
        vpn = ("main", "tun9", "other-vpn")
        for conflict_name in ("describe_fakeip_address_conflict", "conflicting_resolved_dns_tunnel"):
            handoffs = []
            with self.subTest(conflict_name=conflict_name), \
                    mock.patch.object(helper, "FAMILIES", (4,)), \
                    mock.patch.object(helper.os.path, "exists", return_value=True), \
                    mock.patch.object(helper, "query_ip_json", side_effect=query_handover_links), \
                    mock.patch.object(helper, "describe_conflicting_tunnel", return_value=None), \
                    mock.patch.object(helper, "describe_main_route_conflict", return_value=None), \
                    mock.patch.object(helper, "describe_fakeip_address_conflict", side_effect=[vpn, None]), \
                    mock.patch.object(helper, "conflicting_resolved_dns_tunnel", side_effect=[vpn, None]), \
                    mock.patch.object(helper, "active_network_manager_vpns",
                                      return_value=[("vpn-id", "wireguard", "tun9")]), \
                    mock.patch.object(helper, "disconnect_network_manager_vpn"):
                if conflict_name == "conflicting_resolved_dns_tunnel":
                    with mock.patch.object(helper, "describe_fakeip_address_conflict", return_value=None):
                        helper.validate_route_network_state(
                            "ozero0", True, handoffs.append, expected_handover_identity=NETWORK_MANAGER_TUN,
                        )
                else:
                    with mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None):
                        helper.validate_route_network_state(
                            "ozero0", True, handoffs.append, expected_handover_identity=NETWORK_MANAGER_TUN,
                        )
            self.assertEqual([{"uuid": "vpn-id", "type": "wireguard", "device": "tun9"}], handoffs)


class HelperBridgeRuleDeleteTest(unittest.TestCase):
    def test_accepts_only_exact_singbox_owned_bridge_rule_shapes(self):
        table = helper.BRIDGE_TABLE_INDEX_BASE
        first, second = helper.BRIDGE_RULE_INDEX_BASE, helper.BRIDGE_RULE_INDEX_BASE + 1
        iif = {"priority": str(first), "src": "all", "table": str(table), "iif": "ozero0"}
        destination = {"pref": str(second), "src": "all", "table": "main", "dst": "198.51.100.8/32"}
        self.assertEqual(table, int(helper.bridge_rule_delete_arguments(iif, table, 4)[-1]))
        self.assertEqual("main", helper.bridge_rule_delete_arguments(destination, table, 4)[-1])

        invalid = (
            dict(iif, src="10.0.0.0/8"),
            dict(iif, iif=""),
            dict(iif, extra="unsafe"),
            dict(destination, dst=None),
            dict(destination, dst="not-an-ip"),
            dict(destination, dst="2001:db8::1/128"),
            dict(destination, dst="198.51.100.0/24"),
            dict(destination, extra="unsafe"),
            {"priority": 1, "table": "main", "dst": "198.51.100.8/32"},
        )
        for rule in invalid:
            with self.subTest(rule=rule):
                self.assertIsNone(helper.bridge_rule_delete_arguments(rule, table, 4))


class HelperRouteNetworkStateTest(unittest.TestCase):
    def validate(self, rules=None, main_conflicts=None, fake_conflicts=None, dns_conflicts=None,
                 allow_handover=False, on_handoff=None, side_patches=()):
        with mock.patch.object(helper, "FAMILIES", (4,)), \
                mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", return_value=[]), \
                mock.patch.object(helper, "describe_conflicting_tunnel", return_value=None), \
                mock.patch.object(helper, "describe_main_route_conflict", side_effect=main_conflicts or [None]), \
                mock.patch.object(helper, "describe_fakeip_address_conflict", side_effect=fake_conflicts or [None]), \
                mock.patch.object(helper, "conflicting_resolved_dns_tunnel", side_effect=dns_conflicts or [None]):
            with contextlib.ExitStack() as stack:
                for target, kwargs in side_patches:
                    stack.enter_context(mock.patch.object(helper, target, **kwargs))
                return helper.validate_route_network_state("ozero0", allow_handover, on_handoff)

    def test_rejects_missing_interface_tables_and_reserved_or_invalid_rules(self):
        with mock.patch.object(helper.os.path, "exists", return_value=False), \
                self.assertRaisesRegex(helper.HelperError, "interface is unavailable"):
            helper.validate_route_network_state("ozero0")

        for table in (None, "bad", [{"dst": "default"}]):
            with self.subTest(table=table), mock.patch.object(helper, "FAMILIES", (4,)), \
                    mock.patch.object(helper.os.path, "exists", return_value=True), \
                    mock.patch.object(helper, "query_ip_json", return_value=table), \
                    self.assertRaisesRegex(helper.HelperError, "route table is already in use"):
                helper.validate_route_network_state("ozero0")

        for rules in ([None], [{"priority": "bad"}], [{"priority": helper.TUNNEL_PRIORITY}]):
            with self.subTest(rules=rules), mock.patch.object(helper, "FAMILIES", (4,)), \
                    mock.patch.object(helper.os.path, "exists", return_value=True), \
                    mock.patch.object(helper, "query_ip_json", side_effect=[[], rules]), \
                    self.assertRaises(helper.HelperError):
                helper.validate_route_network_state("ozero0")

    def test_unowned_early_rule_conflicts_and_main_route_callback_retries_after_handover(self):
        early_rule = [{"priority": 1000, "table": "main"}]
        with mock.patch.object(helper, "FAMILIES", (4,)), \
                mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=[[], early_rule]), \
                mock.patch.object(helper, "describe_conflicting_tunnel", return_value=None), \
                mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None), \
                self.assertRaises(helper.ResidualRoutingPolicyError):
            helper.validate_route_network_state("ozero0")

        handoff = []
        with mock.patch.object(helper, "FAMILIES", (4,)), \
                mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=query_handover_links), \
                mock.patch.object(helper, "describe_conflicting_tunnel", return_value=None), \
                mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None), \
                mock.patch.object(helper, "describe_main_route_conflict",
                                  side_effect=[("main", "tun9", "vpn"), None]), \
                mock.patch.object(helper, "active_network_manager_vpns",
                                  return_value=[("vpn-id", "wireguard", "tun9")]), \
                mock.patch.object(helper, "disconnect_network_manager_vpn") as disconnect:
            helper.validate_route_network_state(
                "ozero0", True, handoff.append, expected_handover_identity=NETWORK_MANAGER_TUN,
            )
        self.assertEqual([{"uuid": "vpn-id", "type": "wireguard", "device": "tun9"}], handoff)
        disconnect.assert_called_once_with("vpn-id", "tun9", "wireguard")

    def test_fakeip_and_dns_conflicts_are_reported(self):
        for keyword, conflict in (("fake_conflicts", ("main", "tun9", "clash")),
                                  ("dns_conflicts", ("dns", "tun9", "resolved"))):
            with self.subTest(keyword=keyword), self.assertRaises(helper.RouteConflictError):
                self.validate(**{keyword: [conflict]})

    def handover(self, owner, vpn_kind, with_journal=True, disconnect_error=None):
        connection = {"unit": "openvpn-client@work.service", "device": "tun9"} if vpn_kind == "openvpn" \
            else {"unit": "wg-quick@wg0.service", "device": "wg0"}
        device = connection["device"]
        conflict = ("main", device, owner)
        events = []
        function = "openvpn_unit_for_device" if vpn_kind == "openvpn" else "wgquick_unit_for_device"
        discovered = (connection, (42, 0, "openvpn", 100)) if vpn_kind == "openvpn" else connection
        disconnect = "disconnect_openvpn_unit" if vpn_kind == "openvpn" else "disconnect_wgquick_unit"
        with mock.patch.object(helper, "FAMILIES", (4,)), \
                mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=query_handover_links), \
                mock.patch.object(helper, "describe_conflicting_tunnel", return_value=None), \
                mock.patch.object(helper, "describe_main_route_conflict", side_effect=[conflict, None]), \
                mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None), \
                mock.patch.object(helper, "network_manager_vpn_for_device", return_value=None), \
                mock.patch.object(helper, "active_network_manager_vpns", return_value=[]), \
                mock.patch.object(helper, function, return_value=discovered), \
                mock.patch.object(helper, disconnect, side_effect=disconnect_error) as stop:
            try:
                helper.validate_route_network_state(
                    "ozero0", True, events.append if with_journal else None,
                    expected_handover_identity={
                        "interfaceName": device,
                        "interfaceIndex": 49 if vpn_kind == "openvpn" else 43,
                        "manager": "systemd-openvpn" if vpn_kind == "openvpn" else "systemd-wg-quick",
                    },
                )
                failure = None
            except helper.HelperError as error:
                failure = error
        return events, stop, failure, connection

    def test_openvpn_and_wireguard_handover_requires_journal_and_reports_stop_failures(self):
        for kind, owner in (("openvpn", "openvpn uid=0"), ("wireguard", "wireguard")):
            with self.subTest(kind=kind):
                events, stop, failure, connection = self.handover(owner, kind)
                self.assertIsNone(failure)
                self.assertEqual([connection], events)
                stop.assert_called_once()

                _, _, failure, _ = self.handover(owner, kind, with_journal=False)
                self.assertIn("requires a recovery journal", str(failure))

                _, _, failure, _ = self.handover(
                    owner, kind, disconnect_error=helper.HelperError("stop failed"),
                )
                self.assertIsInstance(failure, helper.RouteConflictError)


if __name__ == "__main__":
    unittest.main()
