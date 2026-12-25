import unittest
from unittest import mock

from desktop.tests.helper_source_module import load_helper_with_sources


helper = load_helper_with_sources(module_name="helper_handoff_boundaries")
VPN_ID = "12345678-1234-4234-8234-123456789abc"


class HandoffIdentityTest(unittest.TestCase):
    def test_incomplete_or_mismatched_unit_records_are_rejected(self):
        for validator, record, message in (
            (helper.validate_systemd_vpn_handoff, {"device": "tun0"}, "lease is invalid"),
            (helper.validate_wgquick_handoff, None, "lease is invalid"),
            (helper.validate_systemd_vpn_handoff,
             {"unit": "wg-quick@wg0.service", "device": "wg1"}, "identity is invalid"),
            (helper.validate_systemd_vpn_handoff,
             {"unit": "openvpn-client@vpn.service", "device": "tun/0"}, "interface name is invalid"),
        ):
            with self.subTest(record=record), self.assertRaisesRegex(helper.HelperError, message):
                validator(record)

    def test_invalid_device_is_rejected_before_inspection(self):
        with mock.patch.object(helper, "active_network_manager_vpns") as active, \
                mock.patch.object(helper, "query_ip_json") as query:
            for device in (None, "tun/0", "x" * 16):
                with self.subTest(device=device):
                    self.assertIsNone(helper.network_manager_vpn_for_device(device))
                    self.assertIsNone(helper.describe_tunnel_device(100, device))
            active.assert_not_called()
            query.assert_not_called()

    def test_disconnect_requires_bounded_output_and_confirmed_removal(self):
        active = [(VPN_ID, "vpn", "tun0")]
        for stderr, message in ((b"x" * 9, "excessive"), (b"", "still active")):
            result = mock.Mock(returncode=0, stdout=b"", stderr=stderr)
            with self.subTest(message=message), mock.patch.object(helper, "MAX_IP_OUTPUT_BYTES", 8), \
                    mock.patch.object(helper, "active_network_manager_vpns", return_value=active), \
                    mock.patch.object(helper, "network_manager_vpn_by_address", return_value=active[0]), \
                    mock.patch.object(helper.subprocess, "run", return_value=result) as run:
                with self.assertRaisesRegex(helper.HelperError, message):
                    helper.disconnect_network_manager_vpn(VPN_ID, "tun0", "vpn")
                self.assertEqual(run.call_args.args[0], [helper.NMCLI_PATH, "connection", "down", "uuid", VPN_ID])

    def test_disconnect_refuses_changed_connection_type(self):
        with mock.patch.object(helper, "active_network_manager_vpns", return_value=[(VPN_ID, "wireguard", "tun0")]), \
                mock.patch.object(helper.subprocess, "run") as run:
            with self.assertRaisesRegex(helper.HelperError, "changed before handover"):
                helper.disconnect_network_manager_vpn(VPN_ID, "tun0", "vpn")
            run.assert_not_called()

    def test_restoration_rejects_changed_connection_type(self):
        state = {"handoffConnections": [{"uuid": VPN_ID, "type": "vpn", "device": "tun0"}]}
        with mock.patch.object(helper, "active_network_manager_vpns", return_value=[(VPN_ID, "wireguard", "tun1")]), \
                mock.patch.object(helper.subprocess, "run") as run:
            with self.assertRaisesRegex(helper.HelperError, "identity changed"):
                helper.restore_network_manager_vpns(state)
            run.assert_not_called()


class RouteInspectionTest(unittest.TestCase):
    def test_bridge_query_rejects_untrusted_responses(self):
        for output, message in ((b" " * 17, "excessive"), (b"[null]", "shape"), (b"{}", "shape"),
                                (b"\xff", "invalid route JSON")):
            result = mock.Mock(returncode=0, stdout=output, stderr=b"")
            with self.subTest(output=output), mock.patch.object(helper, "MAX_IP_OUTPUT_BYTES", 16), \
                    mock.patch.object(helper.subprocess, "run", return_value=result):
                with self.assertRaisesRegex(helper.HelperError, message):
                    helper.bridge_route_table_routes(100, 6)

    def test_inline_mark_masks_and_invalid_marks(self):
        self.assertTrue(helper.rule_matches_tgwss_mark({"fwmark": "0/0"}))
        self.assertFalse(helper.rule_matches_tgwss_mark({"fwmark": f"{helper.TGWSS_FWMARK ^ 1}/1"}))
        for value in (False, 1.5, "1/0x100000000", "1/bad"):
            with self.subTest(value=value), self.assertRaisesRegex(helper.HelperError, "could not be inspected"):
                helper.rule_matches_tgwss_mark({"fwmark": value})

    def test_local_rule_with_selector_is_not_standard(self):
        rule = {"table": "local", "priority": 0, "src": "all", "iif": "tun0"}
        self.assertFalse(helper.is_standard_local_rule(rule, 0))

    def test_explicit_default_prefixes_compete_only_in_matching_family(self):
        for destination, family, other in (("::/0", 6, 4), ("0.0.0.0/0", 4, 6)):
            with self.subTest(destination=destination):
                route = {"dst": destination}
                self.assertTrue(helper.route_matches_competing_tunnel_destination(route, family))
                self.assertFalse(helper.route_matches_competing_tunnel_destination(route, other))

    def test_local_route_type_prefix_does_not_hide_conflict(self):
        address = next(iter(helper.TGWSS_SOCKS_IPS))
        routes = [{"type": "local", "dst": "local " + address}]
        with mock.patch.object(helper, "query_ip_json", return_value=routes):
            with self.assertRaisesRegex(helper.HelperError, "overlaps"):
                helper.validate_tgwss_local_routes()

    def test_incomplete_address_records_cannot_prove_tun_readiness(self):
        link = {"linkinfo": {"info_kind": "tun"}, "flags": ["UP"], "mtu": 1280}
        plan = {"mtu": 1280, "addresses": ["192.0.2.1/24"]}
        for info in (None, {"local": "192.0.2.1"}, [None, {"local": 1}, {"local": "invalid"}]):
            with self.subTest(info=info), mock.patch.object(
                helper, "query_ip_json", side_effect=[[link], [{"addr_info": info}]]
            ):
                with self.assertRaisesRegex(helper.HelperError, "do not match"):
                    helper.ensure_tun_interface("tun0", plan)

    def test_nonzero_suppression_cannot_be_treated_as_an_inactive_default_lookup(self):
        with mock.patch.object(helper, "query_ip_json") as query:
            self.assertFalse(helper.inactive_early_lookup({"table": "main", "suppress_prefixlen": 1}, 4))
            query.assert_not_called()

    def test_suppress_zero_accepts_lan_but_rejects_foreign_full_tunnel_prefix(self):
        rule = {"table": "main", "suppress_prefixlen": 0}
        with mock.patch.object(helper, "query_ip_json", return_value=[
            {"dst": "default", "dev": "eth0"},
            {"dst": "192.168.1.0/24", "dev": "eth0", "scope": "link"},
        ]), mock.patch.object(helper, "describe_tunnel_device", return_value=None):
            self.assertFalse(helper.inactive_early_lookup(rule, 4))
            self.assertTrue(helper.inactive_early_lookup(rule, 4, allow_routed=True))
        with mock.patch.object(helper, "query_ip_json", return_value=[
            {"dst": "0.0.0.0/1", "dev": "wg0"},
        ]), mock.patch.object(helper, "describe_tunnel_device", return_value=(52, "wg0", "wireguard")):
            self.assertFalse(helper.inactive_early_lookup(rule, 4))

    def test_gateway_lan_is_admitted_only_with_an_early_capture(self):
        rule = {"table": "main", "suppress_prefixlen": 0}
        routes = [{"dst": "192.168.2.0/24", "dev": "eth0", "gateway": "192.168.1.1"}]
        with mock.patch.object(helper, "query_ip_json", return_value=routes), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=None):
            self.assertFalse(helper.inactive_early_lookup(rule, 4))
            self.assertTrue(helper.inactive_early_lookup(rule, 4, allow_routed=True))
        for gateway in ("invalid", "2001:db8::1", None):
            with self.subTest(gateway=gateway), \
                    mock.patch.object(helper, "query_ip_json", return_value=[dict(routes[0], gateway=gateway)]):
                self.assertFalse(helper.inactive_early_lookup(rule, 4, allow_routed=True))

    def test_lan_and_cgnat_gateway_routes_are_admitted_only_on_verified_non_tunnels(self):
        rule = {"table": "main", "suppress_prefixlen": 0}
        routes = [
            {"dst": "192.168.2.0/24", "dev": "eth0", "gateway": "192.168.1.1"},
            {"dst": "100.64.0.0/10", "dev": "eth0", "gateway": "192.168.1.1"},
        ]
        with mock.patch.object(helper, "query_ip_json", return_value=routes), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=None):
            self.assertTrue(helper.inactive_early_lookup(rule, 4, allow_routed=True))
        with mock.patch.object(helper, "query_ip_json", return_value=routes), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=("main", "eth0", "owner")):
            self.assertFalse(helper.inactive_early_lookup(rule, 4, allow_routed=True))
        for via in (
            {"family": "inet", "addr": "192.168.1.1", "unexpected": True},
            {"family": "inet6", "addr": "192.168.1.1"},
            {"family": "inet", "addr": "not-an-address"},
        ):
            malformed = [{"dst": "192.168.2.0/24", "dev": "eth0", "via": via}]
            with self.subTest(via=via), \
                    mock.patch.object(helper, "query_ip_json", return_value=malformed), \
                    mock.patch.object(helper, "describe_tunnel_device", return_value=None):
                self.assertFalse(helper.inactive_early_lookup(rule, 4, allow_routed=True))
        valid_cross_family = [{"dst": "192.168.2.0/24", "dev": "eth0",
                               "via": {"family": "inet", "addr": "192.168.1.1"}}]
        with mock.patch.object(helper, "query_ip_json", return_value=valid_cross_family), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=None):
            self.assertTrue(helper.inactive_early_lookup(rule, 4, allow_routed=True))

    def test_tailscale_socket_mark_rules_are_exact_and_do_not_request_early_capture(self):
        rules = (
            {"priority": 5210, "src": "all", "fwmark": "0x80000/0xff0000", "table": "main", "protocol": "boot"},
            {"priority": 5230, "src": "all", "fwmark": 524288, "fwmask": 16711680, "table": "default"},
            {"priority": 5250, "src": "all", "fwmark": "524288", "fwmask": "16711680", "action": "unreachable"},
        )
        with mock.patch.object(helper, "query_ip_json") as query:
            for rule in rules:
                self.assertTrue(helper.tailscale_fwmark_rule(rule))
                self.assertTrue(helper.inactive_early_lookup(rule, 4, allow_routed=True))
                self.assertTrue(helper.inert_early_control_flow(rule, rule["priority"]))
            numeric_unreachable = dict(rules[2], action="7")
            self.assertTrue(helper.tailscale_fwmark_rule(numeric_unreachable))
            self.assertTrue(helper.inactive_early_lookup(numeric_unreachable, 4, allow_routed=True))
            self.assertTrue(helper.inert_early_control_flow(numeric_unreachable, 5250))
            query.assert_not_called()
        for invalid in (
            dict(rules[0], fwmark="0x80000/0xff0000_"),
            dict(rules[0], fwmark="0x80000+", fwmask=16711680),
            dict(rules[0], fwmask=16777215),
            dict(rules[0], uidrange="1000-1000"),
            dict(rules[0], table="52"),
            dict(rules[2], action="blackhole"),
            dict(rules[2], action="blackhole", type="unreachable"),
            dict(rules[2], action="6"),
            dict(rules[2], action="8"),
        ):
            with self.subTest(invalid=invalid):
                self.assertFalse(helper.tailscale_fwmark_rule(invalid))

    def test_tailscale_table_accepts_only_mesh_prefixes_in_each_family(self):
        self.assertTrue(helper.tailscale_only_routes([{"dst": "100.64.0.0/10", "dev": "tailscale0"}], 4))
        self.assertTrue(helper.tailscale_only_routes([{"dst": "fd7a:115c:a1e0::/48", "dev": "tailscale0"}], 6))
        for family, destination in ((4, "0.0.0.0/0"), (4, "192.168.1.0/24"), (6, "::/0"),
                                   (6, "fd00::/8")):
            with self.subTest(family=family, destination=destination):
                self.assertFalse(helper.tailscale_only_routes([{"dst": destination}], family))

    def test_unmarked_tailscale_table_is_verified_for_both_families_and_aliases(self):
        rule = {"priority": 5270, "src": "all", "table": "52"}
        for family, routes in (
            (4, [{"dst": "100.64.0.0/10", "dev": "tailscale0"}]),
            (6, [{"dst": "fd7a:115c:a1e0::/48", "dev": "tailscale0"}]),
        ):
            with self.subTest(family=family), mock.patch.object(helper, "query_ip_json", return_value=routes) as query:
                self.assertTrue(helper.tailscale_mesh_lookup(rule, family))
                self.assertFalse(helper.inactive_early_lookup(rule, family, allow_routed=True))
                self.assertEqual(["-" + str(family), "route", "show", "table", "52"], query.call_args.args[0])
        with mock.patch.object(helper, "query_ip_json") as query:
            self.assertFalse(helper.tailscale_mesh_lookup(
                {"priority": 5270, "src": "all", "table": "tailscale"}, 4,
            ))
            self.assertFalse(helper.tailscale_mesh_lookup(
                {"priority": 5270, "src": "all", "not": None, "table": 52}, 4,
            ))
            query.assert_not_called()

    def test_tailscale_5200_requires_exact_inverted_mark_and_mask(self):
        rule = {"priority": 5200, "not": True, "fwmark": "0x80000/0xff0000", "table": 52}
        routes = [{"dst": "100.64.0.0/10", "dev": "tailscale0"}]
        with mock.patch.object(helper, "query_ip_json", return_value=routes):
            self.assertTrue(helper.tailscale_mesh_lookup(rule, 4))
            self.assertTrue(helper.tailscale_mesh_lookup(dict(rule, **{"not": None}), 4))
        for invalid in (
            dict(rule, fwmark="0x40000/0xff0000"),
            dict(rule, fwmark="0x80000/0xffff00"),
            dict(rule, fwmark="0x80000/0xff0000", fwmask="0xffffff"),
            dict(rule, fwmark="0x80000+"),
            dict(rule, **{"not": False}),
            dict(rule, **{"not": 1}),
            dict(rule, fwmark="0x80000/0xff0000", uidrange="1000-1000"),
        ):
            with self.subTest(invalid=invalid), mock.patch.object(helper, "query_ip_json", return_value=routes):
                self.assertFalse(helper.tailscale_mesh_lookup(invalid, 4))
        absent_not = dict(rule)
        absent_not.pop("not")
        with mock.patch.object(helper, "query_ip_json", return_value=routes):
            self.assertFalse(helper.tailscale_mesh_lookup(absent_not, 4))

    def test_tailscale_rule_exceptions_do_not_accept_marked_5270_or_generic_table_52_rules(self):
        marked = {"priority": 5270, "fwmark": "0x80000/0xff0000", "table": 52}
        generic = {"priority": 5260, "fwmark": "0x40000", "table": 52}
        routes = [{"dst": "100.64.0.0/10", "dev": "tailscale0"}]
        with mock.patch.object(helper, "query_ip_json", return_value=routes):
            self.assertFalse(helper.tailscale_mesh_lookup(marked, 4))
            self.assertFalse(helper.inactive_early_lookup(marked, 4, allow_routed=True))
            self.assertFalse(helper.inactive_early_lookup(generic, 4, allow_routed=True))

    def test_tailscale_table_alias_uses_a_matching_numeric_rule_snapshot(self):
        alias = {"priority": 5270, "src": "all", "table": "tailscale"}
        numeric = dict(alias, table=52)
        with mock.patch.object(helper, "query_ip_json", return_value=[numeric]) as query:
            self.assertEqual([numeric], helper.resolve_numeric_route_table_aliases(4, [alias]))
        self.assertEqual(["-N", "-4", "rule", "show"], query.call_args.args[0])
        for replacement in (
            [dict(numeric, fwmark="0x80000")],
            [dict(alias)],
            [],
        ):
            with self.subTest(replacement=replacement), \
                    mock.patch.object(helper, "query_ip_json", return_value=replacement), \
                    self.assertRaises(helper.HelperError):
                helper.resolve_numeric_route_table_aliases(4, [alias])

    def test_suppress_zero_fails_closed_on_malformed_or_unsafe_routes(self):
        rule = {"table": "main", "suppress_prefixlen": 0}
        for routes in (
            None,
            [{"dst": "192.168.1.0/24"}],
            [{"dst": "192.168.1.0/24", "dev": "eth0", "via": {"family": "inet", "addr": 1}}],
            [{"dst": "192.168.1.0/24", "dev": "eth0", "nexthops": []}],
            [{"dst": "192.168.1.0/24", "dev": "eth0", "type": "blackhole"}],
            [{"dst": "192.168.1.0/24", "dev": "eth0"}, {"dst": "::/32", "dev": "eth0"}],
            [{"dst": "0.0.0.0/1", "dev": "wg0"}],
            [{"dst": "198.51.100.0/24", "dev": "eth0"}],
        ):
            with self.subTest(routes=routes), \
                    mock.patch.object(helper, "query_ip_json", return_value=routes), \
                    mock.patch.object(helper, "describe_tunnel_device", return_value=None):
                self.assertFalse(helper.inactive_early_lookup(rule, 4, allow_routed=True))

    def test_suppress_zero_accepts_ipv6_link_local_and_suppressed_numeric_default(self):
        rule = {"table": "main", "suppress_prefixlen": 0}
        with mock.patch.object(helper, "query_ip_json", return_value=[
            {"dst": "::/0", "gateway": "fe80::1"}, {"dst": "fe80::/64", "dev": "eth0"},
        ]), mock.patch.object(helper, "describe_tunnel_device", return_value=None):
            self.assertFalse(helper.inactive_early_lookup(rule, 6))
            self.assertTrue(helper.inactive_early_lookup(rule, 6, allow_routed=True))
        with mock.patch.object(helper, "query_ip_json", return_value=[
            {"dst": "0.0.0.0/0", "gateway": "192.168.1.1", "dev": "eth0"},
        ]):
            self.assertTrue(helper.inactive_early_lookup(rule, 4))

    def test_suppressed_lan_must_have_a_verifiable_non_tunnel_device(self):
        rule = {"table": "main", "suppress_prefixlen": 0}
        lan = [{"dst": "192.168.1.0/24", "dev": "eth0"}]
        for link in ([], [{"ifname": "other"}], helper.HelperError("netlink error"),
                     [{"ifname": "eth0", "linkinfo": {"info_kind": "wireguard"}}]):
            with self.subTest(link=link), mock.patch.object(helper, "query_ip_json", side_effect=[lan, link]), \
                    mock.patch.object(helper, "find_tunnel_fd_owner", return_value=None):
                self.assertFalse(helper.inactive_early_lookup(rule, 4, allow_routed=True))

    def test_cgnat_requires_every_destination_to_be_inside_shared_address_space(self):
        route = {"dst": "100.65.10.2", "dev": "tailscale0"}
        self.assertTrue(helper.cgnat_only_routes([route], 4))
        for unsafe in ("default", "0.0.0.0/1", "198.18.0.0/15", "192.0.2.0/24", "::1", "broken"):
            with self.subTest(destination=unsafe):
                routes = [route, {"dev": "tailscale0", "dst": unsafe}]
                self.assertFalse(helper.cgnat_only_routes(routes, 4))
                with mock.patch.object(helper, "query_ip_json", return_value=routes), \
                        mock.patch.object(helper, "describe_tunnel_device", return_value=("52", "tailscale0", None)):
                    self.assertIsNotNone(helper.describe_conflicting_tunnel({"table": 52}, 4))

    def test_nonstandard_inverted_tailscale_lookup_needs_cgnat_snapshot_and_early_guard(self):
        rule = {
            "priority": 9000, "not": True, "fwmark": "0x80000/0xff0000", "table": 52,
        }
        routes = [{"dst": "100.64.0.0/10", "dev": "tailscale0"}]
        with mock.patch.object(helper, "query_ip_json", return_value=routes):
            self.assertFalse(helper.inactive_early_lookup(rule, 4))
            self.assertTrue(helper.inactive_early_lookup(rule, 4, allow_routed=True))
            self.assertTrue(helper.inactive_early_lookup(dict(rule, **{"not": None}), 4, allow_routed=True))
        for invalid in (
            dict(rule, priority=5200, fwmark="0x40000/0xff0000"),
            dict(rule, priority=5270),
            dict(rule, fwmark="0x40000/0xff0000"),
            dict(rule, fwmask="0xffffff"),
            dict(rule, **{"not": False}),
            dict(rule, **{"not": 1}),
        ):
            with self.subTest(invalid=invalid), mock.patch.object(helper, "query_ip_json", return_value=routes):
                self.assertFalse(helper.inactive_early_lookup(invalid, 4, allow_routed=True))
        absent_not = dict(rule)
        absent_not.pop("not")
        with mock.patch.object(helper, "query_ip_json", return_value=routes):
            self.assertFalse(helper.inactive_early_lookup(absent_not, 4, allow_routed=True))
        with mock.patch.object(helper, "query_ip_json", return_value=[{"dst": "default", "dev": "tailscale0"}]):
            self.assertFalse(helper.inactive_early_lookup(rule, 4, allow_routed=True))

    def test_nonempty_ipv6_early_lookup_table_is_not_inert(self):
        with mock.patch.object(helper, "query_ip_json", return_value=[
            {"dst": "fe80::/64", "dev": "eth0"},
        ]):
            self.assertFalse(helper.inactive_early_lookup({"table": 52}, 6))

    def test_malformed_routes_do_not_identify_a_conflicting_device(self):
        for routes in ({"dev": "tun0"}, [None, "tun0", {"dev": "bad/name"}]):
            with self.subTest(routes=routes), mock.patch.object(helper, "query_ip_json", return_value=routes) as query:
                self.assertIsNone(helper.describe_conflicting_tunnel({"table": 100}, 4))
                query.assert_called_once_with(["-4", "route", "show", "table", "100"], allow_missing=True)

    def test_bridge_query_returns_valid_routes_unchanged(self):
        result = mock.Mock(returncode=0, stdout=b'[{"dev":"tun0"}]', stderr=b"")
        with mock.patch.object(helper.subprocess, "run", return_value=result):
            self.assertEqual(helper.bridge_route_table_routes(100, 4), [{"dev": "tun0"}])
