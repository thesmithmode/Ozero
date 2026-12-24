import base64
import importlib.machinery
import importlib.util
from pathlib import Path
import unittest


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_warp_profile", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)

from desktop.tests.helper_source_module import load_helper_with_sources
source_helper = load_helper_with_sources(
    "warp_validation.py", module_name="test_helper_warp_profile_validation_warp_source",
)


PRIVATE_KEY = base64.b64encode(b"p" * 32).decode("ascii")
PUBLIC_KEY = base64.b64encode(b"q" * 32).decode("ascii")
DNS_SERVERS = ["1.1.1.1", "2001:4860:4860::8888"]
PLAN = {
    "addresses": ["10.64.0.2/32", "fd00::2/128"],
    "mtu": 1280,
    "egressOnly": False,
    "tunnelRoutes": ["0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"],
}


def profile(interface=None, peer=None):
    interface_values = {
        "PrivateKey": PRIVATE_KEY,
        "Address": "10.64.0.2/32, fd00::2/128",
        "DNS": ", ".join(DNS_SERVERS),
        "MTU": "1280",
    }
    peer_values = {
        "PublicKey": PUBLIC_KEY,
        "AllowedIPs": "0.0.0.0/0, ::/0",
        "Endpoint": "[2001:db8::8]:2408",
    }
    interface_values.update(interface or {})
    peer_values.update(peer or {})
    lines = ["# generated WARP profile", "; accepted comment", "[Interface]"]
    lines.extend(f"{key} = {value}" for key, value in interface_values.items())
    lines.extend(("", "[Peer]"))
    lines.extend(f"{key} = {value}" for key, value in peer_values.items())
    return "\n".join(lines)


class HelperWarpProfileValidationTest(unittest.TestCase):
    helper = helper
    def test_accepts_and_normalizes_all_supported_awg_settings(self):
        raw = profile({
            "Jc": "4",
            "Jmin": "1",
            "Jmax": "3",
            "S1": "11",
            "S2": "12",
            "S3": "13",
            "S4": "14",
            "H1": "21",
            "H2": "22",
            "H3": "23",
            "H4": "24",
            "I1": "<b 0x01>",
            "I2": "<b 0xA1b2>",
            "I3": "31",
            "I4": "32",
            "I5": "33",
        }, {"PersistentKeepalive": "25"})

        normalized, families = self.helper.parse_warp_profile(raw, PLAN, DNS_SERVERS)

        self.assertIn("Jc = 4", normalized)
        self.assertIn("H4 = 24", normalized)
        self.assertIn("I1 = <b 0x01>", normalized)
        self.assertIn("I2 = <b 0xA1b2>", normalized)
        self.assertIn("Endpoint = [2001:db8::8]:2408", normalized)
        self.assertIn("PersistentKeepalive = 25", normalized)

    def test_wireguard_keys_and_csv_parsers_reject_empty_malformed_and_oversized_values(self):
        self.assertTrue(self.helper.valid_wg_key(PUBLIC_KEY))
        for value in (None, "x" * 129):
            with self.subTest(value=value):
                self.assertFalse(self.helper.valid_wg_key(value))
        for value in (None, "", "one,,two", "x" * 129):
            with self.subTest(value=value), self.assertRaises(self.helper.HelperError):
                self.helper.split_csv(value, "WARP routes")

    def test_expands_default_routes_when_checking_a_non_egress_plan(self):
        normalized, families = self.helper.parse_warp_profile(profile(), PLAN, DNS_SERVERS)
        self.assertIn("AllowedIPs = 0.0.0.0/0, ::/0", normalized)
        self.assertEqual([], families)

    def test_accepts_ipv4_default_for_an_egress_only_plan(self):
        plan = dict(PLAN, egressOnly=True, tunnelRoutes=[])
        normalized, families = self.helper.parse_warp_profile(
            profile(peer={"AllowedIPs": "0.0.0.0/0"}), plan, DNS_SERVERS,
        )
        self.assertIn("AllowedIPs = 0.0.0.0/0", normalized)
        self.assertEqual([4], families)

    def test_rejects_malformed_profile_sections_and_settings(self):
        cases = {
            "oversized line": ("#" + "x" * 4096, "oversized line"),
            "unsupported section": ("[Interface]\nPrivateKey = x\n[Other]", "unsupported section"),
            "duplicate section": (profile() + "\n[Peer]", "unsupported section"),
            "setting before section": ("PrivateKey = x\n" + profile(), "syntax is invalid"),
            "missing equals": ("[Interface]\nmalformed\n[Peer]", "syntax is invalid"),
            "unknown interface key": (profile({"Unknown": "1"}), "unsupported or duplicate setting"),
            "duplicate interface key": (profile() + "\n[Interface]\nPrivateKey = " + PRIVATE_KEY,
                                         "unsupported section"),
            "empty setting": (profile({"Jc": ""}), "unsupported or duplicate setting"),
            "control character": (profile({"Jc": "1\x7f"}), "invalid control characters"),
            "missing peer section": ("[Interface]\nPrivateKey = " + PRIVATE_KEY,
                                      "one Interface and one Peer"),
        }
        for label, (raw, message) in cases.items():
            with self.subTest(label=label), self.assertRaisesRegex(self.helper.HelperError, message):
                self.helper.parse_warp_profile(raw, PLAN, DNS_SERVERS)

    def test_rejects_mismatched_addresses_mtu_and_dns(self):
        cases = (
            (profile({"Address": "10.64.0.3/32, fd00::2/128"}), "addresses do not match"),
            (profile({"MTU": "1400"}), "MTU does not match"),
            (profile({"MTU": "invalid"}), "MTU is invalid"),
            (profile({"DNS": "invalid"}), "DNS server is invalid"),
            (profile({"DNS": "1.1.1.1"}), "DNS servers do not match"),
        )
        for raw, message in cases:
            with self.subTest(message=message), self.assertRaisesRegex(self.helper.HelperError, message):
                self.helper.parse_warp_profile(raw, PLAN, DNS_SERVERS)

    def test_rejects_bad_keys_routes_endpoints_keepalive_and_awg_values(self):
        cases = (
            (profile({"PrivateKey": "invalid"}), "key material is invalid"),
            (profile(peer={"PublicKey": "invalid"}), "key material is invalid"),
            (profile(peer={"AllowedIPs": "10.0.0.0/8"}), "routes do not match"),
            (profile(peer={"AllowedIPs": "not-a-network"}), "invalid route"),
            (profile(peer={"Endpoint": "warp.example:2408"}), "resolved numeric address"),
            (profile(peer={"PersistentKeepalive": "65536"}), "keepalive is invalid"),
            (profile({"Jc": "129"}), "AWG parameter is invalid"),
            (profile({"H1": "0"}), "AWG header is invalid"),
            (profile({"I1": "<b 0x0>"}), "AWG payload is invalid"),
            (profile({"Jmin": "4", "Jmax": "3"}), "Jmin must not exceed Jmax"),
        )
        for raw, message in cases:
            with self.subTest(message=message), self.assertRaisesRegex(self.helper.HelperError, message):
                self.helper.parse_warp_profile(raw, PLAN, DNS_SERVERS)

    def test_egress_only_requires_a_complete_default_route_family(self):
        plan = dict(PLAN, egressOnly=True, tunnelRoutes=[])
        raw = profile(peer={"AllowedIPs": "10.0.0.0/8"})
        with self.assertRaisesRegex(self.helper.HelperError, "full IPv4 or IPv6 peer routes"):
            self.helper.parse_warp_profile(raw, plan, DNS_SERVERS)



class ExtractedHelperWarpProfileValidationTest(HelperWarpProfileValidationTest):
    helper = source_helper

if __name__ == "__main__":
    unittest.main()
