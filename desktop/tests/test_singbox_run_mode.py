import contextlib
import copy
import fcntl
import io
import importlib.machinery
import importlib.util
import json
import os
from pathlib import Path
import threading
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_singbox_run", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)
SINGBOX_VALIDATION_PATH = Path(__file__).resolve().parents[1] / "linux" / "helper-src" / "singbox_validation.py"
source_loader = importlib.machinery.SourceFileLoader(
    "ozero_net_helper_singbox_validation_source", str(HELPER_PATH),
)
source_spec = importlib.util.spec_from_loader(source_loader.name, source_loader)
source_helper = importlib.util.module_from_spec(source_spec)
source_loader.exec_module(source_helper)
singbox_validation_source = SINGBOX_VALIDATION_PATH.read_text(encoding="utf-8")
exec(compile(singbox_validation_source, str(SINGBOX_VALIDATION_PATH), "exec"), vars(source_helper))
BRIDGE_INTERFACE = "ozero5ac374258"
CLASSIFIER_ID = "12345678-1234-4234-8234-123456789abc"
POLICY_ID = "01234567-89ab-cdef-0123-456789abcdef"


def tun_inbound():
    return {
        "type": "tun",
        "interface_name": "ozero-sbox",
        "address": ["10.89.0.1/30", "fd89::1/126"],
        "mtu": 1280,
        "auto_route": False,
        "strict_route": True,
        "stack": "mixed",
    }


def fakeip_server():
    return {
        "type": "fakeip",
        "tag": "ozero-fakeip",
        "inet4_range": "198.18.0.0/15",
        "inet6_range": "fc00::/18",
    }


def dns_query_guards(real_tag):
    return [
        {"query_type": [65, 64], "action": "predefined", "rcode": "NOERROR"},
        {"query_type": ["A", "AAAA"], "invert": True, "action": "route", "server": real_tag},
    ]


def socks_config():
    return {
        "log": {"level": "warn"},
        "inbounds": [tun_inbound()],
        "outbounds": [
            {"type": "socks", "tag": "engine", "server": "127.0.0.1", "server_port": 24000},
            {"type": "direct", "tag": "direct"},
            {"type": "block", "tag": "block"},
        ],
        "dns": {
            "servers": [
                fakeip_server(),
                {"type": "udp", "tag": "ozero-engine-dns", "server": "1.1.1.1", "server_port": 53, "detour": "engine"},
            ],
            "rules": dns_query_guards("ozero-engine-dns") + [{"action": "route", "server": "ozero-fakeip"}],
            "final": "ozero-engine-dns",
        },
        "route": {
            "find_process": True,
            "auto_detect_interface": True,
            "default_domain_resolver": "ozero-engine-dns",
            "final": "engine",
            "rules": [
                {"action": "sniff"},
                {"protocol": ["dns"], "action": "hijack-dns"},
                {"port": [53], "action": "hijack-dns"},
                {"action": "resolve", "server": "ozero-engine-dns"},
                {"process_name": ["firefox"], "action": "route", "outbound": "direct"},
                {"process_path": ["/usr/bin/curl"], "action": "route", "outbound": "block"},
                {"domain": ["example.com"], "domain_suffix": [".example.org"], "action": "route", "outbound": "engine"},
                {"ip_cidr": ["10.0.0.0/8", "fd00::/8"], "action": "route", "outbound": "direct"},
                {"action": "route", "outbound": "engine"},
            ],
        },
    }


def bridge_config():
    return {
        "log": {"level": "warn"},
        "inbounds": [tun_inbound()],
        "outbounds": [
            {
                "type": "bridge",
                "tag": "engine",
                "interface": BRIDGE_INTERFACE,
                "iproute2_table_index": 20300,
                "iproute2_rule_index": 18000,
            },
            {"type": "direct", "tag": "direct"},
            {"type": "block", "tag": "block"},
        ],
        "dns": {
            "servers": [
                fakeip_server(),
                {
                    "type": "udp",
                    "tag": "ozero-policy-dns",
                    "server": "1.1.1.1",
                    "server_port": 53,
                    "bind_interface": BRIDGE_INTERFACE,
                },
            ],
            "rules": dns_query_guards("ozero-policy-dns") + [{"action": "route", "server": "ozero-fakeip"}],
            "final": "ozero-policy-dns",
        },
        "route": {
            "find_process": True,
            "auto_detect_interface": True,
            "default_domain_resolver": "ozero-policy-dns",
            "final": "engine",
            "rules": [
                {"protocol": ["dns"], "action": "hijack-dns"},
                {"port": [53], "action": "hijack-dns"},
                {"action": "resolve", "server": "ozero-policy-dns"},
                {"action": "route", "outbound": "engine", "preferred_by": ["engine"]},
            ],
        },
    }


def run_request(config):
    return {"version": 1, "mode": "singbox-run", "config": json.dumps(config)}


class SingboxRunValidationTest(unittest.TestCase):
    helper = helper
    def assert_rejected(self, config):
        with self.assertRaises(self.helper.HelperError):
            self.helper.validate_singbox_run_request(run_request(config))

    def test_ipv4_only_requires_exact_dns_guard(self):
        for factory in (socks_config, bridge_config):
            config = factory()
            config["inbounds"][0]["address"] = ["10.89.0.1/30"]
            config["dns"]["strategy"] = "ipv4_only"
            config["dns"]["rules"].insert(0, {"query_type": ["AAAA"], "action": "predefined", "rcode": "NOERROR"})
            self.helper.validate_singbox_run_request(run_request(config))
            for mutate in (
                lambda c: c["dns"].pop("strategy"),
                lambda c: c["dns"]["rules"].pop(0),
                lambda c: c["dns"]["rules"][0].update(rcode="NXDOMAIN"),
                lambda c: c["dns"]["rules"][0].update(domain=["example.org"]),
            ):
                invalid = copy.deepcopy(config)
                mutate(invalid)
                self.assert_rejected(invalid)

    def test_generated_socks_and_bridge_policies_are_accepted(self):
        socks = self.helper.validate_singbox_run_request(run_request(socks_config()))
        bridge = self.helper.validate_singbox_run_request(run_request(bridge_config()))

        self.assertIsNone(socks["bridgeInterface"])
        self.assertEqual(BRIDGE_INTERFACE, bridge["bridgeInterface"])
        self.assertEqual(bridge_config(), json.loads(bridge["config"]))
        self.assertEqual("singbox-run", socks["mode"])

    def test_authenticated_socks_policy_reaches_sealed_config_and_is_closed(self):
        config = socks_config()
        config["outbounds"][0].update(version="5", username="fixture-user", password="fixture-password")
        validated = self.helper.validate_singbox_run_request(run_request(config))
        captured = {}

        def launch(arguments, **options):
            descriptor = options["pass_fds"][0]
            captured["descriptor"] = descriptor
            captured["config"] = json.loads(os.pread(descriptor, 1 << 16, 0))
            captured["arguments"] = arguments
            return mock.Mock(pid=55, stderr=io.BytesIO())

        with mock.patch.object(self.helper, "launch_parent_bound_process", side_effect=launch), \
                mock.patch.object(self.helper, "proc_start_ticks", return_value=99):
            self.helper.start_singbox_process(1000, 1000, validated["config"])

        # Only the helper may pin the Direct mark, and only on the sealed copy.
        self.assertEqual(config, json.loads(validated["config"]))
        sealed = copy.deepcopy(config)
        sealed["outbounds"][1]["routing_mark"] = self.helper.FWMARK
        self.assertEqual(sealed, captured["config"])
        self.assertNotIn("fixture-password", str(captured["arguments"]))
        with self.assertRaises(OSError):
            os.fstat(captured["descriptor"])

    def test_socks_authentication_requires_a_complete_bounded_v5_pair(self):
        valid = {"version": "5", "username": "é" * 127 + "x", "password": "fixture-password"}
        config = socks_config()
        config["outbounds"][0].update(valid)
        self.helper.validate_singbox_run_request(run_request(config))
        invalid = [
            {key: value for key, value in valid.items() if key != missing}
            for missing in valid
        ]
        invalid += [dict(valid, version=value) for value in (5, None, "4", "")]
        for field in ("username", "password"):
            invalid += [dict(valid, **{field: value}) for value in (
                None, 1, "", "é" * 128, "x\x00", "x\x85", "x\u2028", "x\ud800",
            )]
        invalid.append(dict(valid, extra="fixture-password"))
        for auth in invalid:
            config = socks_config()
            config["outbounds"][0].update(auth)
            with self.subTest(fields=list(auth)), self.assertRaises(self.helper.HelperError) as failure:
                self.helper.validate_singbox_run_request(run_request(config))
            self.assertNotIn("fixture-password", str(failure.exception))

    def test_failed_authenticated_start_closes_config_descriptor(self):
        config = socks_config()
        config["outbounds"][0].update(version="5", username="fixture-user", password="fixture-password")
        validated = self.helper.validate_singbox_run_request(run_request(config))
        descriptors = []

        def fail_launch(arguments, **options):
            descriptors.extend(options["pass_fds"])
            raise OSError("missing")

        with mock.patch.object(self.helper, "launch_parent_bound_process", side_effect=fail_launch):
            with self.assertRaises(self.helper.HelperError) as failure:
                self.helper.start_singbox_process(1000, 1000, validated["config"])
        self.assertNotIn("fixture-password", str(failure.exception))
        self.assertEqual(1, len(descriptors))
        with self.assertRaises(OSError):
            os.fstat(descriptors[0])

    def test_log_level_is_whitelisted_and_output_is_not_allowed(self):
        config = socks_config()
        config["log"] = {"level": "debug"}
        self.assert_rejected(config)
        config = socks_config()
        config["log"]["output"] = "/tmp/sing-box.log"
        self.assert_rejected(config)

    def test_socks_credentials_are_redacted_from_diagnostics(self):
        message = r'username="fixture-user" password="fixture\"password"'
        safe = self.helper.SessionBroker._diagnostic_text(message, 500)
        self.assertNotIn("fixture-user", safe)
        self.assertNotIn("fixture", safe)
        self.assertEqual('username=[redacted] password=[redacted]', safe)
        process = mock.Mock(stderr=io.BytesIO(('ERROR[0001] ' + message + '\n').encode()))
        capture = self.helper.BoundedSingboxLog(process)
        safe = capture.diagnostic()
        self.assertNotIn("fixture", safe)

    def test_long_diagnostic_keeps_last_failure_without_exposing_partial_credentials(self):
        data = (
            b'password="' + b'secret-fragment ' * 500 + b'"\n'
            + b'routine message\n' * 100
            + b'ERROR[0001] final outbound failed: authentication rejected\n'
        )
        with mock.patch.object(self.helper.sys, "stderr", io.StringIO()):
            capture = self.helper.BoundedSingboxLog(mock.Mock(stderr=io.BytesIO(data)))
            safe = capture.diagnostic()
        self.assertLessEqual(len(safe), self.helper.MAX_DIAGNOSTIC_MESSAGE_CHARS)
        self.assertTrue(safe.endswith("final outbound failed: authentication rejected"))
        self.assertNotIn("secret-fragment", safe)
        self.assertEqual(
            'password=[redacted]',
            self.helper.SessionBroker._diagnostic_text('password="unfinished secret', None),
        )

    def test_singbox_stderr_emits_only_bounded_sanitized_warning_and_error_frames(self):
        class Process:
            stderr = io.BytesIO(
                b"WARN[0001] route: token=private-value\n"
                b"INFO[0002] routine startup\n"
                b"ERROR[0003] outbound failed\n"
                + b"x" * (self.helper.MAX_ENGINE_LOG_LINE_BYTES + 1)
                + b"\n"
            )

        output = io.StringIO()
        with mock.patch.object(self.helper.sys, "stderr", output):
            capture = self.helper.BoundedSingboxLog(Process())
            capture._reader.join(timeout=1)

        frames = [json.loads(line) for line in output.getvalue().splitlines()]
        self.assertEqual(["WARN", "ERROR"], [frame["level"] for frame in frames])
        self.assertEqual("sing-box", frames[0]["component"])
        self.assertIn("token=[redacted]", frames[0]["message"])
        self.assertNotIn("private-value", output.getvalue())

    def test_socks_active_with_secondary_bridge_is_accepted(self):
        config = socks_config()
        config["outbounds"].append(copy.deepcopy(bridge_config()["outbounds"][0]))
        config["outbounds"][-1]["tag"] = "ozero-engine-0123456789abcdef01234567"
        config["dns"]["servers"][1]["tag"] = "ozero-policy-dns"
        config["dns"]["final"] = "ozero-policy-dns"
        config["dns"]["rules"][1]["server"] = "ozero-policy-dns"
        config["route"]["default_domain_resolver"] = "ozero-policy-dns"
        config["route"]["rules"][3]["server"] = "ozero-policy-dns"
        config["route"]["rules"].insert(
            4,
            {
                "domain": ["warp.example"],
                "action": "route",
                "outbound": "ozero-engine-0123456789abcdef01234567",
                "preferred_by": ["ozero-engine-0123456789abcdef01234567"],
            },
        )

        validated = self.helper.validate_singbox_run_request(run_request(config))

        self.assertEqual(BRIDGE_INTERFACE, validated["bridgeInterface"])

    def test_request_envelope_is_strict(self):
        for request in (
            [],
            {"version": 1, "mode": "singbox-run"},
            dict(run_request(socks_config()), extra=True),
            dict(run_request(socks_config()), version=2),
            dict(run_request(socks_config()), version=True),
            dict(run_request(socks_config()), mode="singbox-tun"),
            dict(run_request(socks_config()), config=socks_config()),
            dict(run_request(socks_config()), config='{"route":{},"route":{}}'),
            dict(run_request(socks_config()), config=" " * (self.helper.MAX_SINGBOX_CONFIG_BYTES + 1)),
        ):
            with self.subTest(request=str(request)[:80]), self.assertRaises(self.helper.HelperError):
                self.helper.validate_singbox_run_request(request)

    def test_unexpected_top_level_sections_are_rejected(self):
        for key in ("log", "experimental", "endpoints", "certificate", "services"):
            config = socks_config()
            config[key] = {}
            with self.subTest(key=key):
                self.assert_rejected(config)
        self.assert_rejected([])

    def test_tun_inbound_must_be_the_helper_owned_device_without_system_routing(self):
        mutations = [
            ("interface_name", "eth0"),
            ("interface_name", "ozero-other"),
            ("address", ["0.0.0.0/0"]),
            ("mtu", 1500),
            ("mtu", 1280.0),
            ("auto_route", True),
            ("strict_route", False),
            ("stack", "system"),
            ("type", "mixed"),
        ]
        for key, value in mutations:
            config = socks_config()
            config["inbounds"][0][key] = value
            with self.subTest(key=key, value=value):
                self.assert_rejected(config)
        config = socks_config()
        config["inbounds"][0]["route_address"] = ["0.0.0.0/1"]
        self.assert_rejected(config)
        config = socks_config()
        config["inbounds"].append({"type": "mixed", "tag": "proxy", "listen": "0.0.0.0", "listen_port": 1080})
        self.assert_rejected(config)
        config = socks_config()
        config["inbounds"] = []
        self.assert_rejected(config)

    def test_outbounds_are_limited_to_loopback_engines_and_reserved_bridges(self):
        cases = []
        for server in ("10.0.0.1", "localhost", "0.0.0.0"):
            config = socks_config()
            config["outbounds"][0]["server"] = server
            cases.append(config)
        for port in (0, 70000, "24000", True):
            config = socks_config()
            config["outbounds"][0]["server_port"] = port
            cases.append(config)
        config = socks_config()
        config["outbounds"][0]["detour"] = "direct"
        cases.append(config)
        config = socks_config()
        config["outbounds"].append({"type": "vless", "tag": "x", "server": "127.0.0.1", "server_port": 1})
        cases.append(config)
        config = socks_config()
        config["outbounds"].append({"type": "direct", "tag": "direct2"})
        cases.append(config)
        config = socks_config()
        config["outbounds"][1]["bind_interface"] = "eth0"
        cases.append(config)
        config = socks_config()
        config["outbounds"].append({"type": "socks", "tag": "engine", "server": "::1", "server_port": 1})
        cases.append(config)
        config = socks_config()
        config["outbounds"][0]["tag"] = "-bad"
        cases.append(config)
        config = socks_config()
        config["outbounds"] = [None]
        cases.append(config)
        config = socks_config()
        config["outbounds"] = [{"type": "block", "tag": "b" + str(index)} for index in range(17)]
        cases.append(config)
        for key, value in (
            ("interface", "eth0"),
            ("interface", "ozero-sbox"),
            ("iproute2_table_index", 254),
            ("iproute2_table_index", 20301),
            ("iproute2_rule_index", 1),
            ("iproute2_rule_index", True),
        ):
            config = bridge_config()
            config["outbounds"][0][key] = value
            cases.append(config)
        config = bridge_config()
        second = copy.deepcopy(config["outbounds"][0])
        second["tag"] = "second"
        config["outbounds"].append(second)
        cases.append(config)
        for index, config in enumerate(cases):
            with self.subTest(case=index):
                self.assert_rejected(config)
        config = socks_config()
        config["outbounds"][0]["server"] = "::1"
        self.helper.validate_singbox_run_request(run_request(config))

    def test_dns_is_limited_to_fakeip_and_protected_real_dns(self):
        cases = []
        for key, value in (("inet4_range", "0.0.0.0/0"), ("inet6_range", "::/0"), ("type", "udp")):
            config = socks_config()
            config["dns"]["servers"][0][key] = value
            cases.append(config)
        for key, value in (
            ("server", "203.0.113.53"),
            ("server_port", 5353),
            ("type", "tcp"),
            ("detour", "direct"),
            ("detour", "block"),
            ("detour", "missing"),
            ("tag", "ozero-fakeip"),
        ):
            config = socks_config()
            config["dns"]["servers"][1][key] = value
            cases.append(config)
        config = socks_config()
        config["dns"]["servers"][1]["bind_interface"] = BRIDGE_INTERFACE
        cases.append(config)
        config = socks_config()
        del config["dns"]["servers"][1]["detour"]
        config["dns"]["servers"][1]["bind_interface"] = BRIDGE_INTERFACE
        cases.append(config)
        config = bridge_config()
        config["dns"]["servers"][1]["bind_interface"] = "eth0"
        cases.append(config)
        config = socks_config()
        config["dns"]["servers"].append({"type": "local", "tag": "local"})
        cases.append(config)
        config = socks_config()
        config["dns"]["servers"][1] = "1.1.1.1"
        cases.append(config)
        config = socks_config()
        config["dns"]["final"] = "ozero-fakeip"
        cases.append(config)
        config = socks_config()
        config["dns"]["rules"] = []
        cases.append(config)
        config = socks_config()
        config["dns"]["strategy"] = "ipv4_only"
        cases.append(config)
        for index, config in enumerate(cases):
            with self.subTest(case=index):
                self.assert_rejected(config)

    def test_all_supported_dns_preset_servers_are_accepted_for_socks_and_bridge(self):
        for server in sorted(self.helper.SINGBOX_REAL_DNS_SERVERS):
            for config_factory in (socks_config, bridge_config):
                with self.subTest(server=server, mode=config_factory.__name__):
                    config = config_factory()
                    config["dns"]["servers"][1]["server"] = server
                    self.helper.validate_singbox_run_request(run_request(config))

    def test_route_options_and_rules_use_only_the_generated_vocabulary(self):
        cases = []
        for key, value in (
            ("rule_set", []),
            ("default_interface", "eth0"),
            ("default_mark", 1),
            ("auto_detect_interface", False),
            ("find_process", "yes"),
            ("final", "missing"),
            ("default_domain_resolver", "ozero-fakeip"),
        ):
            config = socks_config()
            config["route"][key] = value
            cases.append(config)
        config = socks_config()
        del config["route"]["rules"]
        cases.append(config)
        for rule in (
            {"action": "route", "outbound": "missing"},
            {"action": "route", "outbound": "direct", "preferred_by": ["direct"]},
            {"action": "route", "outbound": "engine", "rule_set": ["remote"]},
            {"action": "route", "outbound": "engine", "inbound": ["tun-in"]},
            {"action": "route", "outbound": "engine", "ip_cidr": ["not-an-ip"]},
            {"action": "route", "outbound": "engine", "ip_cidr": []},
            {"action": "route", "outbound": "engine", "domain": [""]},
            {"action": "route", "outbound": "engine", "domain": [7]},
            {"action": "route", "outbound": "engine", "domain": ["x"] * 513},
            {"action": "route-options", "override_address": "1.2.3.4"},
            {"action": "resolve", "server": "ozero-fakeip"},
            {"action": "sniff", "sniffer": ["http"]},
            {"action": "hijack-dns", "port": [443]},
            {"action": "reject"},
            "route",
        ):
            config = socks_config()
            config["route"]["rules"].append(rule)
            cases.append(config)
        config = socks_config()
        config["route"]["rules"].append({"action": "hijack-dns", "port": [53]})
        cases.append(config)
        config = bridge_config()
        config["route"]["rules"][-1]["preferred_by"] = ["direct"]
        cases.append(config)
        config = socks_config()
        config["route"]["rules"] = [{"action": "sniff"}] * 1025
        cases.append(config)
        for index, config in enumerate(cases):
            with self.subTest(case=index):
                self.assert_rejected(config)
        config = socks_config()
        del config["route"]["find_process"]
        del config["route"]["auto_detect_interface"]
        self.helper.validate_singbox_run_request(run_request(config))

    def test_run_lease_validation_checks_active_engine_for_bridge(self):
        policy = {"mode": "singbox-tun", "interfaceName": self.helper.POLICY_TUN_INTERFACE}
        with mock.patch.object(self.helper, "find_active_singbox_tun_lease", return_value=policy):
            self.assertIs(policy, self.helper.validate_singbox_run_leases(1000, None))

        lease_id = "12345678-1234-1234-1234-123456789abc"
        states = {
            lease_id: {
                "uid": 1000,
                "mode": "warp",
                "phase": "active",
                "interfaceName": BRIDGE_INTERFACE,
            },
        }
        with mock.patch.object(self.helper, "find_active_singbox_tun_lease", return_value=policy), \
                mock.patch.object(self.helper, "lease_files", return_value=[lease_id]), \
                mock.patch.object(self.helper, "read_state", side_effect=states.get):
            self.assertIs(policy, self.helper.validate_singbox_run_leases(1000, BRIDGE_INTERFACE))

        with mock.patch.object(self.helper, "find_active_singbox_tun_lease", return_value=policy), \
                mock.patch.object(self.helper, "lease_files", return_value=[]):
            with self.assertRaisesRegex(self.helper.HelperError, "active Ozero engine lease"):
                self.helper.validate_singbox_run_leases(1000, BRIDGE_INTERFACE)

    def test_run_lease_validation_skips_an_engine_lease_owned_by_another_user(self):
        policy = {"mode": "singbox-tun", "interfaceName": self.helper.POLICY_TUN_INTERFACE}
        lease_id = "12345678-1234-1234-1234-123456789abc"
        states = {
            lease_id: {
                "uid": 1001,
                "mode": "warp",
                "phase": "active",
                "interfaceName": BRIDGE_INTERFACE,
            },
        }
        with mock.patch.object(self.helper, "find_active_singbox_tun_lease", return_value=policy), \
                mock.patch.object(self.helper, "lease_files", return_value=[lease_id]), \
                mock.patch.object(self.helper, "read_state", side_effect=states.get):
            with self.assertRaisesRegex(self.helper.HelperError, "active Ozero engine lease"):
                self.helper.validate_singbox_run_leases(1000, BRIDGE_INTERFACE)

    def test_run_lease_validation_skips_unreadable_state_before_matching_engine_lease(self):
        policy = {"mode": "singbox-tun", "interfaceName": self.helper.POLICY_TUN_INTERFACE}
        missing_id = "12345678-1234-1234-1234-123456789abc"
        matching_id = "87654321-4321-4321-4321-cba987654321"
        states = {
            matching_id: {
                "uid": 1000,
                "mode": "warp",
                "phase": "active",
                "interfaceName": BRIDGE_INTERFACE,
            },
        }
        with mock.patch.object(self.helper, "find_active_singbox_tun_lease", return_value=policy), \
                mock.patch.object(self.helper, "lease_files", return_value=[missing_id, matching_id]), \
                mock.patch.object(self.helper, "read_state", side_effect=states.get):
            self.assertIs(policy, self.helper.validate_singbox_run_leases(1000, BRIDGE_INTERFACE))

    def test_session_payload_dispatch_accepts_singbox_run(self):
        validated = self.helper.validate_session_start_payload(run_request(socks_config()), 1000)

        self.assertEqual("singbox-run", validated["mode"])


class ExtractedSingboxRunValidationTest(SingboxRunValidationTest):
    helper = source_helper


class SingboxRunLeaseTest(unittest.TestCase):
    def state(self, mode, interface_name, uid=1000, phase="active"):
        return {
            "mode": mode,
            "uid": uid,
            "phase": phase,
            "interfaceName": interface_name,
            "uuid": f"lease-{mode}-{interface_name}-{uid}",
        }

    def run_leases(self, states, bridge_interface):
        with mock.patch.object(helper, "lease_files", return_value=list(states)), mock.patch.object(
            helper, "read_state", side_effect=lambda lease_id: states[lease_id]
        ):
            helper.validate_singbox_run_leases(1000, bridge_interface)

    def test_policy_device_and_bridge_interface_must_be_leased_by_the_caller(self):
        device = self.state("singbox-tun", "ozero-sbox")
        self.run_leases({"a": device}, None)
        for mode in ("warp", "fptn-tun", "urnetwork-tun"):
            self.run_leases({"a": device, "b": self.state(mode, BRIDGE_INTERFACE)}, BRIDGE_INTERFACE)
        for states in (
            {},
            {"a": self.state("singbox-tun", "ozero-sbox", uid=1001)},
            {"a": device, "b": self.state("warp", BRIDGE_INTERFACE, uid=1001)},
            {"a": device, "b": self.state("warp", BRIDGE_INTERFACE, phase="starting")},
            {"a": device, "b": self.state("warp", "ozero-other")},
            {"a": device, "b": self.state("routes", BRIDGE_INTERFACE)},
            {"a": device, "b": None},
        ):
            with self.subTest(states=states), self.assertRaises(helper.HelperError):
                self.run_leases(states, BRIDGE_INTERFACE if len(states) > 1 or not states else None)

    def test_policy_tun_cleanup_stops_only_its_recorded_routes_then_owned_interface(self):
        policy = self.state("singbox-tun", helper.POLICY_TUN_INTERFACE)
        policy["uuid"] = "policy-lease"
        route = {
            "uuid": "policy-route",
            "uid": 1000,
            "mode": "routes",
            "tunnelUuid": "policy-lease",
            "plan": {"interfaceName": helper.POLICY_TUN_INTERFACE},
        }
        foreign_route = {
            "uuid": "foreign-route",
            "uid": 1001,
            "mode": "routes",
            "tunnelUuid": "policy-lease",
            "plan": {"interfaceName": helper.POLICY_TUN_INTERFACE},
        }
        states = {"policy-lease": policy, "policy-route": route, "foreign-route": foreign_route}
        stopped = []

        with mock.patch.object(helper, "lease_lock", side_effect=lambda: contextlib.nullcontext()), \
                mock.patch.object(helper, "lease_files", return_value=list(states)), \
                mock.patch.object(helper, "read_state", side_effect=lambda lease_id: states[lease_id]), \
                mock.patch.object(helper, "stop_owned_lease", side_effect=lambda lease_id, uid: stopped.append((lease_id, uid))):
            helper.cleanup_singbox_policy_tun("policy-lease", 1000)

        self.assertEqual([("policy-route", 1000), ("policy-lease", 1000)], stopped)

    def test_policy_tun_cleanup_refuses_a_mismatched_lease_identity(self):
        mismatched = self.state("singbox-tun", helper.POLICY_TUN_INTERFACE, uid=1001)
        with mock.patch.object(helper, "lease_lock", side_effect=lambda: contextlib.nullcontext()), \
                mock.patch.object(helper, "read_state", return_value=mismatched), \
                mock.patch.object(helper, "stop_owned_lease") as stop_owned:
            with self.assertRaisesRegex(helper.HelperError, "identity changed"):
                helper.cleanup_singbox_policy_tun(mismatched["uuid"], 1000)

        stop_owned.assert_not_called()

    def test_duplicate_classifier_start_is_rejected_before_any_second_process_launch(self):
        request = helper.validate_singbox_run_request(run_request(socks_config()))
        state = {"uuid": POLICY_ID, "parentUuid": None}
        writes = []

        def persist(value):
            writes.append(dict(value))
            state.update(value)

        process = mock.Mock(pid=4321)
        with mock.patch.object(helper, "validate_installation"), \
                mock.patch.object(helper, "lease_lock", side_effect=contextlib.nullcontext), \
                mock.patch.object(helper, "validate_singbox_run_leases", side_effect=lambda *_: dict(state)), \
                mock.patch.object(helper, "write_state", side_effect=persist), \
                mock.patch.object(helper, "start_singbox_process", return_value=(process, 77)) as start, \
                mock.patch.object(helper, "wait_for_singbox_process_privileges", return_value=True), \
                mock.patch.object(helper, "monitor_managed_process", return_value=None):
            helper.start_singbox_run_lease(CLASSIFIER_ID, 1000, 1000, request, threading.Event())
            for duplicate_id in (CLASSIFIER_ID, "87654321-4321-4321-8321-cba987654321"):
                with self.assertRaisesRegex(helper.HelperError, "already owns a classifier"):
                    helper.start_singbox_run_lease(duplicate_id, 1000, 1000, request, threading.Event())
            self.assertEqual(CLASSIFIER_ID, state["classifierUuid"])
            self.assertEqual([state], writes)
            start.assert_called_once_with(1000, 1000, request["config"], fingerprints_out=[])

    def test_classifier_cleanup_rejects_stale_owner(self):
        active = {
            "uuid": POLICY_ID, "uid": 1000, "mode": "singbox-tun",
            "interfaceName": helper.POLICY_TUN_INTERFACE, "classifierUuid": CLASSIFIER_ID,
        }
        with mock.patch.object(helper, "lease_lock", side_effect=contextlib.nullcontext), \
                mock.patch.object(helper, "read_state", return_value=active), \
                mock.patch.object(helper, "stop_owned_lease") as stop:
            with self.assertRaisesRegex(helper.HelperError, "identity changed"):
                helper.cleanup_singbox_policy_tun(POLICY_ID, 1000, "87654321-4321-4321-8321-cba987654321")
            stop.assert_not_called()

    def test_retained_guard_checks_both_route_ownership_and_exact_early_rules(self):
        family = 4
        operations = [
            {"kind": "bypass_rule", "family": family, "value": "192.0.2.1/32"},
            {"kind": "tunnel_route", "family": family, "value": "0.0.0.0/1"},
        ]
        routes = [
            {"type": "unreachable", "dst": "default", "metric": helper.ROUTE_GUARD_METRIC},
            {"dst": "0.0.0.0/1", "dev": helper.POLICY_TUN_INTERFACE},
        ]
        rules = [
            {"priority": 0, "src": "all", "table": "local"},
            {"priority": helper.BYPASS_PRIORITY, "src": "all", "dst": "192.0.2.1", "table": "main"},
            {"priority": helper.MARK_PRIORITY, "src": "all", "fwmark": hex(helper.FWMARK), "table": "main"},
            {"priority": helper.TUNNEL_PRIORITY, "src": "all", "table": str(helper.ROUTE_TABLE)},
            {"priority": 32766, "src": "all", "table": "main"},
        ]
        with mock.patch.object(helper, "query_ip_json", side_effect=[routes, rules]) as query:
            helper.require_retained_guard_family(family, operations, None)
        self.assertEqual(mock.call(["-N", "-4", "rule", "show"]), query.call_args_list[-1])
        relay = {"ipv6Enabled": True, "applied": [{"kind": "tgwss_mark_rule", "family": family}]}
        relay_rule = {"priority": helper.TGWSS_MARK_PRIORITY, "src": "all", "fwmark": hex(helper.TGWSS_FWMARK),
                      "table": str(helper.TGWSS_ROUTE_TABLE)}
        with mock.patch.object(helper, "query_ip_json", side_effect=[routes, rules + [relay_rule]]):
            helper.require_retained_guard_family(family, operations, relay)
        with mock.patch.object(helper, "query_ip_json", side_effect=[routes, rules]), \
                self.assertRaisesRegex(helper.HelperError, "incomplete"):
            helper.require_retained_guard_family(family, operations, relay)
        for broken_routes, broken_rules in (
            ([], rules),
            (routes[:1], rules),
            ([dict(routes[0], dev="lo"), routes[1]], rules),
            (routes + [{"dst": "203.0.113.0/24", "dev": "lab-decoy"}], rules),
            (routes + [{"dst": "203.0.113.0/24", "dev": "lab-decoy", "gateway": "192.0.2.1"}], rules),
            (routes, rules[:1] + rules[2:]),
            (routes, rules[:2] + [dict(rules[2], fwmask="0xff")] + rules[3:]),
            (routes, rules[:3] + [dict(rules[3], lookup="main")] + rules[4:]),
            (routes, rules + [rules[3]]),
            (routes, rules + [{"priority": 100, "src": "all", "table": "main"}]),
        ):
            with self.subTest(routes=broken_routes, rules=broken_rules), \
                    mock.patch.object(helper, "query_ip_json", side_effect=[broken_routes, broken_rules]), \
                    mock.patch.object(helper, "inactive_early_lookup", return_value=False), \
                    mock.patch.object(helper, "inert_early_control_flow", return_value=False), \
                    self.assertRaises(helper.HelperError):
                helper.require_retained_guard_family(family, operations, None)

    def test_recovery_accepts_iprule_json_subnet_prefix_only_when_it_matches_the_owned_bypass(self):
        for family, destination, prefix in ((4, "192.168.0.0", 16), (6, "fd00::", 8)):
            operations = [{"kind": "bypass_rule", "family": family, "value": f"{destination}/{prefix}"}]
            routes = [{"type": "unreachable", "dst": "default", "metric": helper.ROUTE_GUARD_METRIC}]
            if family == 6:
                routes[0]["dev"] = "lo"
            bypass = {"priority": helper.BYPASS_PRIORITY, "src": "all", "dst": destination,
                      "dstlen": prefix, "table": "main"}
            required = [
                {"priority": helper.MARK_PRIORITY, "src": "all", "fwmark": hex(helper.FWMARK), "table": "main"},
                {"priority": helper.TUNNEL_PRIORITY, "src": "all", "table": str(helper.ROUTE_TABLE)},
            ]
            for accepted in (bypass, dict(bypass, dst=f"{destination}/{prefix}")):
                with mock.patch.object(helper, "query_ip_json", side_effect=[routes, [accepted] + required]):
                    helper.require_retained_guard_family(family, operations, None)
            for rejected in (
                dict(bypass, dstlen=prefix - 1), dict(bypass, dstlen=True),
                dict(bypass, dstlen=0), dict(bypass, dstlen=129), dict(bypass, dstlen=None),
                dict(bypass, dst=f"{destination}/{prefix + 1}"), dict(bypass, dst=123),
                dict(bypass, src="all", srclen=1),
                dict(bypass, dst="192.168.0.1" if family == 4 else "fd00::1"),
            ):
                with self.subTest(family=family, rejected=rejected), \
                        mock.patch.object(helper, "query_ip_json", side_effect=[routes, [rejected] + required]), \
                        self.assertRaises(helper.HelperError):
                    helper.require_retained_guard_family(family, operations, None)

    def test_retained_full_warp_relay_accepts_only_its_exact_guard_table_and_egress(self):
        for family, prefix in ((4, "0.0.0.0/0"), (6, "::/0")):
            operations = [{"kind": "tgwss_target_route", "family": family, "value": prefix}]
            guard = {"type": "unreachable", "dst": "default", "metric": helper.ROUTE_GUARD_METRIC}
            if family == 6:
                guard["dev"] = "lo"
            target = {"dst": "default", "dev": BRIDGE_INTERFACE}
            for routes in ([guard, target], [guard, dict(target, dst=prefix)]):
                with mock.patch.object(helper, "query_ip_json", return_value=routes) as query:
                    helper.require_retained_route_table(
                        family, helper.TGWSS_ROUTE_TABLE, operations, "tgwss_target_route", BRIDGE_INTERFACE,
                    )
                query.assert_called_once_with(
                    ["-" + str(family), "route", "show", "table", str(helper.TGWSS_ROUTE_TABLE)],
                    allow_missing=True,
                )
            for routes in (
                [target], [guard], [guard, dict(target, dev="lab-decoy")],
                [guard, dict(target, gateway="192.0.2.1")],
                [guard, target, {"dst": "203.0.113.0/24" if family == 4 else "2001:db8::/64", "dev": "lab-decoy"}],
            ):
                with self.subTest(family=family, routes=routes), \
                        mock.patch.object(helper, "query_ip_json", return_value=routes), \
                        self.assertRaisesRegex(helper.HelperError, "WARP relay"):
                    helper.require_retained_route_table(
                        family, helper.TGWSS_ROUTE_TABLE, operations, "tgwss_target_route", BRIDGE_INTERFACE,
                    )
        with mock.patch.object(helper, "query_ip_json", return_value=[]):
            helper.require_retained_route_table(
                6, helper.TGWSS_ROUTE_TABLE, [], "tgwss_target_route", BRIDGE_INTERFACE, active=False,
            )
        with mock.patch.object(helper, "query_ip_json", return_value=[{"dst": "default", "dev": "lab-decoy"}]), \
                self.assertRaisesRegex(helper.HelperError, "disabled WARP relay"):
            helper.require_retained_route_table(
                6, helper.TGWSS_ROUTE_TABLE, [], "tgwss_target_route", BRIDGE_INTERFACE, active=False,
            )

    def test_recovery_checks_the_relay_table_in_addition_to_the_policy_guard(self):
        policy = {"uuid": POLICY_ID, "interfaceName": helper.POLICY_TUN_INTERFACE}
        route = {"mode": "routes", "uid": 1000, "phase": "active", "tunnelUuid": POLICY_ID,
                 "linkIndex": 7, "plan": {}, "applied": []}
        relay = {"interfaceName": BRIDGE_INTERFACE, "ipv6Enabled": False, "applied": []}
        with mock.patch.object(helper, "lease_files", return_value=[CLASSIFIER_ID]), \
                mock.patch.object(helper, "read_state", return_value=route), \
                mock.patch.object(helper, "tunnel_link_matches", return_value=True), \
                mock.patch.object(helper, "ensure_singbox_tun_interface"), \
                mock.patch.object(helper, "require_retained_dns_guard"), \
                mock.patch.object(helper, "find_owned_full_warp_relay", return_value=relay), \
                mock.patch.object(helper, "require_retained_guard_family") as main, \
                mock.patch.object(helper, "require_retained_route_table") as guard:
            helper.require_retained_classifier_guard(policy, 1000)
            self.assertEqual([mock.call(4, [], relay), mock.call(6, [], relay)], main.call_args_list)
            self.assertEqual([
                mock.call(4, helper.TGWSS_ROUTE_TABLE, [], "tgwss_target_route", BRIDGE_INTERFACE, active=True),
                mock.call(6, helper.TGWSS_ROUTE_TABLE, [], "tgwss_target_route", BRIDGE_INTERFACE, active=False),
            ], guard.call_args_list)

    def test_recovery_uses_only_exact_active_route_owner_and_checks_both_families(self):
        policy = {"uuid": POLICY_ID, "interfaceName": helper.POLICY_TUN_INTERFACE}
        route = {
            "uuid": CLASSIFIER_ID, "mode": "routes", "uid": 1000, "phase": "active",
            "tunnelUuid": POLICY_ID, "linkIndex": 7, "plan": {}, "applied": [],
        }
        distractors = {
            "none": None, "wrong-uid": dict(route, uid=1001), "wrong-mode": dict(route, mode="hev"),
            "wrong-phase": dict(route, phase="failed"), "wrong-tunnel": dict(route, tunnelUuid=CLASSIFIER_ID),
        }
        for entries, link_matches, expected_error in (
            (dict(distractors, owned=route), True, None),
            (distractors, True, "route guard is unavailable"),
            (dict(distractors, owned=route, duplicate=route), True, "route guard is unavailable"),
            (dict(distractors, owned=route), False, "link identity changed"),
        ):
            with self.subTest(entries=entries, link_matches=link_matches), \
                    mock.patch.object(helper, "lease_files", return_value=list(entries)), \
                    mock.patch.object(helper, "read_state", side_effect=entries.get), \
                    mock.patch.object(helper, "tunnel_link_matches", return_value=link_matches), \
                    mock.patch.object(helper, "ensure_singbox_tun_interface") as verify_link, \
                    mock.patch.object(helper, "require_retained_dns_guard") as verify_dns, \
                    mock.patch.object(helper, "find_owned_full_warp_relay", return_value=None), \
                    mock.patch.object(helper, "require_retained_guard_family") as verify_routes:
                if expected_error:
                    with self.assertRaisesRegex(helper.HelperError, expected_error):
                        helper.require_retained_classifier_guard(policy, 1000)
                    verify_link.assert_not_called()
                    verify_dns.assert_not_called()
                    verify_routes.assert_not_called()
                else:
                    helper.require_retained_classifier_guard(policy, 1000)
                    verify_link.assert_called_once_with(policy, route["plan"], allow_missing_addresses=True)
                    verify_dns.assert_called_once_with(route)
                    self.assertEqual([mock.call(4, [], None), mock.call(6, [], None)], verify_routes.call_args_list)

    def test_recovery_rejects_ambiguous_kernel_output_and_accepts_only_exact_inline_mark(self):
        family = 6
        operations = [{"kind": "bypass_rule", "family": family, "value": "2001:db8::1/128"},
                      {"kind": "tunnel_route", "family": family, "value": "::/1"}]
        # Real IPv6 kernels install reject routes with a loopback output device.
        routes = [{"type": "unreachable", "dst": "default", "metric": helper.ROUTE_GUARD_METRIC,
                   "dev": "lo", "pref": "medium"},
                  {"dst": "::/1", "dev": helper.POLICY_TUN_INTERFACE}]
        rules = [
            {"priority": 0, "src": "all", "table": "local"},
            {"pref": helper.BYPASS_PRIORITY, "src": "all", "dst": "2001:db8:0:0::1", "table": 254},
            {"pref": helper.MARK_PRIORITY, "fwmark": hex(helper.FWMARK) + "/0xffffffff", "lookup": "main"},
            {"pref": helper.TUNNEL_PRIORITY, "lookup": helper.ROUTE_TABLE},
        ]
        with mock.patch.object(helper, "query_ip_json", side_effect=[routes, rules]):
            helper.require_retained_guard_family(family, operations, {"ipv6Enabled": False})
        no_dev = [{key: value for key, value in routes[0].items() if key != "dev"}, routes[1]]
        with mock.patch.object(helper, "query_ip_json", side_effect=[no_dev, rules]):
            helper.require_retained_guard_family(family, operations, {"ipv6Enabled": False})
        for bad_routes, bad_rules in (
            ([dict(routes[0], dev="lab-decoy"), routes[1]], rules),
            ([dict(routes[0], **{"from": "2001:db8::/64"}), routes[1]], rules),
            ([dict(routes[0], tos="0x10"), routes[1]], rules),
            ([routes[0], dict(routes[1], **{"from": "2001:db8::/64"})], rules),
            ([routes[0], dict(routes[1], src="2001:db8::/64")], rules),
            ({"error": "unavailable"}, rules),
            (routes + ["not-a-route"], rules),
            (routes + [{"dst": "not-cidr", "dev": helper.POLICY_TUN_INTERFACE}], rules),
            (routes, {"error": "unavailable"}),
            (routes, rules + [None]),
            (routes, rules + [{"table": "main"}]),
            (routes, rules[:1] + [dict(rules[1], dst="invalid")] + rules[2:]),
            (routes, rules[:2] + [dict(rules[2], fwmark=hex(helper.FWMARK) + "/0xff", fwmask="0xffffffff")] + rules[3:]),
        ):
            with self.subTest(routes=bad_routes, rules=bad_rules), \
                    mock.patch.object(helper, "query_ip_json", side_effect=[bad_routes, bad_rules]), \
                    self.assertRaises(helper.HelperError):
                helper.require_retained_guard_family(family, operations, None)

    def test_recovery_dns_refuses_backend_drift_and_invalid_link_or_ip(self):
        state = {"uuid": POLICY_ID, "linkIndex": 7, "dnsBackend": "resolved",
                 "plan": {"interfaceName": helper.POLICY_TUN_INTERFACE, "dnsServers": ["1.1.1.1"]}}
        with mock.patch.object(helper, "warp_dns_backend") as backend:
            helper.require_retained_dns_guard(dict(state, plan=dict(state["plan"], dnsServers=[])))
            backend.assert_not_called()
        for actual_backend, expected_backend in (("nftables", "resolved"), ("unexpected", "unexpected")):
            with self.subTest(actual=actual_backend, expected=expected_backend), \
                    mock.patch.object(helper, "warp_dns_backend", return_value=actual_backend), \
                    self.assertRaises(helper.HelperError):
                helper.require_retained_dns_guard(dict(state, dnsBackend=expected_backend))
        for output in ("Link 8 (wrong): 1.1.1.1", f"Link 7 ({helper.POLICY_TUN_INTERFACE}): invalid"):
            with self.subTest(output=output), \
                    mock.patch.object(helper, "warp_dns_backend", return_value="resolved"), \
                    mock.patch.object(helper, "validate_installed_executable"), \
                    mock.patch.object(helper, "verify_system_dns"), \
                    mock.patch.object(helper, "validate_resolved_dns_root_exclusive"), \
                    mock.patch.object(helper, "resolved_status", return_value=mock.Mock(stdout=output.encode())), \
                    self.assertRaises(helper.HelperError):
                helper.require_retained_dns_guard(state)

    def test_classifier_owner_must_not_alias_policy_or_parent_or_marked_process(self):
        parent = "00000000-0000-4000-8000-000000000001"
        marked = "00000000-0000-4000-8000-000000000002"
        state = {"uuid": POLICY_ID, "parentUuid": parent, "byeDpiUuid": marked}
        with mock.patch.object(helper, "write_state") as write:
            for alias in (POLICY_ID, parent, marked):
                with self.subTest(alias=alias), self.assertRaisesRegex(helper.HelperError, "identity is invalid"):
                    helper.claim_singbox_classifier(state, alias)
            write.assert_not_called()

    def test_retained_dns_guard_rejects_changed_nft_and_resolved_state(self):
        state = {"uuid": POLICY_ID, "linkIndex": 7, "dnsBackend": "nftables",
                 "plan": {"interfaceName": helper.POLICY_TUN_INTERFACE, "dnsServers": ["1.1.1.1"]},
                 "dnsGuardFingerprint": "a" * 64}

        def owned_nft(_owner, hashes):
            hashes.append("a" * 64)
            return 7

        with mock.patch.object(helper, "warp_dns_backend", return_value="nftables"), \
                mock.patch.object(helper, "validate_installed_executable"), \
                mock.patch.object(helper, "nft_dns_redirect_handle", side_effect=owned_nft):
            helper.require_retained_dns_guard(state)
            with self.assertRaises(helper.HelperError):
                helper.require_retained_dns_guard(dict(state, dnsGuardFingerprint="b" * 64))

        resolved = dict(state, dnsBackend="resolved")
        prefix = f"Link 7 ({helper.POLICY_TUN_INTERFACE}): "
        def response(value):
            return mock.Mock(stdout=(prefix + value).encode())
        with mock.patch.object(helper, "warp_dns_backend", return_value="resolved"), \
                mock.patch.object(helper, "validate_installed_executable"), \
                mock.patch.object(helper, "verify_system_dns") as verify, \
                mock.patch.object(helper, "validate_resolved_dns_root_exclusive") as exclusive, \
                mock.patch.object(helper, "resolved_status", side_effect=[response("1.1.1.1"), response("~."), response("yes")]):
            helper.require_retained_dns_guard(resolved)
            verify.assert_called_once_with(["1.1.1.1"])
            exclusive.assert_called_once_with(helper.POLICY_TUN_INTERFACE)
        with mock.patch.object(helper, "warp_dns_backend", return_value="resolved"), \
                mock.patch.object(helper, "validate_installed_executable"), \
                mock.patch.object(helper, "verify_system_dns"), \
                mock.patch.object(helper, "validate_resolved_dns_root_exclusive"), \
                mock.patch.object(helper, "resolved_status", side_effect=[response("1.1.1.1"), response("~."), response("no")]), \
                self.assertRaisesRegex(helper.HelperError, "settings changed"):
            helper.require_retained_dns_guard(resolved)


class SingboxRunProcessTest(unittest.TestCase):
    def test_changed_fingerprint_rejects_before_process_launch_and_closes_prepared_descriptors(self):
        descriptor = os.memfd_create("synthetic-rules", os.MFD_CLOEXEC)
        def materialize(_config, _uid, fingerprints):
            fingerprints.append("actual-rule-bytes")
            return "{}", [descriptor]
        with mock.patch.object(helper, "materialize_singbox_rule_sets", side_effect=materialize), \
                mock.patch.object(helper.os, "stat", return_value=mock.Mock(
                    st_dev=1, st_ino=2, st_size=3, st_mtime_ns=4, st_ctime_ns=5,
                )), \
                mock.patch.object(helper, "launch_parent_bound_process") as launch, \
                self.assertRaisesRegex(helper.HelperError, "rule-set content or runtime changed"):
            helper.start_singbox_process(1000, 1000, "{}", expected_fingerprints=("different-rule-bytes",))
        launch.assert_not_called()
        with self.assertRaises(OSError):
            os.fstat(descriptor)

    def test_classifier_restart_uses_immutable_request_and_keeps_cleanup_owner(self):
        first = mock.Mock(pid=4321)
        first.poll.return_value = 17
        second = mock.Mock(pid=4322)
        second.poll.return_value = 0
        request = helper.validate_singbox_run_request(run_request(socks_config()))
        original = request["config"]
        state = {"uuid": POLICY_ID, "parentUuid": None}
        with mock.patch.object(helper, "validate_installation"), \
                mock.patch.object(helper, "lease_lock", side_effect=contextlib.nullcontext), \
                mock.patch.object(helper, "validate_singbox_run_leases", side_effect=lambda *_: dict(state)), \
                mock.patch.object(helper, "write_state", side_effect=state.update), \
                mock.patch.object(helper, "start_singbox_process", side_effect=[(first, 77), (second, 78)]) as start, \
                mock.patch.object(helper, "wait_for_singbox_process_privileges", return_value=True), \
                mock.patch.object(helper, "require_retained_classifier_guard") as guard, \
                mock.patch.object(helper, "monitor_managed_process", return_value=None), \
                mock.patch.object(helper, "terminate_started_process") as terminate, \
                mock.patch.object(helper, "cleanup_singbox_policy_tun") as cleanup:
            lease = helper.start_singbox_run_lease(CLASSIFIER_ID, 1000, 1000, request, threading.Event())
            old_monitor = lease._stop_requested
            self.assertTrue(lease.cleanup_after_exit(old_monitor))
            request["config"] = "{}"
            lease.restart_after_exit(threading.Event())
            self.assertEqual({"ready": "READY", "pid": 4322}, lease.result)
            self.assertFalse(lease.cleanup_after_exit(old_monitor))
            self.assertEqual([
                mock.call(1000, 1000, original, fingerprints_out=[]),
                mock.call(1000, 1000, original, expected_fingerprints=()),
            ], start.call_args_list)
            guard.assert_called_once_with(state, 1000)
            cleanup.assert_not_called()
            lease.stop()
            terminate.assert_called_once_with(second)
            cleanup.assert_called_once_with(POLICY_ID, 1000, CLASSIFIER_ID)

    def test_classifier_restart_refuses_missing_guard_and_does_not_remove_policy(self):
        first = mock.Mock(pid=4321)
        first.poll.return_value = 17
        request = helper.validate_singbox_run_request(run_request(socks_config()))
        state = {"uuid": POLICY_ID, "parentUuid": None}
        with mock.patch.object(helper, "validate_installation"), \
                mock.patch.object(helper, "lease_lock", side_effect=contextlib.nullcontext), \
                mock.patch.object(helper, "validate_singbox_run_leases", side_effect=lambda *_: dict(state)), \
                mock.patch.object(helper, "write_state", side_effect=state.update), \
                mock.patch.object(helper, "start_singbox_process", return_value=(first, 77)) as start, \
                mock.patch.object(helper, "wait_for_singbox_process_privileges", return_value=True), \
                mock.patch.object(helper, "require_retained_classifier_guard", side_effect=helper.HelperError("guard missing")), \
                mock.patch.object(helper, "monitor_managed_process", return_value=None), \
                mock.patch.object(helper, "terminate_started_process") as terminate, \
                mock.patch.object(helper, "cleanup_singbox_policy_tun") as cleanup:
            lease = helper.start_singbox_run_lease(CLASSIFIER_ID, 1000, 1000, request, threading.Event())
            self.assertTrue(lease.cleanup_after_exit())
            with self.assertRaisesRegex(helper.HelperError, "guard missing"):
                lease.restart_after_exit(threading.Event())
            lease.retain_failed_restart()
            self.assertTrue(lease.can_restart())
            start.assert_called_once()
            cleanup.assert_not_called()
            lease.stop()
            cleanup.assert_called_once_with(POLICY_ID, 1000, CLASSIFIER_ID)

    def test_retained_restart_rejects_changed_owner_cancelled_start_and_unverified_replacement(self):
        first = mock.Mock(pid=4321)
        second = mock.Mock(pid=4322)
        request = helper.validate_singbox_run_request(run_request(socks_config()))
        first.poll.return_value = 17
        second.poll.return_value = 19
        state = {"uuid": POLICY_ID, "parentUuid": None}
        with mock.patch.object(helper, "validate_installation"), \
                mock.patch.object(helper, "lease_lock", side_effect=contextlib.nullcontext), \
                mock.patch.object(helper, "validate_singbox_run_leases", side_effect=lambda *_: dict(state)), \
                mock.patch.object(helper, "write_state", side_effect=state.update), \
                mock.patch.object(helper, "start_singbox_process", side_effect=[(first, 77), (second, 78)]) as start, \
                mock.patch.object(helper, "wait_for_singbox_process_privileges", side_effect=[True, False]), \
                mock.patch.object(helper, "require_retained_classifier_guard"), \
                mock.patch.object(helper, "monitor_managed_process", return_value=None), \
                mock.patch.object(helper, "terminate_started_process") as terminate, \
                mock.patch.object(helper, "cleanup_singbox_policy_tun") as cleanup:
            lease = helper.start_singbox_run_lease(CLASSIFIER_ID, 1000, 1000, request, threading.Event())
            self.assertTrue(lease.cleanup_after_exit())
            first.poll.return_value = None
            with self.assertRaisesRegex(helper.HelperError, "has not exited"):
                lease.restart_after_exit(threading.Event())
            lease.retain_failed_restart()
            first.poll.return_value = 17
            state["classifierUuid"] = "00000000-0000-4000-8000-000000000003"
            with self.assertRaisesRegex(helper.HelperError, "identity changed"):
                lease.restart_after_exit(threading.Event())
            lease.retain_failed_restart()
            state["classifierUuid"] = CLASSIFIER_ID
            cancel = threading.Event()
            with mock.patch.object(helper, "require_retained_classifier_guard", side_effect=lambda *_: cancel.set()), \
                    self.assertRaisesRegex(helper.HelperError, "cancelled"):
                lease.restart_after_exit(cancel)
            lease.retain_failed_restart()
            self.assertEqual(1, start.call_count)
            with self.assertRaisesRegex(helper.HelperError, "verified process identity"):
                lease.restart_after_exit(threading.Event())
            lease.retain_failed_restart()
            self.assertTrue(lease.can_restart())
            self.assertEqual(2, start.call_count)
            cleanup.assert_not_called()
            lease.stop()
            cleanup.assert_called_once_with(POLICY_ID, 1000, CLASSIFIER_ID)
            terminate.assert_called_with(second)

    def test_start_launches_after_lease_checks_and_returns_a_monitored_lease(self):
        process = mock.Mock(pid=4321)
        events = []
        request = helper.validate_singbox_run_request(run_request(bridge_config()))
        route_state = {"uuid": "87654321-4321-4321-8321-cba987654321", "plan": {"bridgeRouteTables": [20300]}}
        launch_config = helper.bridge_config_with_owned_names(request["config"], route_state)
        with mock.patch.object(helper, "validate_installation", side_effect=lambda **kw: events.append(("install", kw))), \
                mock.patch.object(helper, "lease_lock", side_effect=lambda: contextlib.nullcontext()), \
                mock.patch.object(helper, "lease_files", return_value=[]), \
                mock.patch.object(helper, "validate_singbox_run_leases",
                                  side_effect=lambda uid, iface, addresses: events.append(("leases", uid, iface, addresses)) or {"uuid": POLICY_ID}), \
                mock.patch.object(helper, "find_policy_route_guard", return_value=route_state), \
                mock.patch.object(helper, "prepare_bridge_probe_lookups",
                                  side_effect=lambda route, policy, iface: events.append(("probe", route, policy["uuid"], iface))), \
                mock.patch.object(helper, "prepare_bridge_host_state",
                                  side_effect=lambda state: events.append(("host", state))), \
                mock.patch.object(helper, "write_state"), \
                mock.patch.object(helper, "start_singbox_process", return_value=(process, 77)) as start, \
                mock.patch.object(helper, "wait_for_singbox_process_privileges", return_value=True), \
                mock.patch.object(helper, "monitor_managed_process", return_value="monitor") as monitor, \
                mock.patch.object(helper, "terminate_started_process") as terminate, \
                mock.patch.object(helper, "cleanup_singbox_policy_tun") as cleanup_policy:
            lease = helper.start_session_lease(CLASSIFIER_ID, 1000, 1000, request, threading.Event(), None)
            lease.stop()

        self.assertEqual({"ready": "READY", "pid": 4321}, lease.result)
        self.assertEqual([("install", {"require_singbox": True}), ("leases", 1000, BRIDGE_INTERFACE, helper.POLICY_TUN_ADDRESSES),
                          ("probe", route_state, POLICY_ID, BRIDGE_INTERFACE), ("host", route_state)], events)
        self.assertEqual("ozb8765432140x", json.loads(launch_config)["outbounds"][0]["bridge_name"])
        self.assertNotIn("bridge_name", json.loads(request["config"])["outbounds"][0])
        start.assert_called_once_with(1000, 1000, launch_config, fingerprints_out=[])
        monitor.assert_called_once_with(CLASSIFIER_ID, 1000, process, "singbox-run")
        terminate.assert_called_once_with(process)
        cleanup_policy.assert_called_once_with(POLICY_ID, 1000, CLASSIFIER_ID)

    def test_classifier_exit_reports_failure_without_removing_routes_until_explicit_stop(self):
        process = mock.Mock(pid=4321)
        process.poll.return_value = 17
        request = helper.validate_singbox_run_request(run_request(socks_config()))
        output = io.StringIO()
        broker = helper.SessionBroker(1000, 1000, 0, output)
        with mock.patch.object(helper, "validate_installation"), \
                mock.patch.object(helper, "lease_lock", side_effect=lambda: contextlib.nullcontext()), \
                mock.patch.object(helper, "validate_singbox_run_leases", return_value={"uuid": POLICY_ID}), \
                mock.patch.object(helper, "write_state"), \
                mock.patch.object(helper, "start_singbox_process", return_value=(process, 77)), \
                mock.patch.object(helper, "wait_for_singbox_process_privileges", return_value=True), \
                mock.patch.object(helper, "terminate_started_process") as terminate, \
                mock.patch.object(helper, "cleanup_singbox_policy_tun") as cleanup:
            lease = helper.start_singbox_run_lease(CLASSIFIER_ID, 1000, 1000, request, threading.Event())
            broker._leases[CLASSIFIER_ID] = lease
            broker._on_exit(CLASSIFIER_ID, 17, lease)
            broker._on_exit(CLASSIFIER_ID, 17, lease)
            terminate.assert_not_called()
            cleanup.assert_not_called()
            self.assertIs(lease, broker._leases[CLASSIFIER_ID])
            self.assertEqual([{"event": "exit", "leaseId": CLASSIFIER_ID, "exitCode": 17}],
                             [json.loads(line) for line in output.getvalue().splitlines()])
            lease.stop()
            lease.stop()
            terminate.assert_called_once_with(process)
            cleanup.assert_called_once_with(POLICY_ID, 1000, CLASSIFIER_ID)

    def test_scoped_numeric_socks_launch_requires_the_exact_active_marked_listener(self):
        request = helper.validate_singbox_run_request(run_request(socks_config()))
        request["numericSocksPort"] = 24001
        for policy, listener in (({"uuid": POLICY_ID}, None),
                                 ({"uuid": POLICY_ID, "byeDpiUuid": "marked"}, {"listenPort": 24002}),
                                 ({"uuid": POLICY_ID, "byeDpiUuid": "marked"}, {"listenPort": 24001})):
            with self.subTest(policy=policy, listener=listener), \
                    mock.patch.object(helper, "validate_installation"), \
                    mock.patch.object(helper, "lease_lock", side_effect=lambda: contextlib.nullcontext()), \
                    mock.patch.object(helper, "validate_singbox_run_leases", return_value=policy), \
                    mock.patch.object(helper, "verify_policy_bydpi_lease", return_value=listener) as verify, \
                    mock.patch.object(helper, "write_state"), \
                    mock.patch.object(helper, "start_singbox_process", side_effect=RuntimeError("launch chosen")) as start:
                if listener is not None and listener["listenPort"] == 24001:
                    with self.assertRaisesRegex(RuntimeError, "launch chosen"):
                        helper.start_singbox_run_lease(CLASSIFIER_ID, 1000, 1000, request, threading.Event())
                    start.assert_called_once_with(1000, 1000, request["config"], fingerprints_out=[])
                else:
                    with self.assertRaisesRegex(helper.HelperError, "exact marked ByeDPI"):
                        helper.start_singbox_run_lease(CLASSIFIER_ID, 1000, 1000, request, threading.Event())
                    start.assert_not_called()
                if listener is not None:
                    verify.assert_called_once_with("marked", 1000)
                else:
                    verify.assert_not_called()

    def test_start_terminates_sing_box_when_identity_is_not_verified(self):
        process = mock.Mock(pid=4321)
        request = helper.validate_singbox_run_request(run_request(socks_config()))
        with mock.patch.object(helper, "validate_installation"), \
                mock.patch.object(helper, "lease_lock", side_effect=lambda: contextlib.nullcontext()), \
                mock.patch.object(helper, "validate_singbox_run_leases", return_value={"uuid": POLICY_ID}), \
                mock.patch.object(helper, "write_state"), \
                mock.patch.object(helper, "start_singbox_process", return_value=(process, 77)), \
                mock.patch.object(helper, "wait_for_singbox_process_privileges", return_value=False), \
                mock.patch.object(helper, "terminate_started_process") as terminate, \
                mock.patch.object(helper, "cleanup_singbox_policy_tun") as cleanup_policy:
            with self.assertRaises(helper.HelperError):
                helper.start_singbox_run_lease(CLASSIFIER_ID, 1000, 1000, request, threading.Event())

        terminate.assert_called_once_with(process)
        cleanup_policy.assert_called_once_with(POLICY_ID, 1000, CLASSIFIER_ID)

    def test_start_keeps_policy_tun_when_owned_process_cannot_be_stopped(self):
        process = mock.Mock(pid=4321)
        process.poll.side_effect = [None, None]
        request = helper.validate_singbox_run_request(run_request(socks_config()))
        with mock.patch.object(helper, "validate_installation"), \
                mock.patch.object(helper, "lease_lock", side_effect=lambda: contextlib.nullcontext()), \
                mock.patch.object(helper, "validate_singbox_run_leases", return_value={"uuid": POLICY_ID}), \
                mock.patch.object(helper, "write_state"), \
                mock.patch.object(helper, "start_singbox_process", return_value=(process, 77)), \
                mock.patch.object(helper, "wait_for_singbox_process_privileges", return_value=False), \
                mock.patch.object(helper, "terminate_started_process", side_effect=RuntimeError("stop failed")), \
                mock.patch.object(helper, "cleanup_singbox_policy_tun") as cleanup_policy:
            with self.assertRaises(helper.HelperError):
                helper.start_singbox_run_lease(CLASSIFIER_ID, 1000, 1000, request, threading.Event())

        cleanup_policy.assert_not_called()

    def test_process_receives_a_sealed_config_and_drops_to_net_admin(self):
        captured = {}

        def launch(arguments, **options):
            descriptor = options["pass_fds"][0]
            captured["arguments"] = arguments
            captured["options"] = options
            captured["config"] = os.pread(descriptor, 1 << 16, 0).decode()
            captured["seals"] = fcntl.fcntl(descriptor, fcntl.F_GET_SEALS)
            captured["inheritable"] = os.get_inheritable(descriptor)
            return mock.Mock(pid=55, stderr=io.BytesIO())

        with mock.patch.object(helper, "launch_parent_bound_process", side_effect=launch), \
                mock.patch.object(helper, "proc_start_ticks", return_value=99):
            process, ticks = helper.start_singbox_process(1000, 1001, '{"ok":true}')

        self.assertEqual((55, 99), (process.pid, ticks))
        arguments = captured["arguments"]
        self.assertEqual(helper.SETPRIV_PATH, arguments[0])
        for flag in (
            "--reuid=1000",
            "--regid=1001",
            "--clear-groups",
            "--bounding-set=-all,+net_admin",
            "--inh-caps=-all,+net_admin",
            "--ambient-caps=-all,+net_admin",
            "--no-new-privs",
            "--pdeathsig=TERM",
        ):
            self.assertIn(flag, arguments)
        separator = arguments.index("--")
        descriptor = captured["options"]["pass_fds"][0]
        self.assertEqual(
            [helper.SINGBOX_PATH, "run", "--disable-color", "-c", "/dev/fd/" + str(descriptor)],
            arguments[separator + 1:],
        )
        self.assertEqual('{"ok":true}', captured["config"])
        expected = fcntl.F_SEAL_SEAL | fcntl.F_SEAL_SHRINK | fcntl.F_SEAL_GROW | fcntl.F_SEAL_WRITE
        self.assertEqual(expected, captured["seals"] & expected)
        self.assertTrue(captured["inheritable"])
        self.assertEqual("/", captured["options"]["cwd"])
        self.assertEqual(
            dict(helper.SAFE_ENVIRONMENT, LD_LIBRARY_PATH=helper.SINGBOX_LIBRARY_DIRECTORY),
            captured["options"]["env"],
        )
        self.assertFalse(captured["options"]["shell"])
        self.assertIs(captured["options"]["stderr"], helper.subprocess.PIPE)
        with self.assertRaises(OSError):
            os.fstat(descriptor)

    def test_process_start_failures_are_reported_and_cleaned(self):
        with mock.patch.object(helper, "launch_parent_bound_process", side_effect=OSError("missing")):
            with self.assertRaises(helper.HelperError):
                helper.start_singbox_process(1000, 1000, "{}")
        process = mock.Mock(pid=55, stderr=io.BytesIO())
        with mock.patch.object(helper, "launch_parent_bound_process", return_value=process), \
                mock.patch.object(helper, "proc_start_ticks", return_value=None), \
                mock.patch.object(helper, "terminate_started_process") as terminate:
            with self.assertRaises(helper.HelperError):
                helper.start_singbox_process(1000, 1000, "{}")
        terminate.assert_called_once_with(process)

    def test_privilege_wait_follows_process_and_cancellation(self):
        running = mock.Mock(pid=1)
        running.poll.return_value = None
        exited = mock.Mock(pid=1)
        exited.poll.return_value = 1
        with mock.patch.object(helper, "verify_tunnel_process_privileges", return_value=True) as verify:
            self.assertTrue(helper.wait_for_singbox_process_privileges(running, 5, 1000, 1000))
        verify.assert_called_once_with(1, 5, 1000, 1000, helper.SINGBOX_PATH, "sing-box")
        with mock.patch.object(helper, "verify_tunnel_process_privileges", return_value=False):
            self.assertFalse(helper.wait_for_singbox_process_privileges(exited, 5, 1000, 1000))
            cancel = threading.Event()
            cancel.set()
            self.assertFalse(helper.wait_for_singbox_process_privileges(running, 5, 1000, 1000, cancel))
            with mock.patch.object(helper, "STOP_REQUESTED", True):
                self.assertFalse(helper.wait_for_singbox_process_privileges(running, 5, 1000, 1000))
            with mock.patch.object(helper, "AWG_STARTUP_TIMEOUT_SECONDS", 0.1), \
                    mock.patch.object(helper.time, "sleep"):
                self.assertFalse(helper.wait_for_singbox_process_privileges(running, 5, 1000, 1000))

    def test_installation_check_covers_setpriv_and_sing_box(self):
        real_realpath = os.path.realpath

        def realpath(path):
            return helper.HELPER_PATH if path == helper.__file__ else real_realpath(path)

        with mock.patch.object(helper.os.path, "realpath", side_effect=realpath), \
                mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper, "validate_sbin_directory"), \
                mock.patch.object(helper, "validate_installed_executable"), \
                mock.patch.object(helper, "validate_installed_file") as installed_file, \
                mock.patch.object(helper, "validate_no_file_capabilities") as no_caps:
            helper.validate_installation(require_singbox=True)

        installed_file.assert_any_call(helper.SINGBOX_PATH, executable=True)
        installed_file.assert_any_call(helper.SINGBOX_LIBRARY_PATH, executable=False)
        installed_file.assert_any_call(helper.SETPRIV_PATH, executable=True)
        no_caps.assert_any_call(helper.SINGBOX_PATH)
        no_caps.assert_any_call(helper.SETPRIV_PATH)

if __name__ == "__main__":
    unittest.main()
