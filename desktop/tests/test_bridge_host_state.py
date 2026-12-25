"""Synthetic owner and sysctl lifecycle checks; never alter the running host."""
import io
import json
import unittest
from unittest import mock

from test_singbox_run_mode import helper


ROUTE_ID = "87654321-4321-4321-8321-cba987654321"


def route_state(tables=None):
    return {"uuid": ROUTE_ID, "plan": {"bridgeRouteTables": tables or [20300]},
            "bridgeReturnGuards": True,
            "bridgeHostState": {"phase": "mutating", "sysctls": [{"kind": "ipv4Forward", "original": 1},
                                           {"kind": "ipv6Forward", "name": "all", "original": 1}]}}


class FakeForwarding:
    def __init__(self):
        self.values = {
            "/proc/sys/net/ipv4/ip_forward": 0,
            "/proc/sys/net/ipv4/conf/all/accept_redirects": 0,
            "/proc/sys/net/ipv4/conf/default/forwarding": 1,
            "/proc/sys/net/ipv4/conf/lo/forwarding": 0,
            "/proc/sys/net/ipv4/conf/eth0/forwarding": 1,
            "/proc/sys/net/ipv6/conf/all/forwarding": 0,
            "/proc/sys/net/ipv6/conf/default/forwarding": 1,
            "/proc/sys/net/ipv6/conf/default/accept_ra": 1,
            "/proc/sys/net/ipv6/conf/lo/forwarding": 0,
            "/proc/sys/net/ipv6/conf/lo/accept_ra": 0,
            "/proc/sys/net/ipv6/conf/eth0/forwarding": 1,
            "/proc/sys/net/ipv6/conf/eth0/accept_ra": 1,
        }
        self.indices = {"lo": 1, "eth0": 8}
        self.writes = []

    def open(self, path, mode, encoding):
        if mode == "r":
            return io.StringIO(str(self.values[path]))
        owner = self

        class Writer(io.StringIO):
            def close(self):
                if self.closed:
                    return
                value = int(self.getvalue())
                owner.values[path] = value
                owner.writes.append((path, value))
                family = ("ipv4" if path.endswith("/ip_forward") else
                          "ipv6" if path.endswith("/all/forwarding") else None)
                if family is not None:
                    for key in owner.values:
                        if "/" + family + "/" in key and key.endswith("/forwarding"):
                            owner.values[key] = value
                    if family == "ipv4":
                        owner.values["/proc/sys/net/ipv4/conf/all/accept_redirects"] = 1 - value
                super().close()

        return Writer()


class BridgeHostStateTest(unittest.TestCase):
    def test_forwarding_journal_restores_original_mixed_link_state_after_crash(self):
        proc = FakeForwarding()
        before = dict(proc.values)
        with mock.patch.object(helper, "open", create=True, side_effect=proc.open), \
                mock.patch.object(helper.os, "listdir", return_value=["all", "default", "lo", "eth0"]), \
                mock.patch.object(helper.socket, "if_nametoindex", side_effect=proc.indices.__getitem__):
            host = dict(helper.capture_bridge_forwarding(), phase="mutating")
            state = dict(route_state(), bridgeHostState=host)
            helper.apply_bridge_forwarding(host)
            self.assertEqual([
                ("/proc/sys/net/ipv6/conf/default/accept_ra", 2),
                ("/proc/sys/net/ipv6/conf/eth0/accept_ra", 2),
                ("/proc/sys/net/ipv4/ip_forward", 1),
                ("/proc/sys/net/ipv6/conf/all/forwarding", 1),
            ], proc.writes)
            helper.require_bridge_forwarding(host)
            with mock.patch.object(helper, "write_state"):
                helper.restore_bridge_forwarding(state)
            self.assertEqual(before, proc.values)
            with mock.patch.object(helper, "write_state"):
                helper.restore_bridge_forwarding(state)
            self.assertEqual(before, proc.values)
            # Original link is gone; never write its RA setting into a reused name.
            state["bridgeHostState"] = host
            helper.apply_bridge_forwarding(host)
            proc.indices["eth0"] = 99
            proc.values["/proc/sys/net/ipv6/conf/eth0/accept_ra"] = 2
            with mock.patch.object(helper, "write_state"):
                helper.restore_bridge_forwarding(state)
            self.assertEqual(2, proc.values["/proc/sys/net/ipv6/conf/eth0/accept_ra"])

    def test_preexisting_forwarding_is_not_changed_or_reapplied_after_external_drift(self):
        proc = FakeForwarding()
        proc.values["/proc/sys/net/ipv4/ip_forward"] = 1
        proc.values["/proc/sys/net/ipv6/conf/all/forwarding"] = 1
        with mock.patch.object(helper, "open", create=True, side_effect=proc.open):
            host = dict(helper.capture_bridge_forwarding(), phase="mutating")
            state = dict(route_state(), bridgeHostState=host)
            helper.apply_bridge_forwarding(host)
            self.assertEqual([], proc.writes)
            proc.values["/proc/sys/net/ipv4/ip_forward"] = 0
            with self.assertRaisesRegex(helper.HelperError, "changed"):
                helper.require_bridge_forwarding(host)
            with mock.patch.object(helper, "write_state"):
                helper.restore_bridge_forwarding(state)
            self.assertEqual([], proc.writes)

    def test_external_change_between_journal_and_apply_is_not_rolled_back(self):
        proc = FakeForwarding()
        state = route_state()
        del state["bridgeHostState"]
        def journal(value):
            if value["bridgeHostState"]["phase"] == "mutating":
                proc.values["/proc/sys/net/ipv6/conf/all/forwarding"] = 1
        with mock.patch.object(helper, "open", create=True, side_effect=proc.open), \
                mock.patch.object(helper.os, "listdir", return_value=["all", "default", "lo", "eth0"]), \
                mock.patch.object(helper.socket, "if_nametoindex", side_effect=proc.indices.__getitem__), \
                mock.patch.object(helper, "require_retained_bridge_return_guards"), \
                mock.patch.object(helper, "require_bridge_names_unused"), \
                mock.patch.object(helper, "bridge_nft_handles", return_value={}), \
                mock.patch.object(helper, "write_state", side_effect=journal), \
                mock.patch.object(helper, "cleanup_bridge_nft") as cleanup:
            with self.assertRaisesRegex(helper.HelperError, "changed before setup"):
                helper.prepare_bridge_host_state(state)
            self.assertEqual("captured", state["bridgeHostState"]["phase"])
            helper.cleanup_bridge_host_state(state)
            cleanup.assert_not_called()
        self.assertEqual([], proc.writes)
        self.assertEqual(1, proc.values["/proc/sys/net/ipv6/conf/all/forwarding"])

    def test_captured_only_and_interrupted_restore_preserve_external_per_link_drift(self):
        proc = FakeForwarding()
        before = dict(proc.values)
        with mock.patch.object(helper, "open", create=True, side_effect=proc.open), \
                mock.patch.object(helper.os, "listdir", return_value=["all", "default", "lo", "eth0"]), \
                mock.patch.object(helper.socket, "if_nametoindex", side_effect=proc.indices.__getitem__), \
                mock.patch.object(helper, "write_state"):
            host = helper.capture_bridge_forwarding()
            state = dict(route_state(), bridgeHostState=host)
            helper.restore_bridge_forwarding(state)
            self.assertEqual([], proc.writes)
            state["bridgeHostState"] = dict(host, phase="mutating")
            helper.apply_bridge_forwarding(state["bridgeHostState"])
            # An administrator disables forwarding on eth0 during the session.
            proc.values["/proc/sys/net/ipv6/conf/eth0/forwarding"] = 0
            proc.values["/proc/sys/net/ipv4/conf/eth0/forwarding"] = 0
            proc.values["/proc/sys/net/ipv4/conf/all/accept_redirects"] = 1
            original_write = helper.write_bridge_sysctl
            def stop_after_global(record, value, **kwargs):
                original_write(record, value, **kwargs)
                if record.get("name") == "all":
                    raise RuntimeError("process interrupted")
            with mock.patch.object(helper, "write_bridge_sysctl", side_effect=stop_after_global):
                with self.assertRaisesRegex(RuntimeError, "interrupted"):
                    helper.restore_bridge_forwarding(state)
            self.assertEqual("restoring", state["bridgeHostState"]["phase"])
            self.assertEqual(["ipv4LinkForward:default", "ipv6Forward:default"],
                             state["bridgeHostState"]["restoreLinks"])
            self.assertFalse(state["bridgeHostState"]["restoreRedirects"])
            self.assertEqual(0, proc.values["/proc/sys/net/ipv6/conf/default/forwarding"])
            helper.restore_bridge_forwarding(state)
            self.assertEqual("restored", state["bridgeHostState"]["phase"])
            before["/proc/sys/net/ipv6/conf/eth0/forwarding"] = 0
            before["/proc/sys/net/ipv4/conf/eth0/forwarding"] = 0
            before["/proc/sys/net/ipv4/conf/all/accept_redirects"] = 1
            self.assertEqual(before, proc.values)

    def test_cleanup_preserves_a_new_foreign_link_and_never_reuses_old_link_identity(self):
        proc = FakeForwarding()
        list_links = lambda _path: ["all", "default"] + list(proc.indices)
        with mock.patch.object(helper, "open", create=True, side_effect=proc.open), \
                mock.patch.object(helper.os, "listdir", side_effect=list_links), \
                mock.patch.object(helper.socket, "if_nametoindex", side_effect=proc.indices.__getitem__), \
                mock.patch.object(helper, "write_state"):
            state = dict(route_state(), bridgeHostState=dict(helper.capture_bridge_forwarding(), phase="mutating"))
            helper.apply_bridge_forwarding(state["bridgeHostState"])
            proc.indices["foreign0"] = 88
            proc.indices["eth0"] = 99
            for family in ("ipv4", "ipv6"):
                proc.values[f"/proc/sys/net/{family}/conf/foreign0/forwarding"] = 1
                proc.values[f"/proc/sys/net/{family}/conf/eth0/forwarding"] = 0
            proc.values["/proc/sys/net/ipv6/conf/eth0/accept_ra"] = 2
            helper.restore_bridge_forwarding(state)
        for family in ("ipv4", "ipv6"):
            self.assertEqual(1, proc.values[f"/proc/sys/net/{family}/conf/foreign0/forwarding"])
            self.assertEqual(0, proc.values[f"/proc/sys/net/{family}/conf/eth0/forwarding"])
        self.assertEqual(2, proc.values["/proc/sys/net/ipv6/conf/eth0/accept_ra"])

    def test_nft_cleanup_targets_only_the_lease_derived_table_handle(self):
        state = route_state()
        owned = "sing-box-" + helper.bridge_name_prefixes(state)[0] + "0"
        foreign = {"table": {"family": "inet", "name": "sing-box-bridge0", "handle": 11}}
        entries = [foreign, {"table": {"family": "inet", "name": owned, "handle": 785}}]
        def response(tables):
            return mock.Mock(returncode=0, stdout=json.dumps({"nftables": tables}).encode())
        with mock.patch.object(helper, "validate_installed_executable"), \
                mock.patch.object(helper, "run_nft", side_effect=[response(entries), response([]),
                                                                  response([foreign])]) as nft:
            helper.cleanup_bridge_nft(state)
        self.assertEqual(["delete", "table", "inet", "handle", "785"], nft.call_args_list[1].args[0])
        with mock.patch.object(helper, "validate_installed_executable"), \
                mock.patch.object(helper, "run_nft", return_value=response(entries + entries[-1:])) as nft:
            with self.assertRaisesRegex(helper.HelperError, "identity"):
                helper.cleanup_bridge_nft(state)
            nft.assert_called_once()

    def test_preparation_journals_sysctls_before_applying_and_rejects_existing_table(self):
        state = route_state()
        host = dict(state.pop("bridgeHostState"), phase="captured")
        events = []
        with mock.patch.object(helper, "require_retained_bridge_return_guards"), \
                mock.patch.object(helper, "require_bridge_names_unused"), \
                mock.patch.object(helper, "bridge_nft_handles", return_value={}), \
                mock.patch.object(helper, "capture_bridge_forwarding", return_value=host), \
                mock.patch.object(helper, "require_original_bridge_forwarding"), \
                mock.patch.object(helper, "write_state", side_effect=lambda value: events.append(("journal", value["bridgeHostState"]))), \
                mock.patch.object(helper, "apply_bridge_forwarding", side_effect=lambda value: events.append(("apply", value))):
            helper.prepare_bridge_host_state(state)
        mutating = dict(host, phase="mutating")
        self.assertEqual([("journal", host), ("journal", mutating), ("apply", mutating)], events)
        del state["bridgeHostState"]
        with mock.patch.object(helper, "require_retained_bridge_return_guards"), \
                mock.patch.object(helper, "require_bridge_names_unused"), \
                mock.patch.object(helper, "bridge_nft_handles", return_value={"occupied": 1}), \
                mock.patch.object(helper, "write_state") as journal, self.assertRaisesRegex(helper.HelperError, "already exists"):
            helper.prepare_bridge_host_state(state)
        journal.assert_not_called()

    def test_preflight_rejects_occupied_owned_names_and_invalid_link_inventory(self):
        state = route_state()
        own = helper.bridge_name_prefixes(state)[0] + "0"
        with mock.patch.object(helper, "query_ip_json", return_value=[{"ifname": "bridge0"}]) as query:
            helper.require_bridge_names_unused(state)
            query.assert_called_once_with(["link", "show"])
        for links, message in (({"ifname": own}, "could not be inspected"),
                               ([{"ifname": 1}], "could not be inspected"),
                               ([{"ifname": own}], "still in use")):
            with mock.patch.object(helper, "query_ip_json", return_value=links), \
                    self.assertRaisesRegex(helper.HelperError, message):
                helper.require_bridge_names_unused(state)
        for names in (["../etc"], [".", "eth0"], [f"eth{i}" for i in range(helper.MAX_BRIDGE_HOST_LINKS + 1)]):
            with mock.patch.object(helper.os, "listdir", return_value=names), \
                    mock.patch.object(helper.socket, "if_nametoindex", return_value=2), \
                    self.assertRaisesRegex(helper.HelperError, "links could not be identified"):
                helper.bridge_forwarding_links("ipv4")
        with mock.patch.object(helper.os, "listdir", return_value=["eth0"]), \
                mock.patch.object(helper.socket, "if_nametoindex", side_effect=OSError("gone")), \
                self.assertRaisesRegex(helper.HelperError, "links could not be identified"):
            helper.bridge_forwarding_links("ipv6")
        with self.assertRaisesRegex(helper.HelperError, "does not match"):
            helper.bridge_config_with_owned_names('{"outbounds":[]}', state)
        with self.assertRaisesRegex(helper.HelperError, "must be stopped"):
            helper.prepare_bridge_host_state(state)

    def test_sysctl_errors_do_not_write_to_a_replaced_interface_or_claim_success(self):
        record = {"kind": "ipv4LinkForward", "name": "eth0", "ifindex": 8}
        with mock.patch.object(helper.socket, "if_nametoindex", side_effect=OSError("gone")), \
                mock.patch.object(helper, "open", create=True) as opened:
            self.assertIsNone(helper.read_bridge_sysctl(record))
            helper.write_bridge_sysctl(record, 0, missing_ok=True)
            with self.assertRaisesRegex(helper.HelperError, "link changed"):
                helper.write_bridge_sysctl(record, 0)
            opened.assert_not_called()
        for raw, message in (("malformed", "could not be inspected"), ("2", "unexpected value")):
            with mock.patch.object(helper, "bridge_sysctl_link_present", return_value=True), \
                    mock.patch.object(helper, "open", create=True, return_value=io.StringIO(raw)), \
                    self.assertRaisesRegex(helper.HelperError, message):
                helper.read_bridge_sysctl(record)
        with mock.patch.object(helper, "bridge_sysctl_link_present", side_effect=[True, False]), \
                mock.patch.object(helper, "open", create=True, side_effect=OSError("gone")):
            self.assertIsNone(helper.read_bridge_sysctl(record))
        with mock.patch.object(helper, "bridge_sysctl_link_present", side_effect=[True, False]), \
                mock.patch.object(helper, "open", create=True, return_value=io.StringIO("1")):
            self.assertIsNone(helper.read_bridge_sysctl(record))
        for missing_ok in (False, True):
            with mock.patch.object(helper, "read_bridge_sysctl", return_value=1), \
                    mock.patch.object(helper, "bridge_sysctl_link_present", return_value=False), \
                    mock.patch.object(helper, "open", create=True, return_value=mock.MagicMock()) as opened:
                if missing_ok:
                    helper.write_bridge_sysctl(record, 0, missing_ok=True)
                else:
                    with self.assertRaisesRegex(helper.HelperError, "link changed"):
                        helper.write_bridge_sysctl(record, 0)
                opened.return_value.__enter__.return_value.write.assert_not_called()
        with mock.patch.object(helper, "read_bridge_sysctl", return_value=1), \
                mock.patch.object(helper, "bridge_sysctl_link_present", return_value=True), \
                mock.patch.object(helper, "open", create=True, side_effect=OSError("denied")), \
                self.assertRaisesRegex(helper.HelperError, "could not be set"):
            helper.write_bridge_sysctl(record, 0)
        with mock.patch.object(helper, "read_bridge_sysctl", side_effect=[1, 1]), \
                mock.patch.object(helper, "bridge_sysctl_link_present", return_value=True), \
                mock.patch.object(helper, "open", create=True, return_value=io.StringIO()), \
                self.assertRaisesRegex(helper.HelperError, "could not be verified"):
            helper.write_bridge_sysctl(record, 0)

    def test_firewall_inspection_and_removal_failure_keeps_host_restore_pending(self):
        state = route_state()
        owned = "sing-box-" + helper.bridge_name_prefixes(state)[0] + "0"
        result = {"nftables": [{"table": {"family": "inet", "name": owned, "handle": 55}}]}
        with mock.patch.object(helper, "validate_installed_executable"):
            for response in (mock.Mock(returncode=2, stdout=b"[]"), mock.Mock(returncode=0, stdout=b'{"nftables":{}}'),
                             mock.Mock(returncode=0, stdout=b'{"nftables":[{"table":{"family":"inet","name":"' +
                                       owned.encode() + b'","handle":true}}]}')):
                with mock.patch.object(helper, "run_nft", return_value=response), \
                        self.assertRaisesRegex(helper.HelperError, "could not be inspected"):
                    helper.bridge_nft_handles(state)
            for rc, message in ((2, "could not be removed"), (0, "remain after cleanup")):
                response = mock.Mock(returncode=0, stdout=json.dumps(result).encode())
                with mock.patch.object(helper, "run_nft", side_effect=[response, mock.Mock(returncode=rc), response]), \
                        mock.patch.object(helper, "require_bridge_names_unused"), \
                        mock.patch.object(helper, "restore_bridge_forwarding") as restore, \
                        self.assertRaisesRegex(helper.HelperError, message):
                    helper.cleanup_bridge_host_state(state)
                restore.assert_not_called()
        with mock.patch.object(helper, "require_bridge_names_unused"), \
                mock.patch.object(helper, "cleanup_bridge_nft"), \
                mock.patch.object(helper, "restore_bridge_forwarding") as restore:
            helper.cleanup_bridge_host_state(state)
        restore.assert_called_once_with(state)

    def test_return_guard_requires_exact_owned_routes_before_stale_resources_are_removed(self):
        state = route_state()
        operations = helper.planned_bridge_return_guards(state["plan"])
        def route_for(operation):
            route = {"dst": operation["value"], "type": "unreachable", "metric": helper.ROUTE_GUARD_METRIC}
            if operation["family"] == 6:
                route["dev"] = "lo"
            return route
        def canonical_route_dump(operation, **kwargs):
            if kwargs.get("local"):
                return []
            route = route_for(operation)
            if not kwargs.get("owned_only"):
                route["protocol"] = "242"
            return [route]
        with mock.patch.object(helper, "bridge_return_routes", side_effect=canonical_route_dump):
            helper.require_retained_bridge_return_guards(state)
        with self.assertRaisesRegex(helper.HelperError, "journal is unavailable"):
            helper.require_retained_bridge_return_guards(dict(state, bridgeReturnGuards=False))
        for routes in ([], [dict(route_for(operations[0]), gateway="192.0.2.9")],
                       [route_for(operations[0]), route_for(operations[0])]):
            with mock.patch.object(helper, "bridge_return_routes", return_value=routes), \
                    self.assertRaisesRegex(helper.HelperError, "guard changed"):
                helper.require_retained_bridge_return_guards(state)
        with mock.patch.object(helper, "bridge_return_routes", side_effect=[[route_for(operations[0])], [], []]), \
                self.assertRaisesRegex(helper.HelperError, "guard changed"):
            helper.require_retained_bridge_return_guards(state)
        with mock.patch.object(helper, "bridge_return_routes", side_effect=[
                [route_for(operations[0])], [route_for(operations[0])],
                [{"type": "local", "dst": operations[0]["value"], "dev": "foreign0"}]]), \
                self.assertRaisesRegex(helper.HelperError, "guard changed"):
            helper.require_retained_bridge_return_guards(state)
        with mock.patch.object(helper, "query_ip_json", return_value={}), \
                self.assertRaisesRegex(helper.HelperError, "could not be inspected"):
            helper.bridge_return_routes(operations[0])
        with self.assertRaisesRegex(helper.HelperError, "journal is unavailable"):
            helper.prepare_retained_bridge_cleanup(state, [])
        with mock.patch.object(helper, "bridge_route_table_routes", return_value=[{"dst": "default"}]), \
                mock.patch.object(helper, "bridge_route_table_rules", return_value=[]), \
                mock.patch.object(helper, "cleanup_bridge_nft"), \
                mock.patch.object(helper, "run_ip"), \
                self.assertRaisesRegex(helper.HelperError, "could not be retired"):
            helper.retire_retained_bridge_resources(state, [(20300, 4, [], [], [])])

    def test_captured_only_reservation_never_deletes_foreign_routes(self):
        state = route_state()
        state["bridgeHostState"]["phase"] = "captured"
        operation = {"kind": "bridge_route_table", "value": 20300}
        with mock.patch.object(helper, "bridge_route_table_routes", return_value=[{"dst": "default"}]), \
                mock.patch.object(helper, "cleanup_bridge_route_table") as cleanup, \
                self.assertRaisesRegex(helper.HelperError, "unstarted Bridge reservation"):
            helper.remove_route_operation(operation, state["plan"], link_index=1, bridge_state=state)
        cleanup.assert_not_called()

    def test_multi_bridge_return_ports_are_bound_to_the_pinned_allocation_order(self):
        state = route_state([20300, 20301])
        self.assertEqual({"192.0.2.1/32", "2001:db8::1/128"}, helper.bridge_return_ports(state["plan"], 20300))
        self.assertEqual({"192.0.2.2/32", "2001:db8::2/128"}, helper.bridge_return_ports(state["plan"], 20301))
        def swapped_rules(table, family):
            index = 20301 - table
            port = str(index + 1)
            return [{"priority": 18001 + (table - 20300) * 2, "src": "all",
                     "dst": "192.0.2." + port if family == 4 else "2001:db8::" + port, "table": "254"}]
        with mock.patch.object(helper, "require_retained_bridge_return_guards"), \
                mock.patch.object(helper, "require_bridge_names_unused"), \
                mock.patch.object(helper, "require_bridge_forwarding"), \
                mock.patch.object(helper, "bridge_route_table_routes", return_value=[]), \
                mock.patch.object(helper, "bridge_route_table_rules", side_effect=swapped_rules), \
                self.assertRaisesRegex(helper.HelperError, "without provable ownership"):
            helper.prepare_retained_bridge_cleanup(state, ["ozero-fptn", "ozero-warp"])

    def test_full_recovery_validates_all_original_protection_before_and_after_retiring(self):
        state = dict(route_state(), applied=[], linkIndex=8)
        policy = {"interfaceName": "ozero-sbox"}
        probe = {"priority": 17990, "src": "all", "dst": "2000::", "iif": "lo", "oif": "ozero-fptn",
                 "table": "20310", "protocol": "243"}
        stale = {"priority": 18000, "iif": "owned"}
        plan = [(20300, 4, [stale], [], []), (20300, 6, [], [], [])]
        for invalid in (False, True):
            events = []
            def guard(family, _applied, _relay, **kwargs):
                events.append(("guard", family, kwargs.get("bridge_rules", [])))
                if invalid and family == 6:
                    raise helper.HelperError("IPv6 guard changed")
            with mock.patch.object(helper, "find_policy_route_guard", return_value=state), \
                    mock.patch.object(helper, "tunnel_link_matches", return_value=True), \
                    mock.patch.object(helper, "ensure_singbox_tun_interface"), \
                    mock.patch.object(helper, "require_retained_dns_guard"), \
                    mock.patch.object(helper, "find_owned_full_warp_relay", return_value=None), \
                    mock.patch.object(helper, "require_retained_bridge_probe_lookups", return_value=[probe]), \
                    mock.patch.object(helper, "prepare_retained_bridge_cleanup", return_value=plan), \
                    mock.patch.object(helper, "require_retained_guard_family", side_effect=guard), \
                    mock.patch.object(helper, "retire_retained_bridge_resources", side_effect=lambda *_: events.append(("retire",))):
                if invalid:
                    with self.assertRaisesRegex(helper.HelperError, "IPv6 guard changed"):
                        helper.require_retained_classifier_guard(policy, 1000, "ozero-fptn")
                    self.assertEqual([("guard", 4, [stale]), ("guard", 6, [probe])], events)
                else:
                    helper.require_retained_classifier_guard(policy, 1000, "ozero-fptn")
                    self.assertEqual([("guard", 4, [stale]), ("guard", 6, [probe]), ("retire",),
                                      ("guard", 4, []), ("guard", 6, [probe])], events)

    def test_recovery_validates_real_rule_shapes_and_identifies_unknown_early_rule_stage(self):
        state = dict(route_state(), applied=[], linkIndex=8)
        policy = {"interfaceName": "ozero-sbox"}
        probe = {"priority": 17990, "src": "all", "dst": "2000::", "iif": "lo", "oif": "ozero-fptn",
                 "table": "20310", "protocol": "243"}
        name = helper.bridge_name_prefixes(state)[0] + "0"
        stale = {
            family: [
                {"priority": 18000, "src": "all", "iif": name, "iif_detached": None, "table": "20300"},
                {"priority": 18001, "src": "all", "dst": "192.0.2.1" if family == 4 else "2001:db8::1",
                 "table": "254"},
            ] for family in helper.FAMILIES
        }
        known = [(20300, family, stale[family], [], []) for family in helper.FAMILIES]
        base_rules = [
            {"priority": 0, "src": "all", "table": "255"},
            {"priority": helper.MARK_PRIORITY, "src": "all", "fwmark": hex(helper.FWMARK), "table": "254"},
            {"priority": helper.TUNNEL_PRIORITY, "src": "all", "table": str(helper.ROUTE_TABLE)},
        ]
        for foreign_stage in (None, "before", "after"):
            retired = False
            def retire(*_):
                nonlocal retired
                retired = True
            def rules(arguments, **_):
                family = int(arguments[1][1:])
                self.assertEqual(["-N", "-" + str(family), "rule", "show"], arguments)
                result = list(base_rules) + ([] if retired else stale[family])
                if family == 6:
                    result.append(probe)
                if family == 6 and foreign_stage == ("after" if retired else "before"):
                    result += [{"priority": 17999, "src": "all", "dst": "2001:db8::999", "table": "254"}]
                return result
            with mock.patch.object(helper, "find_policy_route_guard", return_value=state), \
                    mock.patch.object(helper, "tunnel_link_matches", return_value=True), \
                    mock.patch.object(helper, "ensure_singbox_tun_interface"), \
                    mock.patch.object(helper, "require_retained_dns_guard"), \
                    mock.patch.object(helper, "find_owned_full_warp_relay", return_value=None), \
                    mock.patch.object(helper, "require_retained_bridge_probe_lookups", return_value=[probe]), \
                    mock.patch.object(helper, "prepare_retained_bridge_cleanup", return_value=known), \
                    mock.patch.object(helper, "require_retained_route_table"), \
                    mock.patch.object(helper, "query_ip_json", side_effect=rules), \
                    mock.patch.object(helper, "retire_retained_bridge_resources", side_effect=retire):
                if foreign_stage is None:
                    helper.require_retained_classifier_guard(policy, 1000, "ozero-fptn")
                    self.assertTrue(retired)
                else:
                    with self.assertRaisesRegex(helper.HelperError, "IPv6, priority=17999, table=254") as error:
                        helper.require_retained_classifier_guard(policy, 1000, "ozero-fptn")
                    self.assertIn(f"({foreign_stage} Bridge retirement)", str(error.exception))
                    self.assertNotIn("2001:db8::999", str(error.exception))
                    self.assertEqual(foreign_stage == "after", retired)

    def test_recovery_accepts_only_the_exact_detached_bridge_and_reserved_return_ports(self):
        state = route_state()
        name = helper.bridge_name_prefixes(state)[0] + "0"
        def rules(_, family):
            return [
                {"priority": 18000, "src": "all", "iif": name, "iif_detached": None, "table": "20300"},
                {"priority": 18001, "src": "all", "dst": "192.0.2.1" if family == 4 else "2001:db8::1",
                 "table": "254"},
            ]
        with mock.patch.object(helper, "require_retained_bridge_return_guards"), \
                mock.patch.object(helper, "require_bridge_names_unused"), \
                mock.patch.object(helper, "require_bridge_forwarding"), \
                mock.patch.object(helper.os.path, "exists", return_value=False), \
                mock.patch.object(helper, "bridge_route_table_routes", return_value=[{"dst": "default", "dev": "ozero-fptn"}]), \
                mock.patch.object(helper, "bridge_route_table_rules", side_effect=rules):
            cleanup = helper.prepare_retained_bridge_cleanup(state, ["ozero-fptn"])
        self.assertEqual([4, 6], [part[1] for part in cleanup])
        with mock.patch.object(helper, "cleanup_bridge_nft"), \
                mock.patch.object(helper, "bridge_route_table_routes", return_value=[]), \
                mock.patch.object(helper, "bridge_route_table_rules", return_value=[]), \
                mock.patch.object(helper, "run_ip") as run:
            helper.retire_retained_bridge_resources(state, cleanup)
        self.assertEqual([command for _, _, _, rules_group, routes_group in cleanup
                          for command in rules_group + routes_group], [call.args[0] for call in run.call_args_list])

        for foreign_rules, foreign_routes in (
                ([dict(rules(0, 4)[0], iif="foreign0")], []),
                ([dict(rules(0, 4)[1], dst="192.0.2.200")], []),
                ([{key: value for key, value in rules(0, 4)[0].items() if key != "iif_detached"}], []),
                ([], [{"dst": "default", "dev": "ozero-other"}])):
            with mock.patch.object(helper, "require_retained_bridge_return_guards"), \
                    mock.patch.object(helper, "require_bridge_names_unused"), \
                    mock.patch.object(helper, "require_bridge_forwarding"), \
                    mock.patch.object(helper.os.path, "exists", return_value=False), \
                    mock.patch.object(helper, "bridge_route_table_routes", return_value=foreign_routes), \
                    mock.patch.object(helper, "bridge_route_table_rules", return_value=foreign_rules), \
                    self.assertRaisesRegex(helper.HelperError, "without provable ownership"):
                helper.prepare_retained_bridge_cleanup(state, ["ozero-fptn"])


if __name__ == "__main__":
    unittest.main()
