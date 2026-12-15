import importlib.machinery
import importlib.util
import unittest
from pathlib import Path
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_fakeip_overlap", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


def link(name, local, prefix, family="inet"):
    return {"ifname": name, "addr_info": [{"family": family, "local": local, "prefixlen": prefix}]}


class FakeIpOverlapTest(unittest.TestCase):
    def conflict_for(self, addresses):
        described = []

        def describe(table, device):
            described.append(device)
            return table, device, "karing uid=1000"

        with (
            mock.patch.object(helper, "query_ip_json", return_value=addresses),
            mock.patch.object(helper, "describe_tunnel_device", side_effect=describe),
        ):
            return helper.describe_fakeip_address_conflict("ozero-sbox"), described

    def test_karing_style_tun_inside_the_fakeip_range_is_reported_with_its_owner(self):
        conflict, described = self.conflict_for([link("tun0", "198.18.0.1", 16)])
        self.assertEqual(("FakeIP", "tun0", "karing uid=1000"), conflict)
        self.assertEqual(["tun0"], described)

    def test_a_wider_prefix_that_covers_the_fakeip_range_is_also_a_conflict(self):
        conflict, _ = self.conflict_for([link("tun1", "198.0.0.1", 8)])
        self.assertEqual("tun1", conflict[1])

    def test_neighbouring_and_ipv6_addresses_and_our_own_tun_are_not_conflicts(self):
        conflict, described = self.conflict_for([
            link("tun2", "198.20.0.1", 16),
            link("tun3", "fd00::1", 64, family="inet6"),
            link("ozero-sbox", "198.18.0.1", 30),
            link("tun4", "not-an-ip", 24),
            {"ifname": "broken"},
            "garbage",
        ])
        self.assertIsNone(conflict)
        self.assertEqual([], described)


if __name__ == "__main__":
    unittest.main()
