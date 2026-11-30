import importlib.machinery
import importlib.util
from pathlib import Path
import unittest


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_warp_endpoint", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class WarpEndpointValidationTest(unittest.TestCase):
    def test_accepts_numeric_unicast_ipv4_and_ipv6_endpoints(self):
        ipv4, port4 = helper.parse_numeric_endpoint("198.51.100.7:2408")
        ipv6, port6 = helper.parse_numeric_endpoint("[2001:db8::7]:2408")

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
                with self.assertRaisesRegex(helper.HelperError, "usable unicast"):
                    helper.parse_numeric_endpoint(endpoint)


if __name__ == "__main__":
    unittest.main()
