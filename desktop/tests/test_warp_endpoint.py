import importlib.machinery
import importlib.util
from pathlib import Path
import unittest


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_warp_endpoint", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)

from desktop.tests.helper_source_module import load_helper_with_sources
source_helper = load_helper_with_sources(
    "warp_validation.py", module_name="test_warp_endpoint_warp_source",
)


class WarpEndpointValidationTest(unittest.TestCase):
    helper = helper
    def test_accepts_numeric_unicast_ipv4_and_ipv6_endpoints(self):
        ipv4, port4 = self.helper.parse_numeric_endpoint("198.51.100.7:2408")
        ipv6, port6 = self.helper.parse_numeric_endpoint("[2001:db8::7]:2408")

        self.assertEqual((str(ipv4), port4), ("198.51.100.7", 2408))
        self.assertEqual((str(ipv6), port6), ("2001:db8::7", 2408))

    def test_rejects_non_unicast_addresses_before_route_activation(self):
        endpoints = (
            "0.0.0.0:2408",
            "127.0.0.1:2408",
            "169.254.1.1:2408",
            "224.0.0.1:2408",
            "255.255.255.255:2408",
            "[::]:2408",
            "[::1]:2408",
            "[fe80::1]:2408",
            "[ff02::1]:2408",
        )

        for endpoint in endpoints:
            with self.subTest(endpoint=endpoint):
                with self.assertRaisesRegex(self.helper.HelperError, "usable unicast"):
                    self.helper.parse_numeric_endpoint(endpoint)



class ExtractedWarpEndpointValidationTest(WarpEndpointValidationTest):
    helper = source_helper
    def test_rejects_malformed_endpoint_framing(self):
        cases = (
            (None, "endpoint is invalid"),
            ("[2001:db8::8", "endpoint is invalid"),
            ("[2001:db8::8]2408", "endpoint is invalid"),
            ("2001:db8::8:2408", "resolved numeric address"),
        )
        for endpoint, message in cases:
            with self.subTest(endpoint=endpoint), self.assertRaisesRegex(self.helper.HelperError, message):
                self.helper.parse_numeric_endpoint(endpoint)


if __name__ == "__main__":
    unittest.main()
