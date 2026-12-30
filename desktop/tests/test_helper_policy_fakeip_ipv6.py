import copy
import importlib.machinery
import importlib.util
import ipaddress
from pathlib import Path
import unittest
from unittest import mock
from desktop.tests.helper_source_module import pin_systemd_resolved_dns_backend, pin_tunnel_link_index


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_policy_fakeip", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)

LEASE = "12345678-1234-1234-1234-123456789abc"
PARENT = "12345678-1234-1234-1234-123456789abd"
FAKE_IP = ipaddress.ip_network("fc00::/18")


def policy_request(dual):
    return {
        "version": 1, "mode": "routes", "interfaceName": "ozero-sbox", "mtu": 1280,
        "addresses": ["10.89.0.1/30"] + (["fd89::1/126"] if dual else []),
        "fwmark": 438, "externalTunnel": True, "bypassLan": True, "policyFakeIpV6": True,
        "tunnelRoutes": list(helper.LAN_PUBLIC_IPV4) + (["2000::/3"] if dual else []),
        "bypassRoutes": ["203.0.113.11/32"], "dnsServers": ["9.9.9.9"],
    }


def journal(plan, operations):
    return dict(version=helper.STATE_VERSION, mode="routes", phase="active", uuid=LEASE,
                uid=1000, tunnelUuid=PARENT, plan=plan, applied=operations, handoffConnections=[],
                dnsBackend="resolved")


def warp_request(dual, egress_only=False):
    addresses = ["10.64.0.2/32"] + (["fd00::2/128"] if dual else [])
    routes = ["0.0.0.0/1", "128.0.0.0/1"] + (["::/1", "8000::/1"] if dual else [])
    key = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="
    profile = "\n".join((
        "[Interface]", "PrivateKey = " + key, "Address = " + ", ".join(addresses),
        "DNS = 1.1.1.1", "MTU = 1280", "[Peer]", "PublicKey = " + key,
        "AllowedIPs = " + ("0.0.0.0/0, ::/0" if dual else "0.0.0.0/0"),
        "Endpoint = 203.0.113.1:2408",
    ))
    return {
        "version": helper.PLAN_VERSION, "mode": "warp", "runtimeCommit": helper.AWG_GO_COMMIT,
        "interfaceName": "ozeroW12345678", "addresses": addresses, "mtu": 1280,
        "fwmark": helper.FWMARK, "tunnelRoutes": [] if egress_only else routes,
        "bypassRoutes": [], "dnsServers": ["1.1.1.1"], "profile": profile, "egressOnly": egress_only,
    }


class PolicyFakeIpTest(unittest.TestCase):
    def setUp(self):
        pin_systemd_resolved_dns_backend(self, helper)
        pin_tunnel_link_index(self, helper)

    def test_ipv4_only_policy_blocks_public_ipv6_before_installing_tunnel_rule(self):
        plan = helper.validate_session_start_payload(policy_request(False), 1000)
        operations = helper.planned_route_operations(plan)
        ipv6 = [op for op in operations if op.get("family") == 6]
        self.assertEqual("guard_route", ipv6[0]["kind"])
        self.assertEqual("tunnel_rule", ipv6[-1]["kind"])
        self.assertFalse(any(op["kind"] == "tunnel_route" for op in ipv6))
        bypasses = [ipaddress.ip_network(op["value"]) for op in ipv6 if op["kind"] == "bypass_rule"]
        allowed_local = [ipaddress.ip_network("fc00::/7"), ipaddress.ip_network("fe80::/10")]
        self.assertTrue(all(any(net.subnet_of(local) for local in allowed_local) for net in bypasses))
        for address in ("2001:4860:4860::8888", "2606:4700:4700::1111", "3fff::1", "4000::1"):
            self.assertFalse(any(ipaddress.ip_address(address) in net for net in bypasses))

        with mock.patch.object(helper, "run_ip") as ip, \
                mock.patch.object(helper, "apply_warp_dns") as dns, \
                mock.patch.object(helper, "run_resolvectl") as resolver:
            for operation in ipv6:
                helper.add_route_operation(operation, plan, link_index=42)
        commands = [call.args[0] for call in ip.call_args_list]
        self.assertEqual(
            ["-6", "route", "add", "unreachable", "default", "table", str(helper.ROUTE_TABLE),
             "metric", str(helper.ROUTE_GUARD_METRIC)], commands[0],
        )
        self.assertEqual(
            ["-6", "rule", "add", "lookup", str(helper.ROUTE_TABLE), "priority",
             str(helper.TUNNEL_PRIORITY)], commands[-1],
        )
        dns.assert_not_called()
        resolver.assert_not_called()

    def test_standalone_warp_guards_both_families_and_egress_only_owns_no_routes(self):
        for dual in (False, True):
            with self.subTest(dual=dual):
                request = helper.validate_warp_request(warp_request(dual))
                operations = helper.planned_route_operations(request["plan"])
                for family, expected in (
                    (4, ["0.0.0.0/1", "128.0.0.0/1"]),
                    (6, ["::/1", "8000::/1"] if dual else []),
                ):
                    family_ops = [op for op in operations if op.get("family") == family]
                    self.assertEqual("guard_route", family_ops[0]["kind"])
                    self.assertEqual("tunnel_rule", family_ops[-1]["kind"])
                    self.assertFalse(any(op["kind"] == "bypass_rule" for op in family_ops))
                    tunnels = [op["value"] for op in family_ops if op["kind"] == "tunnel_route"]
                    self.assertEqual(expected, tunnels)
                egress = helper.validate_warp_request(warp_request(dual, egress_only=True))
                self.assertEqual([], helper.planned_route_operations(egress["plan"]))

    def test_exact_fakeip_range_is_tunneled_or_blocked_without_claiming_other_ula(self):
        for dual in (False, True):
            with self.subTest(dual=dual):
                plan = helper.validate_session_start_payload(policy_request(dual), 1000)
                operations = helper.planned_route_operations(plan)
                ipv6 = [op for op in operations if op.get("family") == 6]
                bypasses = [ipaddress.ip_network(op["value"]) for op in ipv6 if op["kind"] == "bypass_rule"]
                tunnels = [op["value"] for op in ipv6 if op["kind"] == "tunnel_route"]
                self.assertEqual(["2000::/3", "fc00::/18"] if dual else [], tunnels)
                self.assertEqual("guard_route", ipv6[0]["kind"])
                self.assertEqual("tunnel_rule", ipv6[-1]["kind"])
                self.assertFalse(any(net.overlaps(FAKE_IP) for net in bypasses))
                # Compare the entire remaining ULA space, including the first address after FakeIP.
                ula = ipaddress.ip_network("fc00::/7")
                covered = [net for net in bypasses if net.subnet_of(ula)]
                self.assertEqual(ula.num_addresses - FAKE_IP.num_addresses, sum(net.num_addresses for net in covered))
                for host in ("fc00:4000::", "fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff", "fe80::1"):
                    self.assertTrue(any(ipaddress.ip_address(host) in net for net in bypasses))
                self.assertEqual("dns", operations[-1]["kind"])

    def test_marker_requires_owned_lan_policy_and_matching_address_family(self):
        request = policy_request(True)
        for change in (
            *({"policyFakeIpV6": value} for value in (False, 1, "true", None, [])),
            {"interfaceName": "ozero-fptn"}, {"interfaceName": "ozero-urnet"}, {"externalTunnel": False},
            {"bypassLan": False}, {"addresses": ["10.89.0.1/30"]},
            {"tunnelRoutes": list(helper.LAN_PUBLIC_IPV4)},
            {"tunnelRoutes": request["tunnelRoutes"] + ["fc00::/7"]},
            {"bypassRoutes": ["fc00:3fff::1/128"]},
        ):
            with self.subTest(change=change), self.assertRaises(helper.HelperError):
                helper.validate_session_start_payload(dict(request, **change), 1000)
        del request["policyFakeIpV6"]
        with self.assertRaises(helper.HelperError):
            helper.validate_session_start_payload(request, 1000)
        fptn = helper.validate_session_start_payload(dict(request, interfaceName="ozero-fptn"), 1000)
        self.assertNotIn("policyFakeIpV6", fptn)
        self.assertIn({"kind": "bypass_rule", "family": 6, "value": "8000::/1"},
                      helper.planned_route_operations(fptn))

    def test_explicit_upstream_cannot_override_the_guard_on_an_ipv4_only_full_tunnel(self):
        plan = dict(policy_request(False), bypassLan=False, tunnelRoutes=["0.0.0.0/0"],
                    bypassRoutes=["fc00::42/128"])
        del plan["policyFakeIpV6"]
        with self.assertRaises(helper.HelperError):
            helper.validate_session_start_payload(plan, 1000)
        plan["bypassRoutes"] = ["fc00:4000::1/128"]
        operations = helper.planned_route_operations(helper.validate_session_start_payload(plan, 1000))
        self.assertIn({"kind": "guard_route", "family": 6}, operations)
        self.assertIn({"kind": "bypass_rule", "family": 6, "value": "fc00:4000::1/128"}, operations)

    def test_old_journals_keep_original_bypass_rules_and_cannot_be_relabelled(self):
        for dual, old_prefix in ((False, "fc00::/7"), (True, "8000::/1")):
            plan = helper.validate_routes_request(policy_request(dual))
            old_plan = dict(plan)
            del old_plan["policyFakeIpV6"]
            old = journal(old_plan, helper.planned_route_operations(old_plan))
            self.assertIn({"kind": "bypass_rule", "family": 6, "value": old_prefix}, old["applied"])
            self.assertEqual(old, helper.validate_state(old, LEASE))
            new = journal(plan, helper.planned_route_operations(plan))
            for state in (dict(old, plan=plan), dict(new, plan=old_plan)):
                with self.assertRaises(helper.HelperError):
                    helper.validate_state(state, LEASE)
            with mock.patch.object(helper, "run_ip") as ip, mock.patch.object(helper, "write_state"), \
                    mock.patch.object(helper, "remove_state"), mock.patch.object(helper.os.path, "exists", return_value=True), \
                    mock.patch.object(helper, "run_resolvectl") as resolver:
                helper.rollback_routes(helper.validate_state(dict(old, linkIndex=42), LEASE))
                resolver.assert_called_once_with(["revert", "42"])
                self.assertIn(["-6", "rule", "del", "to", old_prefix, "lookup", "main", "priority",
                               str(helper.BYPASS_PRIORITY)], [call.args[0] for call in ip.call_args_list])

    def test_rollback_retries_dns_then_removes_exact_routes_and_rules_in_reverse_order(self):
        for dual in (False, True):
            plan = helper.validate_routes_request(policy_request(dual))
            operations = helper.planned_route_operations(plan)
            state = dict(journal(plan, copy.deepcopy(operations)), linkIndex=42)
            writes = []
            with mock.patch.object(helper, "run_ip") as ip, \
                    mock.patch.object(helper, "write_state", side_effect=lambda current: writes.append(copy.deepcopy(current))), \
                    mock.patch.object(helper, "remove_state") as remove, \
                    mock.patch.object(helper.os.path, "exists", return_value=True), \
                    mock.patch.object(helper, "read_resolver_config", return_value=["nameserver 127.0.0.53"]), \
                    mock.patch.object(helper, "run_resolvectl", side_effect=[
                        None, None, None, helper.ResolverInspectionError("revert failed"), None,
                    ]) as resolver:
                for operation in operations:
                    helper.add_route_operation(operation, plan, "resolved", 42)
                commands = [call.args[0] for call in ip.call_args_list]
                self.assertIn(["-6", "route", "add", "unreachable", "default", "table", str(helper.ROUTE_TABLE),
                               "metric", str(helper.ROUTE_GUARD_METRIC)], commands)
                self.assertIn(["-6", "rule", "add", "lookup", str(helper.ROUTE_TABLE), "priority",
                               str(helper.TUNNEL_PRIORITY)], commands)
                self.assertLess(helper.BYPASS_PRIORITY, helper.TUNNEL_PRIORITY)
                ip.reset_mock()
                with self.assertRaises(helper.ResolverInspectionError):
                    helper.rollback_routes(state)
                remove.assert_not_called()
                ip.assert_not_called()
                retained = helper.validate_state(writes[-1], LEASE)
                self.assertEqual(operations, retained["applied"])
                helper.rollback_routes(retained)
                self.assertEqual([cmd[:2] + ["del"] + cmd[3:] for cmd in reversed(commands)],
                                 [call.args[0] for call in ip.call_args_list])
                self.assertEqual([mock.call(["revert", "42"])] * 2, resolver.call_args_list[-2:])
                remove.assert_called_once_with(LEASE)

    def test_maximum_endpoint_plan_fits_the_existing_journal_limit(self):
        for dual in (False, True):
            raw = policy_request(dual)
            raw["bypassRoutes"] = [f"2001:db8:ffff:ffff:ffff:ffff:ffff:{i:x}/128"
                                   for i in range(helper.MAX_BYPASS_ROUTES)]
            plan = helper.validate_routes_request(raw)
            state = journal(plan, helper.planned_route_operations(plan))
            data = helper.serialize_json(state)
            self.assertLess(len(data), helper.MAX_STATE_BYTES)
            self.assertEqual(state, helper.validate_state(helper.parse_json_bytes(data, helper.MAX_STATE_BYTES), LEASE))
