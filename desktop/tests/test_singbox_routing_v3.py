"""Helper validation of routing v3 configs: rule-sets, split DNS and the extended match vocabulary."""
import copy
import importlib.machinery
import importlib.util
import json
import os
from pathlib import Path
import stat
import tempfile
import unittest
from unittest import mock

from desktop.tests.helper_source_module import load_helper_with_sources


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_routing_v3", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)
source_helper = load_helper_with_sources(
    "singbox_validation.py", module_name="ozero_net_helper_routing_v3_source",
)

BUNDLED = "/usr/lib/ozero/rulesets/geosite-ru-blocked.srs"
CACHED = "/home/user/.local/state/ozero/rulesets/geosite-telegram.srs"


def dns_query_guards(real_tag):
    return [
        {"query_type": [65, 64], "action": "predefined", "rcode": "NOERROR"},
        {"query_type": ["A", "AAAA"], "invert": True, "action": "route", "server": real_tag},
    ]


def v3_config():
    config = {
        "log": {"level": "warn"},
        "inbounds": [{
            "type": "tun", "interface_name": "ozero-sbox", "address": ["10.89.0.1/30", "fd89::1/126"],
            "mtu": 1280, "auto_route": False, "strict_route": True, "stack": "mixed",
        }],
        "outbounds": [
            {"type": "socks", "tag": "engine", "server": "127.0.0.1", "server_port": 24000},
            {"type": "direct", "tag": "direct"},
            {"type": "block", "tag": "block"},
        ],
        "dns": {
            "servers": [
                {"type": "fakeip", "tag": "ozero-fakeip", "inet4_range": "198.18.0.0/15", "inet6_range": "fc00::/18"},
                {"type": "udp", "tag": "ozero-engine-dns", "server": "1.1.1.1", "server_port": 53, "detour": "engine"},
                {"type": "udp", "tag": "ozero-direct-dns", "server": "77.88.8.8", "server_port": 53},
            ],
            "rules": [
                {"domain": ["ipapi.co"], "action": "route", "server": "ozero-fakeip"},
                {"rule_set": ["rs-geosite-ru-blocked"], "action": "route", "server": "ozero-fakeip"},
                {"type": "logical", "mode": "and", "rules": [
                    {"domain_suffix": ["ru"]}, {"domain_keyword": ["yandex"]},
                ], "action": "route", "server": "ozero-direct-dns"},
                {"action": "route", "server": "ozero-direct-dns"},
            ],
            "final": "ozero-engine-dns",
            "reverse_mapping": True,
        },
        "route": {
            "find_process": True,
            "auto_detect_interface": True,
            "default_domain_resolver": "ozero-engine-dns",
            "final": "direct",
            "rule_set": [
                {"type": "local", "tag": "rs-geosite-ru-blocked", "format": "binary", "path": BUNDLED},
                {"type": "local", "tag": "rs-geosite-telegram", "format": "binary", "path": CACHED},
            ],
            "rules": [
                {"action": "sniff"},
                {"protocol": ["dns"], "action": "hijack-dns"},
                {"port": [53], "action": "hijack-dns"},
                {"action": "resolve", "server": "ozero-engine-dns"},
                {"domain": ["ipapi.co"], "action": "route", "outbound": "engine"},
                {"rule_set": ["rs-geosite-ru-blocked", "rs-geosite-telegram"], "action": "route", "outbound": "engine"},
                {"domain_regex": ["^ads\\."], "action": "route", "outbound": "block"},
                {"port": [443], "action": "route", "outbound": "engine"},
                {"port_range": ["1000:2000"], "action": "route", "outbound": "engine"},
                {"network": ["udp"], "action": "route", "outbound": "engine"},
                {"protocol": ["quic", "bittorrent"], "action": "route", "outbound": "direct"},
                {"user_id": [0, 1000], "action": "route", "outbound": "engine"},
                {"ip_is_private": True, "action": "route", "outbound": "direct"},
                {"action": "route", "outbound": "direct"},
            ],
        },
    }
    config["dns"]["rules"][0:0] = dns_query_guards("ozero-engine-dns")
    return config


class RoutingV3ValidationTest(unittest.TestCase):
    helper = helper
    def assert_rejected(self, mutate):
        config = v3_config()
        mutate(config)
        with self.assertRaises(self.helper.HelperError):
            self.helper.validate_singbox_policy_config(config)

    def test_accepts_generated_v3_shape(self):
        self.assertIsNone(self.helper.validate_singbox_policy_config(v3_config()))

    def test_rule_set_resolution_handles_scalar_and_malformed_values(self):
        classify = self.helper.singbox_route_needs_ip_resolution
        for value, expected in (
            ("rs-geoip-example", True),
            ("remote-example", True),
            ("rs-geosite-example", False),
            ("rs-karing-geosite-example", False),
            (["rs-geosite-example", "rs-geoip-example"], True),
            ([None], True),
            (None, True),
        ):
            for rule in (
                {"rule_set": value},
                {"type": "logical", "mode": "and", "rules": [{"rule_set": value}]},
            ):
                with self.subTest(rule=rule):
                    self.assertEqual(expected, classify(rule))

    def test_scalar_rule_sets_are_rejected_by_helper_schema(self):
        for nested in (False, True):
            for tag in ("rs-geosite-ru-blocked", "rs-geoip-example"):
                config = v3_config()
                rule = {"rule_set": tag}
                if nested:
                    rule = {"type": "logical", "mode": "and", "rules": [rule, {"port": [443]}]}
                config["route"]["rules"].insert(4, dict(rule, action="route", outbound="engine"))
                with self.subTest(nested=nested, tag=tag), self.assertRaises(self.helper.HelperError):
                    self.helper.validate_singbox_policy_config(config)

    def test_requires_exact_query_type_guards_before_split_dns(self):
        for mutate in (
            lambda rules: rules.pop(0),
            lambda rules: rules.pop(1),
            lambda rules: rules.reverse(),
            lambda rules: rules[0].update(query_type=["HTTPS", "SVCB"]),
            lambda rules: rules[0].update(query_type=[65.0, 64]),
            lambda rules: rules[0].update(rcode="NXDOMAIN"),
            lambda rules: rules[0].update(domain=["example.org"]),
            lambda rules: rules[1].update(invert=False),
            lambda rules: rules[1].update(invert=1),
            lambda rules: rules[1].update(server="ozero-direct-dns"),
            lambda rules: rules[1].update(query_type=["A"]),
            lambda rules: rules[1].update(action="reject"),
        ):
            config = v3_config()
            mutate(config["dns"]["rules"])
            with self.subTest(rules=config["dns"]["rules"]), self.assertRaises(self.helper.HelperError):
                self.helper.validate_singbox_policy_config(config)

    def test_ipv4_only_requires_exact_aaaa_guard_before_split_dns(self):
        guard = {"query_type": ["AAAA"], "action": "predefined", "rcode": "NOERROR"}
        config = v3_config()
        config["inbounds"][0]["address"] = ["10.89.0.1/30"]
        config["dns"]["strategy"] = "ipv4_only"
        config["dns"]["rules"].insert(0, guard)
        self.helper.validate_singbox_policy_config(config)
        for mutate in (
            lambda c: c["dns"].pop("strategy"),
            lambda c: c["dns"].update(strategy="prefer_ipv4"),
            lambda c: c["dns"]["rules"].pop(0),
            lambda c: c["dns"]["rules"][0].update(rcode="NXDOMAIN"),
            lambda c: c["dns"]["rules"][0].update(domain=["example.org"]),
            lambda c: c["inbounds"][0].update(address=["10.89.0.1/30", "fd89::1/126"]),
        ):
            invalid = copy.deepcopy(config)
            mutate(invalid)
            with self.assertRaises(self.helper.HelperError):
                self.helper.validate_singbox_policy_config(invalid)

    def test_ipv4_only_full_tunnel_accepts_only_guard_and_fakeip_route(self):
        config = v3_config()
        config["inbounds"][0]["address"] = ["10.89.0.1/30"]
        del config["dns"]["servers"][2]
        del config["dns"]["reverse_mapping"]
        config["dns"]["strategy"] = "ipv4_only"
        config["dns"]["rules"] = [
            {"query_type": ["AAAA"], "action": "predefined", "rcode": "NOERROR"},
            *dns_query_guards("ozero-engine-dns"),
            {"action": "route", "server": "ozero-fakeip"},
        ]
        self.helper.validate_singbox_policy_config(config)
        config["dns"]["rules"].append({"action": "route", "server": "ozero-fakeip"})
        with self.assertRaises(self.helper.HelperError):
            self.helper.validate_singbox_policy_config(config)

    def test_full_tunnel_shape_without_direct_dns_still_requires_single_fakeip_rule(self):
        config = v3_config()
        del config["dns"]["servers"][2]
        del config["dns"]["reverse_mapping"]
        config["dns"]["rules"] = dns_query_guards("ozero-engine-dns") + [{"action": "route", "server": "ozero-fakeip"}]
        self.helper.validate_singbox_policy_config(config)
        config["dns"]["rules"].insert(0, {"domain": ["a.ru"], "action": "route", "server": "ozero-fakeip"})
        with self.assertRaises(self.helper.HelperError):
            self.helper.validate_singbox_policy_config(config)

    def test_reverse_mapping_is_enabled_for_full_and_split_tunnel(self):
        for validator in (self.helper, source_helper):
            for split in (False, True):
                config = v3_config()
                if not split:
                    del config["dns"]["servers"][2]
                    config["dns"]["rules"] = dns_query_guards("ozero-engine-dns") + [
                        {"action": "route", "server": "ozero-fakeip"},
                    ]
                with self.subTest(validator=validator.__name__, split=split):
                    validator.validate_singbox_policy_config(config)
                    for invalid in (False, 1, "true", None):
                        config["dns"]["reverse_mapping"] = invalid
                        with self.assertRaisesRegex(validator.HelperError, "reverse mapping is invalid"):
                            validator.validate_singbox_policy_config(config)

    def test_rejects_unsafe_rule_sets(self):
        rs = lambda c: c["route"]["rule_set"]
        self.assert_rejected(lambda c: rs(c)[0].update(type="remote"))
        self.assert_rejected(lambda c: rs(c)[0].update(format="source"))
        self.assert_rejected(lambda c: rs(c)[0].update(url="https://x"))
        self.assert_rejected(lambda c: rs(c)[0].update(path="/etc/shadow"))
        self.assert_rejected(lambda c: rs(c)[0].update(path="/usr/lib/ozero/rulesets/../x.srs"))
        self.assert_rejected(lambda c: rs(c)[0].update(path="relative/ozero/rulesets/a.srs"))
        self.assert_rejected(lambda c: rs(c)[0].update(path="/tmp/evil/a.srs"))
        self.assert_rejected(lambda c: rs(c)[0].update(path="/usr/lib/ozero/rulesets/bad name.srs"))
        self.assert_rejected(lambda c: rs(c)[0].update(path="/home/u/ozero/rulesets/a\x01.srs"))
        self.assert_rejected(lambda c: rs(c)[0].update(path=7))
        self.assert_rejected(lambda c: rs(c)[1].update(tag="rs-geosite-ru-blocked"))
        self.assert_rejected(lambda c: c["route"].update(rule_set="x"))
        self.assert_rejected(lambda c: c["route"].update(rule_set=[rs(c)[0]] * 129))
        self.assert_rejected(lambda c: c["route"]["rules"][5].update(rule_set=["rs-unknown"]))
        self.assert_rejected(lambda c: c["route"]["rules"][5].update(rule_set=[]))

    def test_ip_routes_require_one_protected_resolution_before_routing(self):
        config = v3_config()
        self.helper.validate_singbox_policy_config(config)
        for mutate in (
            lambda rules: rules.pop(3),
            lambda rules: rules[3].update(server="ozero-direct-dns"),
            lambda rules: rules.insert(4, dict(rules[3])),
            lambda rules: rules.insert(5, rules.pop(3)),
        ):
            invalid = v3_config()
            mutate(invalid["route"]["rules"])
            with self.subTest(rules=invalid["route"]["rules"]), self.assertRaises(self.helper.HelperError):
                self.helper.validate_singbox_policy_config(invalid)
        nested = v3_config()
        nested["route"]["rules"].pop(3)
        nested["route"]["rules"][3] = {
            "type": "logical", "mode": "and", "rules": [{"ip_cidr": ["203.0.113.0/24"]}],
            "action": "route", "outbound": "block",
        }
        with self.assertRaises(self.helper.HelperError):
            self.helper.validate_singbox_policy_config(nested)

    def test_scoped_numeric_resolution_accepts_only_exact_adjacent_protected_socks_routes(self):
        config = v3_config()
        config["outbounds"].append({"type": "socks", "tag": "marked", "server": "127.0.0.1",
                                    "server_port": 24001})
        config["route"]["rules"][3:] = [
            {"domain": ["blocked.test"], "action": "route", "outbound": "block"},
            {"domain": ["other.test"], "action": "route", "outbound": "engine"},
            {"domain": ["numeric.test"], "action": "resolve", "server": "ozero-engine-dns"},
            {"domain": ["numeric.test"], "action": "route", "outbound": "marked"},
            {"action": "resolve", "server": "ozero-engine-dns"},
            {"action": "route", "outbound": "marked"},
        ]
        config["route"]["final"] = "marked"
        request = self.helper.validate_singbox_run_request(
            {"version": self.helper.PLAN_VERSION, "mode": "singbox-run", "config": json.dumps(config)}
        )
        self.assertEqual(24001, request["numericSocksPort"])
        self.assertIsNone(request["bridgeInterface"])
        self.assertEqual(config, json.loads(request["config"]))
        for mutate in (
            lambda c: c["route"]["rules"][5].update(server="ozero-direct-dns"),
            lambda c: c["route"]["rules"][5].update(domain=["other.test"]),
            lambda c: c["route"]["rules"][6].update(outbound="direct"),
            lambda c: c["route"]["rules"].insert(5, {"action": "route", "outbound": "marked"}),
            lambda c: c["route"]["rules"].pop(7),
            lambda c: c["route"]["rules"].pop(),
            lambda c: c["route"]["rules"].extend([c["route"]["rules"][-1]] * 1024),
            lambda c: c["route"]["rules"][3].update(ip_cidr=["203.0.113.0/24"]),
            lambda c: c["route"]["rules"][8].update(outbound="engine"),
            lambda c: c["outbounds"][-1].update(server="::1"),
        ):
            invalid = copy.deepcopy(config)
            mutate(invalid)
            with self.subTest(rules=invalid["route"]["rules"][:10]), self.assertRaises(self.helper.HelperError):
                self.helper.validate_singbox_policy_config(invalid)

    def test_rejects_bad_match_values(self):
        rules = lambda c: c["route"]["rules"]
        self.assert_rejected(lambda c: rules(c)[7].update(port=["443"]))
        self.assert_rejected(lambda c: rules(c)[7].update(port=[70000]))
        self.assert_rejected(lambda c: rules(c)[7].update(port=[True]))
        self.assert_rejected(lambda c: rules(c)[11].update(user_id=[-1]))
        self.assert_rejected(lambda c: rules(c)[11].update(user_id=[]))
        self.assert_rejected(lambda c: rules(c)[9].update(network=["sctp"]))
        self.assert_rejected(lambda c: rules(c)[9].update(network=[]))
        self.assert_rejected(lambda c: rules(c)[10].update(protocol=["gopher"]))
        self.assert_rejected(lambda c: rules(c)[12].update(ip_is_private=False))
        self.assert_rejected(lambda c: rules(c)[6].update(domain_regex=["x\x00"]))
        self.assert_rejected(lambda c: rules(c)[6].update(source_ip_cidr=["1.1.1.1/32"]))

    def test_rejects_bad_split_dns(self):
        dns = lambda c: c["dns"]
        self.assert_rejected(lambda c: dns(c)["servers"][2].update(detour="direct"))
        self.assert_rejected(lambda c: dns(c)["servers"][2].update(server="6.6.6.6"))
        self.assert_rejected(lambda c: dns(c)["servers"][2].update(type="https"))
        self.assert_rejected(lambda c: dns(c)["servers"][2].update(server_port=5353))
        self.assert_rejected(lambda c: dns(c)["servers"][2].update(tag="ozero-fakeip"))
        self.assert_rejected(lambda c: dns(c).update(reverse_mapping=False))
        self.assert_rejected(lambda c: dns(c)["servers"].append(dict(dns(c)["servers"][2], tag="x")))
        self.assert_rejected(lambda c: dns(c)["rules"].append({"domain": ["a.ru"], "action": "route", "server": "ozero-fakeip"}))
        self.assert_rejected(lambda c: dns(c)["rules"][2].update(server="ozero-engine-dns"))
        self.assert_rejected(lambda c: dns(c)["rules"][2].update(action="reject"))
        self.assert_rejected(lambda c: dns(c)["rules"][2].update(ip_cidr=["1.0.0.0/8"]))
        self.assert_rejected(lambda c: dns(c)["rules"][3].update(rule_set=["rs-unknown"]))
        self.assert_rejected(lambda c: dns(c)["rules"][2].pop("domain"))
        self.assert_rejected(lambda c: dns(c).update(rules=[]))
        self.assert_rejected(lambda c: dns(c)["rules"].__setitem__(0, "x"))

        def no_direct_server(c):
            del dns(c)["servers"][2]
        self.assert_rejected(no_direct_server)

        def direct_resolver_without_server(c):
            del dns(c)["servers"][2]
            del dns(c)["reverse_mapping"]
            dns(c)["rules"] = dns_query_guards("ozero-engine-dns") + [{"action": "route", "server": "ozero-fakeip"}]
            c["outbounds"][1]["domain_resolver"] = "ozero-direct-dns"
        self.assert_rejected(direct_resolver_without_server)
        self.assert_rejected(lambda c: c["outbounds"][1].update(domain_resolver="ozero-engine-dns"))
        self.assert_rejected(lambda c: c["outbounds"][1].update(domain_resolver="ozero-direct-dns"))
        self.assert_rejected(lambda c: c["outbounds"][2].update(domain_resolver="ozero-direct-dns"))

    def test_logical_dns_conjunction_cannot_be_broadened(self):
        config = v3_config()
        logical = config["dns"]["rules"][4]
        self.helper.validate_singbox_policy_config(config)
        logical["server"] = "ozero-fakeip"
        self.helper.validate_singbox_policy_config(config)
        for change in (
            lambda rule: rule.update(mode="or"),
            lambda rule: rule.update(rules=[]),
            lambda rule: rule["rules"].append({"domain_suffix": ["net"]}),
            lambda rule: rule["rules"][0].update(domain_keyword=["yandex"]),
            lambda rule: rule["rules"][0].update(action="route"),
            lambda rule: rule["rules"][0].update(rule_set=["rs-unknown"]),
            lambda rule: rule.update(server="ozero-engine-dns"),
        ):
            invalid = v3_config()
            change(invalid["dns"]["rules"][4])
            with self.subTest(rule=invalid["dns"]["rules"][4]), self.assertRaises(self.helper.HelperError):
                self.helper.validate_singbox_policy_config(invalid)
        self.assert_rejected(lambda c: c["dns"]["rules"].__setitem__(4, {
            "domain_suffix": ["ru"], "domain_keyword": ["yandex"],
            "action": "route", "server": "ozero-direct-dns",
        }))

    def test_protected_dns_requires_matching_provider_and_protected_dial_path(self):
        for address, name in (
            ("1.1.1.1", "cloudflare-dns.com"),
            ("8.8.8.8", "dns.google"),
            ("9.9.9.9", "dns.quad9.net"),
            ("94.140.14.14", "dns.adguard-dns.com"),
        ):
            with self.subTest(provider=name):
                config = v3_config()
                for server in config["dns"]["servers"][1:]:
                    server.update(type="https", server=address, server_port=443,
                                  path="/dns-query", tls={"enabled": True, "server_name": name})
                self.helper.validate_singbox_policy_config(config)
                config["inbounds"][0]["address"] = ["10.89.0.1/30"]
                config["dns"]["strategy"] = "ipv4_only"
                config["dns"]["rules"].insert(0, {"query_type": ["AAAA"], "action": "predefined", "rcode": "NOERROR"})
                self.helper.validate_singbox_policy_config(config)
                for index, field, value in (
                    (1, "detour", "direct"),
                    (1, "server", "127.0.0.1"),
                    (1, "path", "/other"),
                    (1, "tls", {"enabled": False, "server_name": name}),
                    (2, "detour", "engine"),
                    (2, "tls", {"enabled": True, "server_name": "other.invalid"}),
                    (2, "server_port", 80),
                ):
                    invalid = copy.deepcopy(config)
                    invalid["dns"]["servers"][index][field] = value
                    with self.assertRaises(self.helper.HelperError):
                        self.helper.validate_singbox_policy_config(invalid)

    def test_dns_rejects_non_string_server_values(self):
        self.assert_rejected(lambda c: c["dns"]["servers"][1].update(server=[]))

    def test_only_the_builtin_direct_dns_uses_same_provider_https_with_nft_fallback(self):
        for backend in ("resolved", "nftables"):
            cfg = v3_config()
            self.helper.validate_singbox_policy_config(cfg)
            # This fixture has no actual rule-set files; the DNS transport is independent of them.
            cfg["route"].pop("rule_set", None)
            with mock.patch.object(self.helper, "warp_dns_backend", return_value=backend):
                materialized, fds = self.helper.materialize_singbox_rule_sets(json.dumps(cfg), 1000)
            self.assertEqual([], fds)
            parsed = json.loads(materialized)
            expected = copy.deepcopy(cfg)
            if backend == "nftables":
                expected["dns"]["servers"][2] = {
                    "type": "https", "tag": "ozero-direct-dns", "server": "77.88.8.8", "server_port": 443,
                    "path": "/dns-query", "tls": {"enabled": True, "server_name": "common.dot.dns.yandex.net"},
                }
            expected["outbounds"][1]["routing_mark"] = self.helper.FWMARK
            expected["dns"]["servers"][2]["routing_mark"] = self.helper.FWMARK
            self.assertEqual(expected, parsed)

    def test_direct_mark_is_helper_owned_and_never_applied_to_protected_targets(self):
        for location in (lambda c: c["outbounds"][1], lambda c: c["dns"]["servers"][2]):
            cfg = v3_config()
            location(cfg)["routing_mark"] = self.helper.FWMARK
            with self.assertRaises(self.helper.HelperError):
                self.helper.validate_singbox_policy_config(cfg)
        cfg = v3_config()
        self.helper.validate_singbox_policy_config(cfg)
        original_engine = copy.deepcopy(cfg["outbounds"][0])
        original_block = copy.deepcopy(cfg["outbounds"][2])
        protected_dns = copy.deepcopy(cfg["dns"]["servers"][1])
        original_rules = copy.deepcopy(cfg["route"]["rules"])
        cfg["route"].pop("rule_set", None)
        with mock.patch.object(self.helper, "warp_dns_backend", return_value="nftables"):
            prepared, fds = self.helper.materialize_singbox_rule_sets(json.dumps(cfg), 1000)
        self.assertEqual([], fds)
        result = json.loads(prepared)
        self.assertEqual(original_engine, result["outbounds"][0])
        self.assertEqual(original_block, result["outbounds"][2])
        self.assertEqual(protected_dns, result["dns"]["servers"][1])
        self.assertEqual(original_rules, result["route"]["rules"])
        self.assertEqual(self.helper.FWMARK, result["outbounds"][1]["routing_mark"])
        self.assertEqual(self.helper.FWMARK, result["dns"]["servers"][2]["routing_mark"])
        self.assertNotIn("default_mark", result["route"])

    def test_custom_or_engine_dns_never_get_rewritten_as_the_default_direct_resolver(self):
        for index, changes in ((2, {"server": "192.0.2.42"}), (2, {"detour": "engine"}), (2, {"type": "tcp"})):
            cfg = v3_config()
            cfg["dns"]["servers"][index].update(changes)
            before = copy.deepcopy(cfg)
            with mock.patch.object(self.helper, "warp_dns_backend", side_effect=AssertionError("unexpected rewrite")):
                self.helper.materialize_policy_direct_dns(cfg)
            self.assertEqual(before, cfg)

    def test_https_dns_rejects_invalid_tls_identity_and_transport(self):
        config = v3_config()
        for server in config["dns"]["servers"][1:]:
            server.update(
                type="https", server="1.1.1.1", server_port=443,
                path="/dns-query", tls={"enabled": True, "server_name": "cloudflare-dns.com"},
            )
        self.helper.validate_singbox_policy_config(config)
        for field, value in (
            ("type", "tls"),
            ("server", []),
            ("server_port", True),
            ("path", "/dns-query/extra"),
            ("tls", None),
            ("tls", {"enabled": 1, "server_name": "cloudflare-dns.com"}),
            ("tls", {"enabled": True, "server_name": "other.invalid"}),
            ("tls", {"enabled": True, "server_name": "cloudflare-dns.com", "insecure": True}),
        ):
            invalid = copy.deepcopy(config)
            invalid["dns"]["servers"][1][field] = value
            with self.subTest(field=field, value=value), self.assertRaises(self.helper.HelperError):
                self.helper.validate_singbox_policy_config(invalid)
        self.assert_rejected(lambda c: c["dns"]["rules"][0].update(server=[]))


class MaterializeRuleSetsTest(unittest.TestCase):
    helper = helper
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.cache = Path(self.directory.name) / "ozero" / "rulesets"
        self.cache.mkdir(parents=True)

    def tearDown(self):
        self.directory.cleanup()

    def config_with(self, *paths):
        return json.dumps({"route": {"rule_set": [
            {"type": "local", "tag": "t%d" % index, "format": "binary", "path": str(path)}
            for index, path in enumerate(paths)
        ]}})

    def test_copies_cached_files_into_sealed_memfds_and_keeps_packaged_paths(self):
        cached = self.cache / "geosite-telegram.srs"
        cached.write_bytes(b"SRS\x01payload")
        rewritten, descriptors = self.helper.materialize_singbox_rule_sets(self.config_with(BUNDLED, cached), os.getuid())
        try:
            paths = [item["path"] for item in json.loads(rewritten)["route"]["rule_set"]]
            self.assertEqual(BUNDLED, paths[0])
            self.assertEqual("/dev/fd/%d" % descriptors[0], paths[1])
            self.assertEqual(b"SRS\x01payload", os.pread(descriptors[0], 64, 0))
            seals = self.helper.fcntl.fcntl(descriptors[0], self.helper.fcntl.F_GET_SEALS)
            self.assertTrue(seals & self.helper.fcntl.F_SEAL_WRITE)
            self.assertTrue(os.get_inheritable(descriptors[0]))
        finally:
            for descriptor in descriptors:
                os.close(descriptor)

    def test_fingerprint_matches_exact_sealed_cache_bytes_not_stable_file_name(self):
        cached = self.cache / "geosite-telegram.srs"
        config = self.config_with(cached)
        signatures = []
        for data in (b"SRS\x01first", b"SRS\x01replacement"):
            cached.write_bytes(data)
            fingerprints = []
            _, descriptors = self.helper.materialize_singbox_rule_sets(config, os.getuid(), fingerprints)
            try:
                self.assertEqual(data, os.pread(descriptors[0], 64, 0))
                import hashlib
                self.assertEqual(hashlib.sha256(data).hexdigest(), fingerprints[1])
                signatures.append(fingerprints)
            finally:
                for descriptor in descriptors:
                    os.close(descriptor)
        self.assertEqual(signatures[0][0], signatures[1][0])
        self.assertNotEqual(signatures[0][1], signatures[1][1])

    def test_packaged_rule_set_identity_and_effective_dns_backend_are_part_of_restart_fingerprint(self):
        config = self.config_with(BUNDLED)
        with mock.patch.object(self.helper, "validate_root_directory") as verify, \
                mock.patch.object(self.helper, "file_sha256", side_effect=["a" * 64, "b" * 64]):
            first, second = [], []
            _, descriptors = self.helper.materialize_singbox_rule_sets(config, os.getuid(), first)
            self.assertEqual([], descriptors)
            _, descriptors = self.helper.materialize_singbox_rule_sets(config, os.getuid(), second)
            self.assertEqual([], descriptors)
        self.assertEqual(first[0], second[0])
        self.assertNotEqual(first[1], second[1])
        self.assertEqual(6, verify.call_count)
        with mock.patch.object(self.helper, "validate_root_directory", side_effect=self.helper.HelperError("unsafe")), \
                self.assertRaisesRegex(self.helper.HelperError, "could not be verified"):
            self.helper.materialize_singbox_rule_sets(config, os.getuid(), [])
        dns = json.dumps({"dns": {"servers": [
            {"type": "udp", "tag": "ozero-direct-dns", "server": "77.88.8.8", "server_port": 53},
        ]}})
        fingerprints = []
        for backend in ("resolved", "nftables"):
            signature = []
            with mock.patch.object(self.helper, "warp_dns_backend", return_value=backend):
                rewritten, descriptors = self.helper.materialize_singbox_rule_sets(dns, os.getuid(), signature)
            self.assertEqual([], descriptors)
            expected = "https" if backend == "nftables" else "udp"
            self.assertEqual(expected, json.loads(rewritten)["dns"]["servers"][0]["type"])
            fingerprints.append(signature)
        self.assertNotEqual(fingerprints[0], fingerprints[1])

    def test_config_without_rule_sets_is_unchanged(self):
        rewritten, descriptors = self.helper.materialize_singbox_rule_sets('{"route":{"rules":[]}}', os.getuid())
        self.assertEqual([], descriptors)
        self.assertEqual({"route": {"rules": []}}, json.loads(rewritten))

    def test_rejects_foreign_missing_linked_oversized_or_invalid_files(self):
        cached = self.cache / "a.srs"
        cached.write_bytes(b"SRS")
        with self.assertRaises(self.helper.HelperError):
            self.helper.materialize_singbox_rule_sets(self.config_with(cached), os.getuid() + 1)
        with self.assertRaises(self.helper.HelperError):
            self.helper.materialize_singbox_rule_sets(self.config_with(self.cache / "missing.srs"), os.getuid())
        link = self.cache / "link.srs"
        link.symlink_to(cached)
        with self.assertRaises(self.helper.HelperError):
            self.helper.materialize_singbox_rule_sets(self.config_with(link), os.getuid())
        fifo = self.cache / "fifo.srs"
        os.mkfifo(fifo)
        with self.assertRaises(self.helper.HelperError):
            self.helper.materialize_singbox_rule_sets(self.config_with(fifo), os.getuid())
        bad = self.cache / "bad.srs"
        bad.write_bytes(b"NOTSRS")
        with self.assertRaises(self.helper.HelperError):
            self.helper.materialize_singbox_rule_sets(self.config_with(bad), os.getuid())
        with mock.patch.object(self.helper, "SINGBOX_MAX_RULE_SET_BYTES", 4):
            big = self.cache / "big.srs"
            big.write_bytes(b"SRS" + b"x" * 10)
            with self.assertRaises(self.helper.HelperError):
                self.helper.materialize_singbox_rule_sets(self.config_with(big), os.getuid())

    def test_growth_after_stat_is_rejected_and_descriptors_are_closed(self):
        good = self.cache / "good.srs"
        good.write_bytes(b"SRS")
        growing = self.cache / "growing.srs"
        growing.write_bytes(b"SRS")
        real_read = os.read
        opened = []
        real_memfd = os.memfd_create

        def tracking_memfd(*args):
            descriptor = real_memfd(*args)
            opened.append(descriptor)
            return descriptor

        def growing_read(fd, size):
            data = real_read(fd, size)
            return data + b"y" * 8 if data else data

        with mock.patch.object(self.helper, "SINGBOX_MAX_RULE_SET_BYTES", 6), \
                mock.patch.object(self.helper.os, "memfd_create", side_effect=tracking_memfd):
            with mock.patch.object(self.helper.os, "read", side_effect=lambda fd, size: growing_read(fd, size) if opened else real_read(fd, size)):
                with self.assertRaises(self.helper.HelperError):
                    self.helper.materialize_singbox_rule_sets(self.config_with(good, growing), os.getuid())
        self.assertEqual(1, len(opened))
        with self.assertRaises(OSError):
            os.fstat(opened[0])

    def test_total_rule_set_limit_closes_previously_created_memfds(self):
        first = self.cache / "first.srs"
        second = self.cache / "second.srs"
        first.write_bytes(b"SRS-1")
        second.write_bytes(b"SRS-2")
        created = []
        create = os.memfd_create

        def track(*args):
            descriptor = create(*args)
            created.append(descriptor)
            return descriptor

        with mock.patch.object(self.helper, "SINGBOX_MAX_RULE_SETS_TOTAL_BYTES", 9), \
                mock.patch.object(self.helper.os, "memfd_create", side_effect=track), \
                self.assertRaises(self.helper.HelperError):
            self.helper.materialize_singbox_rule_sets(self.config_with(first, second), os.getuid())
        self.assertEqual(1, len(created))
        with self.assertRaises(OSError):
            os.fstat(created[0])

    def test_sealing_failure_closes_all_opened_descriptors(self):
        first = self.cache / "first.srs"
        second = self.cache / "second.srs"
        first.write_bytes(b"SRS-first")
        second.write_bytes(b"SRS-second")
        create = os.memfd_create
        seal = self.helper.fcntl.fcntl
        opened = []

        def track_create(*args):
            descriptor = create(*args)
            opened.append(descriptor)
            return descriptor

        def fail_second_seal(*args):
            if len(opened) == 2:
                raise OSError("fixture sealing failure")
            return seal(*args)

        with mock.patch.object(self.helper.os, "memfd_create", side_effect=track_create), \
                mock.patch.object(self.helper.fcntl, "fcntl", side_effect=fail_second_seal):
            with self.assertRaisesRegex(OSError, "fixture sealing failure"):
                self.helper.materialize_singbox_rule_sets(self.config_with(first, second), os.getuid())
        self.assertEqual(2, len(opened))
        for descriptor in opened:
            with self.subTest(descriptor=descriptor), self.assertRaises(OSError):
                os.fstat(descriptor)


class ExtractedRoutingV3ValidationTest(RoutingV3ValidationTest):
    helper = source_helper


class ExtractedMaterializeRuleSetsTest(MaterializeRuleSetsTest):
    helper = source_helper


if __name__ == "__main__":
    unittest.main()
