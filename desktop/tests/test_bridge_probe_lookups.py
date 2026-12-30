"""Mock the exact kernel route/rule boundary, without modifying the running host."""
import contextlib
import copy
import ipaddress
import unittest
from unittest import mock

from desktop.tests.helper_source_module import load_helper_with_sources

helper = load_helper_with_sources(module_name="ozero_bridge_probe_lookup_test")
PARENT = "12345678-1234-4234-8234-123456789abc"
OTHER = "12345678-1234-4234-8234-123456789abd"
ROUTE = "87654321-4321-4321-8321-cba987654321"
TUN = "87654321-4321-4321-8321-cba987654322"
INTERFACE = "ozero-warp1"


def record(slot=0, name=INTERFACE, link=42, parent=PARENT, applied=0):
    return {"slot": slot, "parentUuid": parent, "interfaceName": name, "linkIndex": link, "applied": applied}


def route_state():
    plan = helper.validate_routes_request({
        "version": helper.PLAN_VERSION, "mode": "routes", "interfaceName": "ozero-sbox",
        "addresses": ["10.89.0.1/30", "fd89::1/126"], "mtu": 1280,
        "fwmark": helper.FWMARK, "externalTunnel": True, "bridgeRouteTables": [20300, 20301, 20302],
        "tunnelRoutes": ["0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"],
        "bypassRoutes": ["192.0.2.2/32"],
    })
    return {"version": helper.STATE_VERSION, "uuid": ROUTE, "uid": 1000, "tunnelUuid": TUN,
            "mode": "routes", "phase": "active", "plan": plan, "bridgeReturnGuards": True,
            "applied": helper.planned_route_operations(plan, True), "dnsBackend": None, "handoffConnections": []}


class FakeKernel:
    def __init__(self):
        self.routes = {}
        self.rules = {4: [], 6: []}
        self.indices = {INTERFACE: 42, "ozero-fptn": 43, "ozero-urnet": 44}
        self.journal = None
        self.writes = []
        self.commands = []
        self.fail_on = None
        self.fail_after = False
        self.records = [record()]

    def routes_for(self, table, family):
        return copy.deepcopy(self.routes.get((table, family), []))

    def query(self, args, **kwargs):
        if args[:1] == ["-N"] and "rule" in args:
            return copy.deepcopy(self.rules[int(args[1][1:])])
        if "proto" in args and "table" in args:
            table = int(args[args.index("table") + 1])
            protocol = args[args.index("proto") + 1]
            rows = self.routes_for(table, int(args[0][1:]))
            return [{k: v for k, v in row.items() if k != "protocol"}
                    for row in rows if str(row.get("protocol")) == protocol]
        raise AssertionError(args)

    def write(self, state, **kwargs):
        self.journal = copy.deepcopy(state)
        self.writes.append(self.journal)

    def run(self, args, allow_missing=False):
        self.commands.append(args)
        if self.fail_on == len(self.commands) and not self.fail_after:
            raise helper.HelperError("injected operation failure")
        table = int(args[args.index("table") + 1]) if "table" in args else int(args[args.index("lookup") + 1])
        entry = next(item for item in self.records if helper.bridge_probe_table(item) == table)
        add = args[2] == "add"
        if add:
            journal = next(item for item in self.journal["bridgeProbeLookups"] if item["slot"] == entry["slot"])
        if args[1] == "route":
            self.run_route(args, table, entry, add, journal if add else None)
        else:
            self.run_rule(args, table, entry, add, journal if add else None)
        if self.fail_on == len(self.commands) and self.fail_after:
            raise helper.HelperError("injected operation failure")

    def run_route(self, args, table, entry, add, journal):
        guard = args[3] == "unreachable"
        kind = "guard" if guard else "local"
        assert args == helper.bridge_probe_route_command(entry, kind, args[2])
        row = {"type": "unreachable" if guard else "local", "dst": "2000::",
               "dev": "lo" if guard else entry["interfaceName"], "protocol": "243",
               "metric": helper.ROUTE_GUARD_METRIC if guard else helper.BRIDGE_PROBE_METRIC,
               "pref": "medium"}
        rows = self.routes.setdefault((table, 6), [])
        if add:
            assert journal["applied"] == (1 if guard else 2)
            rows.append(row)
        else:
            existing = next(item for item in rows if item.get("type") == row["type"])
            assert {k: v for k, v in existing.items() if k != "flags"} == row
            rows.remove(existing)

    def run_rule(self, args, table, entry, add, journal):
        assert args == helper.bridge_probe_rule_command(entry, args[2])
        rule = {"priority": helper.bridge_probe_priority(entry), "src": "all", "dst": "2000::",
                "table": str(table), "protocol": "243", "iif": "lo", "oif": entry["interfaceName"]}
        if add:
            assert journal["applied"] == 3
            self.rules[6].append(rule)
        else:
            current = next(row for row in self.rules[6] if row.get("priority") == rule["priority"])
            assert {k: v for k, v in current.items() if k != "oif_detached"} == rule
            self.rules[6].remove(current)

    def patches(self):
        stack = contextlib.ExitStack()
        for name, side_effect in (
            ("bridge_route_table_routes", self.routes_for), ("query_ip_json", self.query),
            ("write_state", self.write), ("run_ip", self.run),
            ("tunnel_link_matches", lambda name, link: self.indices.get(name) == link),
            ("bridge_probe_descriptors", lambda *_: copy.deepcopy(self.records)),
        ):
            stack.enter_context(mock.patch.object(helper, name, side_effect=side_effect))
        return stack


class BridgeProbeLookupTest(unittest.TestCase):
    def test_early_policy_probe_precedes_capture_and_old_journals_keep_their_priority(self):
        kernel = FakeKernel()
        kernel.records = [dict(record(), early=True)]
        state = route_state()
        state["earlyLocalCapture"] = True
        state["boundGuardFingerprint"] = "c" * 64
        state["applied"] = helper.planned_route_operations(state["plan"], True, early_capture=True)
        self.assertLess(helper.bridge_probe_priority(kernel.records[0]), helper.EARLY_CAPTURE_PRIORITY)
        self.assertEqual(helper.BRIDGE_PROBE_RULE_BASE, helper.bridge_probe_priority(record()))
        with kernel.patches():
            helper.prepare_bridge_probe_lookups(state, {}, INTERFACE)
            self.assertEqual(state, helper.validate_route_state(state, ROUTE))
            self.assertEqual(kernel.rules[6], helper.require_retained_bridge_probe_lookups(state, {}, INTERFACE))
            malformed = copy.deepcopy(state)
            del malformed["bridgeProbeLookups"][0]["early"]
            with self.assertRaises(helper.HelperError):
                helper.validate_route_state(malformed, ROUTE)
            helper.cleanup_bridge_probe_lookups(state)
        self.assertFalse(kernel.rules[6])

    def test_three_slots_only_match_bound_local_probe_and_cleanup_reverse_order(self):
        kernel = FakeKernel()
        kernel.records = [record(), record(1, "ozero-fptn", 43, OTHER),
                          record(2, "ozero-urnet", 44, "12345678-1234-4234-8234-123456789abe")]
        state = route_state()
        with kernel.patches():
            helper.prepare_bridge_probe_lookups(state, {}, [item["interfaceName"] for item in kernel.records])
            self.assertEqual([3, 3, 3], [item["applied"] for item in state["bridgeProbeLookups"]])
            self.assertEqual(state, helper.validate_route_state(state, ROUTE))
            self.assertEqual(kernel.rules[6], helper.require_retained_bridge_probe_lookups(state, {}, []))
            with self.assertRaisesRegex(helper.HelperError, "already owns"):
                helper.prepare_bridge_probe_lookups(state, {}, [])
            self.assertEqual(9, len(kernel.commands))
            for item in kernel.records:
                commands = kernel.commands
                self.assertIn(helper.bridge_probe_route_command(item, "local", "add"), commands)
                self.assertIn(helper.bridge_probe_rule_command(item, "add"), commands)
                rule = next(rule for rule in kernel.rules[6] if rule["oif"] == item["interfaceName"])
                for changes in ({"dst": "2000::/64"}, {"oif": "eth0"}, {"iif": "eth0"},
                                {"protocol": "242"}, {"src": "fd00::/8"}, {"table": "254"},
                                {"fwmark": "1"}, {"oif_detached": None}):
                    self.assertFalse(helper.bridge_probe_rule_matches(item, dict(rule, **changes), live_link=True))
            helper.cleanup_bridge_probe_lookups(state)
            helper.cleanup_bridge_probe_lookups(state)
        self.assertNotIn("bridgeProbeLookups", state)
        self.assertFalse(any(kernel.routes.values()))
        self.assertEqual([], kernel.rules[6])
        expected = [helper.bridge_probe_rule_command(item, "del") for item in reversed(kernel.records)]
        self.assertEqual(expected, [cmd for cmd in kernel.commands if cmd[1:3] == ["rule", "del"]])

    def test_partial_journal_rollback_before_or_after_each_actual_kernel_change(self):
        for step, after in ((step, after) for step in (1, 2, 3) for after in (False, True)):
            with self.subTest(step=step, after=after):
                kernel = FakeKernel()
                kernel.fail_on, kernel.fail_after = step, after
                state = route_state()
                with kernel.patches():
                    with self.assertRaisesRegex(helper.HelperError, "injected"):
                        helper.prepare_bridge_probe_lookups(state, {}, INTERFACE)
                    self.assertEqual(step, state["bridgeProbeLookups"][0]["applied"])
                    self.assertEqual(state, helper.validate_route_state(state, ROUTE))
                    kernel.fail_on = None
                    helper.cleanup_bridge_probe_lookups(state)
                    helper.cleanup_bridge_probe_lookups(state)
                self.assertFalse(any(kernel.routes.values()))
                self.assertEqual([], kernel.rules[6])
                self.assertNotIn("bridgeProbeLookups", state)

    def test_foreign_preflight_and_changed_rule_or_route_fail_closed_without_mutation(self):
        for foreign in ("route", "ipv4", "priority", "table"):
            kernel = FakeKernel()
            if foreign == "route":
                kernel.routes[(20310, 6)] = [{"type": "unicast", "dst": "2000::", "dev": "eth0"}]
            elif foreign == "ipv4":
                kernel.routes[(20310, 4)] = [{"dst": "default", "dev": "eth0"}]
            elif foreign == "priority":
                kernel.rules[6] = [{"priority": 17990, "table": "254"}]
            else:
                kernel.rules[6] = [{"priority": 999, "table": "20310"}]
            with self.subTest(foreign=foreign), kernel.patches(), self.assertRaises(helper.HelperError):
                helper.prepare_bridge_probe_lookups(route_state(), {}, INTERFACE)
            self.assertEqual([], kernel.writes)
            self.assertEqual([], kernel.commands)

        for change in ("rule", "local", "guard", "link", "protocol", "extra"):
            kernel = FakeKernel()
            state = route_state()
            with self.subTest(change=change), kernel.patches():
                helper.prepare_bridge_probe_lookups(state, {}, INTERFACE)
                if change == "rule":
                    kernel.rules[6][0]["dst"] = "2001::"
                elif change == "local":
                    kernel.routes[(20310, 6)].pop()
                elif change == "guard":
                    kernel.routes[(20310, 6)].pop(0)
                elif change == "link":
                    kernel.indices[INTERFACE] = 99
                elif change == "protocol":
                    kernel.routes[(20310, 6)][1]["protocol"] = "244"
                else:
                    kernel.routes[(20310, 6)].append({"dst": "::/0", "dev": "eth0"})
                with self.assertRaises(helper.HelperError):
                    helper.require_retained_bridge_probe_lookups(state, {}, INTERFACE)
                self.assertEqual(3, len(kernel.commands))
                if change not in ("local", "guard"):
                    with self.assertRaises(helper.HelperError):
                        helper.cleanup_bridge_probe_lookups(state)
                    self.assertEqual(3, len(kernel.commands))
                    self.assertIn("bridgeProbeLookups", state)

    def test_cleanup_retries_exact_partial_stop_and_accepts_only_owned_linkdown_or_detached_state(self):
        kernel = FakeKernel()
        state = route_state()
        with kernel.patches():
            helper.prepare_bridge_probe_lookups(state, {}, INTERFACE)
            # Rule deletion succeeds; the next local route deletion fails.
            kernel.fail_on = 5
            with self.assertRaisesRegex(helper.HelperError, "injected"):
                helper.cleanup_bridge_probe_lookups(state)
            self.assertIn("bridgeProbeLookups", state)
            self.assertEqual([], kernel.rules[6])
            self.assertEqual(2, len(kernel.routes[(20310, 6)]))
            kernel.fail_on = None
            kernel.routes[(20310, 6)][1]["flags"] = ["linkdown"]
            # Linkdown is not a valid restart proof but exact owned route may be removed.
            helper.cleanup_bridge_probe_lookups(state)
            self.assertEqual([], kernel.routes[(20310, 6)])
            self.assertEqual(1, kernel.commands.count(helper.bridge_probe_rule_command(record(), "del")))
        for replacement in (False, True):
            kernel = FakeKernel()
            state = route_state()
            with kernel.patches():
                helper.prepare_bridge_probe_lookups(state, {}, INTERFACE)
                kernel.routes[(20310, 6)].pop()
                if replacement:
                    kernel.indices[INTERFACE] = 99
                else:
                    del kernel.indices[INTERFACE]
                    kernel.rules[6][0]["oif_detached"] = None
                with self.assertRaises(helper.HelperError):
                    helper.require_retained_bridge_probe_lookups(state, {}, INTERFACE)
                helper.cleanup_bridge_probe_lookups(state)
            self.assertEqual([], kernel.rules[6])
            self.assertNotIn(helper.bridge_probe_route_command(record(), "local", "del"), kernel.commands)

    def test_actual_address_parser_handles_only_ready_global_non_peer_addresses(self):
        link = {"ifname": INTERFACE, "ifindex": 42, "addr_info": [
            {"local": "fd64::2", "prefixlen": 128, "scope": "global"},
            {"local": "fe80::1", "prefixlen": 64, "scope": "link"},
            {"local": "fd64::3", "prefixlen": 128, "scope": "global", "tentative": True},
            {"local": "fd64::4", "prefixlen": 128, "scope": "global", "dadfailed": True},
            {"local": "fd64::5", "prefixlen": 128, "scope": "global", "address": "fd64::6"},
        ]}
        with mock.patch.object(helper, "query_ip_json", return_value=[link]):
            self.assertEqual({ipaddress.ip_interface("fd64::2/128")}, helper.bridge_ipv6_link_addresses(INTERFACE, 42))
        for row in ([], [dict(link, ifindex=99)], [dict(link, addr_info=None)],
                    [dict(link, addr_info=[None])],
                    [dict(link, addr_info=[{"scope": "global", "local": "bad", "prefixlen": 128}])]):
            with self.subTest(row=row), mock.patch.object(helper, "query_ip_json", return_value=row), \
                    self.assertRaises(helper.HelperError):
                helper.bridge_ipv6_link_addresses(INTERFACE, 42)

    def test_validator_invalid_journal_cannot_describe_foreign_or_unowned_slot(self):
        state = route_state()
        for records in (
            [], [dict(record(), table=254)], [record(3)], [record(link=0)], [record(applied=4)],
            [record(name="eth0")], [record(name="ozero-sbox")], [record(parent="invalid")],
            [record(), record(1, parent=OTHER, name="ozero-fptn")],
            [record(), record(1, parent=OTHER, name="ozero-fptn", link=43, applied=1)],
        ):
            with self.subTest(records=records), self.assertRaises(helper.HelperError):
                helper.validate_route_state(dict(state, bridgeProbeLookups=records), ROUTE)

    def test_probe_never_installs_unowned_or_unready_parent_and_holds_journal_on_replacement(self):
        policy = {"uid": 1000, "addresses": ["10.89.0.1/30", "fd89::1/126"],
                  "parentUuids": [PARENT, OTHER]}
        ur = {"uuid": PARENT, "uid": 1000, "phase": "active", "mode": "urnetwork-tun",
              "interfaceName": "ozero-urnet", "linkIndex": 44, "addresses": ["100.64.0.2/32"]}
        fptn = {"uuid": OTHER, "uid": 1000, "phase": "active", "mode": "fptn-tun",
                "interfaceName": "ozero-fptn", "linkIndex": 43}
        states = {PARENT: ur, OTHER: fptn}
        addresses = {"ozero-urnet": set(), "ozero-fptn": set()}
        request = ["ozero-urnet", "ozero-fptn"]
        with mock.patch.object(helper, "read_state", side_effect=states.get), \
                mock.patch.object(helper, "active_interface", return_value=True), \
                mock.patch.object(helper, "tunnel_link_index",
                                  side_effect={"ozero-urnet": 44, "ozero-fptn": 43}.get), \
                mock.patch.object(helper, "bridge_ipv6_link_addresses", side_effect=lambda name, _: addresses[name]):
            self.assertEqual([], helper.bridge_probe_descriptors(policy, request))
            ur["addresses"].append("fd64::2/128")
            with self.assertRaisesRegex(helper.HelperError, "IPv6 address"):
                helper.bridge_probe_descriptors(policy, request)
            addresses["ozero-urnet"] = {ipaddress.ip_interface("fd64::2/128")}
            self.assertEqual([record(0, "ozero-urnet", 44)], helper.bridge_probe_descriptors(policy, request))
            ur["uid"] = 1001
            with self.assertRaisesRegex(helper.HelperError, "not active"):
                helper.bridge_probe_descriptors(policy, request)
            ur["uid"] = 1000
            with self.assertRaisesRegex(helper.HelperError, "ambiguous"):
                helper.bridge_probe_descriptors(policy, ["ozero-unowned"])
            del states[OTHER]
            with self.assertRaisesRegex(helper.HelperError, "unavailable"):
                helper.bridge_probe_descriptors(policy, request)

        kernel = FakeKernel()
        state = route_state()
        with kernel.patches(), mock.patch.object(helper, "tunnel_link_matches", side_effect=[True, False]):
            with self.assertRaisesRegex(helper.HelperError, "changed during setup"):
                helper.prepare_bridge_probe_lookups(state, {}, INTERFACE)
        self.assertEqual(1, state["bridgeProbeLookups"][0]["applied"])
        self.assertEqual([helper.bridge_probe_route_command(record(), "guard", "add")], kernel.commands)
        self.assertEqual(state, kernel.journal)
        with kernel.patches():
            helper.cleanup_bridge_probe_lookups(state)
        self.assertFalse(any(kernel.routes.values()))

    def test_descriptors_require_the_original_full_family_and_a_ready_owned_ipv6_address(self):
        policy = {"uid": 1000, "addresses": ["10.89.0.1/30", "fd89::1/126"], "parentUuids": [PARENT, OTHER]}
        warp = {"uuid": PARENT, "uid": 1000, "phase": "active", "mode": "warp", "interfaceName": INTERFACE,
                "linkIndex": 42, "egressFamilies": [4, 6], "plan": {"egressOnly": True,
                                                                 "addresses": ["10.64.0.2/32", "fd64::2/128"]}}
        fptn = {"uuid": OTHER, "uid": 1000, "phase": "active", "mode": "fptn-tun",
                "interfaceName": "ozero-fptn", "linkIndex": 43}
        addresses = {INTERFACE: {ipaddress.ip_interface("fd64::2/128")},
                     "ozero-fptn": {ipaddress.ip_interface("fd77::2/126")}}
        with mock.patch.object(helper, "read_state", side_effect={PARENT: warp, OTHER: fptn}.get), \
                mock.patch.object(helper, "active_interface", return_value=True), \
                mock.patch.object(helper, "tunnel_link_index", side_effect={INTERFACE: 42, "ozero-fptn": 43}.get), \
                mock.patch.object(helper, "bridge_ipv6_link_addresses", side_effect=lambda name, _: addresses[name]):
            requested = [INTERFACE, "ozero-fptn"]
            self.assertEqual([record(), record(1, "ozero-fptn", 43, OTHER)],
                             helper.bridge_probe_descriptors(policy, requested))
            for index in (None, 999):
                fptn["linkIndex"] = index
                with self.assertRaisesRegex(helper.HelperError, "original.*identity|identity.*changed"):
                    helper.bridge_probe_descriptors(policy, requested)
            fptn["linkIndex"] = 43
            warp["egressFamilies"] = [4]
            self.assertEqual([record(1, "ozero-fptn", 43, OTHER)],
                             helper.bridge_probe_descriptors(policy, requested))
            warp["egressFamilies"] = [4, 6]
            addresses[INTERFACE] = set()
            with self.assertRaisesRegex(helper.HelperError, "IPv6 address"):
                helper.bridge_probe_descriptors(policy, requested)
            self.assertEqual([], helper.bridge_probe_descriptors(dict(policy, addresses=["10.89.0.1/30"]), requested))


if __name__ == "__main__":
    unittest.main()
