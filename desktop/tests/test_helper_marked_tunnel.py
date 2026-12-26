import importlib.machinery
import importlib.util
import json
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_marked_tunnel", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)

RULE = {"priority": 9001, "src": "all", "fwmark": "0x2023", "table": 2022}
CHAIN = {"family": "inet", "table": "sing-box", "name": "output_udp_icmp", "type": "route", "hook": "output"}
MARK = {"family": "inet", "table": "sing-box", "chain": "output_udp_icmp",
        "expr": [{"mangle": {"key": {"meta": {"key": "mark"}}, "value": 8227}}]}


class MarkedTunnelTest(unittest.TestCase):
    def observe(self, rule=None, marked=None, entries=None, owners=None, ipv6=None, authoritative=False, ipv4=None):
        if rule is None:
            rule = RULE
        if marked is None:
            marked = [{"dev": "tun0", "table": 2022}]
        if entries is None:
            entries = [{"chain": CHAIN}, {"rule": MARK}]

        def query(arguments):
            if arguments == ["-d", "link", "show"]:
                return [{"ifname": "tun0", "flags": ["UP"], "linkinfo": {"info_kind": "tun"}},
                        {"ifname": "tun1", "flags": ["UP"], "linkinfo": {"info_kind": "tun"}}]
            self.assertEqual("-N", arguments[0])
            arguments = arguments[1:]
            family = arguments[0]
            if arguments[1:3] == ["route", "show"]:
                if family == "-6":
                    return ipv6 or []
                if ipv4 is not None:
                    return ipv4
                return [{"dev": "tun0", "dst": "default", "table": 2022},
                        {"dev": "tun1", "dst": "default", "table": 2024}]
            if arguments[1:3] == ["rule", "show"]:
                return [rule] if family == "-4" else []
            if arguments[1:3] == ["route", "get"]:
                if "mark" in arguments:
                    self.assertEqual(["mark", "0x2023", "uid", "1000"], arguments[4:])
                    return marked(arguments[3]) if callable(marked) else marked
                return [{"dev": "eth0"}] if family == "-4" else [{"dev": "tun1"}]
            raise AssertionError(arguments)

        nft = SimpleNamespace(returncode=0, stdout=json.dumps({"nftables": entries}).encode())
        with (
            mock.patch.object(helper, "query_ip_json", side_effect=query),
            mock.patch.object(helper, "run_nft", return_value=nft) as run_nft,
            mock.patch.object(helper, "tunnel_fd_owners",
                              return_value=owners if owners is not None else [(123, 0, "karingService", 42)]),
            mock.patch.object(helper, "karing_executable_verified", return_value=True),
            mock.patch.object(helper.socket, "if_nametoindex", return_value=7),
        ):
            result = (helper.selected_full_tunnel_devices(1000) if authoritative
                      else helper.karing_preflight_route(1000))
            return result, run_nft.call_count

    def test_sing_tun_redirect_and_owner_are_both_required(self):
        self.assertEqual(({"interface": "tun0", "interfaceIndex": 7, "owner": "karing"}, 1), self.observe())
        for owners in ([], [(123, 1001, "karingService", 42)], [(123, 0, "other", 42)],
                       [(123, 0, "karingService", 42), (124, 0, "other", 43)]):
            with self.subTest(owners=owners):
                self.assertEqual(({}, 1), self.observe(owners=owners))
        with self.assertRaisesRegex(helper.HelperError, "redirect could not be verified"):
            self.observe(entries=[{"chain": CHAIN}])
        with self.assertRaisesRegex(helper.HelperError, "redirect could not be verified"):
            self.observe(entries=[{"chain": dict(CHAIN, hook="forward")}, {"rule": MARK}])

    def test_mark_rule_selectors_and_masks_must_match(self):
        for change in ({"fwmark": "0x2024"}, {"fwmask": "0xff"}, {"src": "10.0.0.0/8"},
                       {"dst": "192.0.2.0/24"}, {"iif": "eth0"}, {"table": 254}):
            with self.subTest(change=change):
                self.assertEqual(({}, 0), self.observe(rule=dict(RULE, **change)))

    def test_marked_quarters_require_complete_table_and_verified_redirect(self):
        routes = [{"dev": "tun0", "table": 2022, "dst": dst}
                  for dst in ("0.0.0.0/2", "64.0.0.0/2", "128.0.0.0/2", "192.0.0.0/2")]
        marked = mock.Mock(return_value=[{"dev": "tun0", "table": 2022}])
        self.assertEqual(({"tun0"}, 1), self.observe(ipv4=routes, marked=marked, authoritative=True))
        self.assertEqual([mock.call("1.1.1.1"), mock.call("149.112.112.112")], marked.call_args_list)
        with self.assertRaisesRegex(helper.HelperError, "redirect could not be verified"):
            self.observe(ipv4=routes, entries=[], authoritative=True)
        with self.assertRaises(helper.AmbiguousTunnelObservationError):
            self.observe(ipv4=routes, marked=[{"dev": "tun1", "table": 2022}], authoritative=True)
        other = [{"dev": "tun0", "table": 2024, "dst": "default"}]
        for extra in ([], [dict(routes[-1], table=2024)], [dict(routes[-1], dev="tun1")]):
            with self.subTest(extra=extra):
                self.assertEqual((set(), 0), self.observe(ipv4=routes[:-1] + extra + other, authoritative=True))

    def test_marked_lookup_must_match_device_and_table(self):
        for marked in ([{"dev": "tun0", "table": 2024}], [{"dev": "tun1", "table": 2022}],
                       [{"dev": "tun0"}], []):
            with self.subTest(marked=marked), self.assertRaises(helper.HelperError):
                self.observe(marked=marked, authoritative=True)
        self.assertEqual(({}, 0), self.observe(marked=[{"dev": "tun1", "table": 2022}]))
        def ambiguous(address):
            return [{"dev": "tun0" if address == "1.1.1.1" else "eth0", "table": 2022}]
        with self.assertRaisesRegex(helper.HelperError, "ambiguous"):
            self.observe(marked=ambiguous, authoritative=True)
        self.assertEqual(({}, 0), self.observe(marked=ambiguous))

    def test_named_policy_table_blocks_awg_restore_for_ordinary_and_marked_quarters(self):
        connection = {"unit": "awg-quick@awg0.service", "device": "awg0"}
        prefixes = ("0.0.0.0/2", "64.0.0.0/2", "128.0.0.0/2", "192.0.0.0/2")
        nft = SimpleNamespace(returncode=0, stdout=json.dumps({"nftables": [{"chain": CHAIN}, {"rule": MARK}]}).encode())

        def run_ip(arguments, allow_missing=False):
            self.assertFalse(allow_missing)
            self.assertEqual("-j", arguments[0])
            if arguments[1:] == ["-d", "link", "show"]:
                return b'[{"ifname":"tun0","flags":["UP"],"linkinfo":{"info_kind":"tun"}}]'
            numeric = arguments[1] == "-N"
            table = "2022" if numeric else "vpnwork"
            args = arguments[2:] if numeric else arguments[1:]
            if args == ["-6", "route", "show", "table", "all"]:
                return b"[]"
            if args == ["-4", "route", "show", "table", "all"]:
                rows = [{"dev": "tun0", "table": table, "dst": dst} for dst in prefixes]
            elif args == ["-4", "rule", "show"]:
                rows = [dict(RULE, table=table)] if redirect else []
            else:
                self.assertEqual(["-4", "route", "get"], args[:3])
                self.assertEqual(["uid", "1000"], args[-2:])
                mark = args[4:-2]
                self.assertIn(mark, ([], ["mark", "0x2023"]))
                probes.append((args[3], bool(mark), numeric))
                rows = [{"dev": "eth0"}] if redirect and not mark else [{"dev": "tun0", "table": table}]
            return json.dumps(rows).encode()

        for redirect in (False, True):
            probes = []
            state = {"uuid": "lease", "uid": 1000, "phase": "starting", "applied": [],
                     "handoffConnections": [connection.copy()]}
            with (
                self.subTest(redirect=redirect),
                mock.patch.object(helper, "run_ip", side_effect=run_ip),
                mock.patch.object(helper, "run_nft", return_value=nft) as inspect,
                mock.patch.object(helper, "vpn_unit_properties") as properties,
                mock.patch.object(helper, "run_systemctl") as systemctl,
                mock.patch.object(helper, "write_state"),
                mock.patch.object(helper, "remove_state") as remove,
            ):
                with self.assertRaisesRegex(helper.HelperError, "blocked by an active tunnel"):
                    helper.rollback_routes(state)
                modes = (False, True) if redirect else (False,)
                self.assertEqual([(address, marked, True) for marked in modes
                                  for address in ("1.1.1.1", "149.112.112.112")], probes)
                self.assertEqual(int(redirect), inspect.call_count)
                self.assertEqual([connection], state["handoffConnections"])
                properties.assert_not_called()
                systemctl.assert_not_called()
                remove.assert_not_called()

    def test_unresolved_redirect_rule_after_numeric_query_fails_closed(self):
        with self.assertRaisesRegex(helper.HelperError, "route table could not be inspected"):
            self.observe(rule=dict(RULE, table="vpnwork"), authoritative=True)
        for reserved in ("main", "local", "default", "253", "254", "255"):
            with self.subTest(table=reserved):
                self.assertEqual(({}, 0), self.observe(rule=dict(RULE, table=reserved)))

    def test_other_family_owner_blocks_handover(self):
        ipv6 = [{"dev": "tun1", "dst": "default", "table": 2024}]
        with self.assertRaisesRegex(helper.HelperError, "owner is ambiguous"):
            self.observe(ipv6=ipv6, authoritative=True)
        self.assertEqual(({}, 1), self.observe(ipv6=ipv6))

    def test_wrong_nft_mark_or_chain_cannot_confirm(self):
        for mark in (dict(MARK, chain="output"), dict(MARK, expr=[
            {"mangle": {"key": {"meta": {"key": "mark"}}, "value": 8228}}
        ])):
            with self.subTest(mark=mark), self.assertRaisesRegex(helper.HelperError, "redirect could not be verified"):
                self.observe(entries=[{"chain": CHAIN}, {"rule": mark}])
