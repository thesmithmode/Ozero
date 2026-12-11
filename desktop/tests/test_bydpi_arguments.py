import importlib.machinery
import importlib.util
from pathlib import Path
import unittest


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_bydpi_arguments", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)

from desktop.tests.helper_source_module import load_helper_with_sources
source_helper = load_helper_with_sources(
    "process_request_validation.py", module_name="byedpi_process_request_source",
)


class ByeDpiArgumentValidationTest(unittest.TestCase):
    helper = helper
    def test_validates_values_for_every_supported_value_kind(self):
        valid_values = {
            "signed_integer": "-128",
            "non_negative_integer": "0",
            "positive_integer": "1",
            "position": "-2:3:4+tls",
            "round": "3-9",
            "port_range": "80-443",
            "domain": "vpn.example.org",
            "auto_events": "trs,nc",
            "protocols": "thui,",
            "http_modifiers": "hdr,",
            "inline_fake_data": ":!hello",
            "inline_hosts": ":vpn.example test",
            "inline_ipset": ":192.0.2.1/32,2001:db8::/32",
            "fake_tls_modifier": "r",
            "auto_mode": "3",
        }
        for kind, value in valid_values.items():
            with self.subTest(kind=kind, value=value):
                self.assertTrue(self.helper.valid_bydpi_value(kind, value))

    def test_rejects_empty_unsafe_non_ascii_and_unknown_values(self):
        for value in (None, "", "bad\nvalue", "café"):
            with self.subTest(value=value):
                self.assertFalse(self.helper.valid_bydpi_value("domain", value))
        self.assertFalse(self.helper.valid_bydpi_value("unknown", "value"))

    def test_integer_validation_enforces_format_ranges_and_sign(self):
        invalid = (
            ("signed_integer", "256"),
            ("signed_integer", "-129"),
            ("signed_integer", "1.0"),
            ("signed_integer", str(2**31)),
            ("non_negative_integer", "-1"),
            ("non_negative_integer", "+"),
            ("positive_integer", "0"),
            ("positive_integer", "-1"),
        )
        for kind, value in invalid:
            with self.subTest(kind=kind, value=value):
                self.assertFalse(self.helper.valid_bydpi_value(kind, value))

    def test_domain_and_pattern_values_reject_malformed_input(self):
        invalid = (
            ("domain", ".example.org"),
            ("domain", "example.org."),
            ("domain", "a..b"),
            ("domain", "-bad.example"),
            ("domain", "bad-.example"),
            ("domain", "a" * 64 + ".example"),
            ("position", "1:x:3"),
            ("round", "1-"),
            ("port_range", "80,443"),
            ("auto_events", "z"),
            ("protocols", "tcp"),
            ("http_modifiers", "body"),
            ("inline_fake_data", "hello"),
            ("inline_fake_data", ":hello world"),
            ("inline_hosts", ":host;bad"),
            ("inline_hosts", ":café"),
            ("inline_ipset", ":1.2.3.4;bad"),
            ("fake_tls_modifier", "x"),
            ("auto_mode", "4"),
        )
        for kind, value in invalid:
            with self.subTest(kind=kind, value=value):
                self.assertFalse(self.helper.valid_bydpi_value(kind, value))

    def test_accepts_supported_flags_and_attached_or_separate_values(self):
        arguments = [
            "-N", "-X", "-U", "-G", "-F", "-S", "-Y",
            "-A", "tr", "--auto=nc",
            "-a0", "--udp-fake=1", "-b", "1", "--buf-size=2",
            "-c3", "-d", "1:2:3", "-e-1", "-f1", "-g0",
            "-H", ":vpn.example", "-j:192.0.2.1/32", "-Kth",
            "-l:!x", "-L3", "-Mhdr", "-m1", "-nexample.org",
            "-o1", "-q2", "-Qr", "-r3", "-R5", "-s4", "-t5", "-u0",
            "-V80-443", "--pf=443", "--no-domain", "--ttl", "5",
        ]
        self.assertEqual(arguments, self.helper.validate_bydpi_arguments(arguments))

    def test_bydpi_request_envelope_pins_runtime_mark_and_arguments(self):
        request = {
            "version": self.helper.PLAN_VERSION,
            "mode": "byedpi",
            "runtimeVersion": self.helper.BYEDPI_VERSION,
            "sourceCommit": self.helper.BYEDPI_SOURCE_COMMIT,
            "patchSha256": self.helper.BYEDPI_PATCH_SHA256,
            "socketMark": self.helper.FWMARK,
            "listenPort": 1080,
            "arguments": ["-N"],
        }
        parsed = self.helper.parse_bydpi_request(request)
        self.assertEqual(request, parsed)
        invalid_requests = (
            {"version": 1},
            request | {"version": True},
            request | {"mode": "other"},
            request | {"runtimeVersion": "other"},
            request | {"sourceCommit": "other"},
            request | {"patchSha256": "0" * 64},
            request | {"socketMark": self.helper.FWMARK + 1},
            request | {"listenPort": 80},
            request | {"arguments": ["--unknown"]},
        )
        for invalid in invalid_requests:
            with self.subTest(invalid=invalid), self.assertRaises(self.helper.HelperError):
                self.helper.parse_bydpi_request(invalid)

    def test_rejects_invalid_argument_container_and_tokens(self):
        invalid = (
            (None, "ByeDPI arguments are invalid"),
            (["-N"] * 257, "ByeDPI arguments are invalid"),
            (["-N", 1], "ByeDPI arguments are invalid"),
            (["x" * 16_385], "ByeDPI arguments are invalid"),
            ([""], "ByeDPI arguments are invalid"),
            (["-N\n"], "ByeDPI arguments are invalid"),
            (["-"], "ByeDPI arguments are unsupported"),
            (["--unknown"], "ByeDPI arguments are unsupported"),
            (["-Z"], "ByeDPI arguments are unsupported"),
            (["--no-domain=true"], "ByeDPI argument value is invalid"),
            (["-Nvalue"], "ByeDPI argument value is invalid"),
            (["--ttl"], "ByeDPI argument value is invalid"),
            (["-t", "0"], "ByeDPI argument value is invalid"),
            (["--ttl=0"], "ByeDPI argument value is invalid"),
        )
        for arguments, message in invalid:
            with self.subTest(arguments=arguments):
                with self.assertRaisesRegex(self.helper.HelperError, message):
                    self.helper.validate_bydpi_arguments(arguments)



class ExtractedByeDpiArgumentValidationTest(ByeDpiArgumentValidationTest):
    helper = source_helper

if __name__ == "__main__":
    unittest.main()
