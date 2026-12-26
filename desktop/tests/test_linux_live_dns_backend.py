import importlib.machinery
import importlib.util
import unittest
from pathlib import Path
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_live_dns", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class LiveDnsBackendTest(unittest.TestCase):
    def test_dns_redirect_preserves_other_tunnels_and_blocks_unowned_egress(self):
        rules = helper.nft_dns_redirect_ruleset(
            ["1.1.1.1", "2606:4700:4700::1111"], tunnel_ipv6=True, interface_name="ozero42"
        )
        foreign = 'meta oifname != "ozero42" meta oifkind { "tun", "wireguard", "amneziawg", "vti", "vti6", "xfrm", "ovpn" } return'
        self.assertEqual(2, rules.count(foreign))
        nat, filtering = rules.split("chain dns_egress")
        filtering, postrouting = filtering.split("chain postrouting_filter")
        self.assertLess(nat.index(foreign), nat.index("dnat ip to"))
        self.assertIn("type filter hook postrouting priority 0", postrouting)
        self.assertIn("meta skuid >= 0 jump dns_egress", postrouting)
        self.assertLess(filtering.index(foreign), filtering.index('meta oifname != "ozero42" drop'))
        self.assertIn('meta l4proto { tcp, udp } th dport 53 meta oifname != "ozero42" drop', filtering)
        with self.assertRaises(helper.DnsRedirectError):
            helper.nft_dns_redirect_ruleset(["1.1.1.1"], interface_name='ozero0" return')

    def test_owned_nft_table_is_removed_after_link_disappears_or_is_replaced(self):
        owner = "12345678-1234-1234-1234-123456789abc"
        with (
            mock.patch.object(helper, "tunnel_link_matches", return_value=False),
            mock.patch.object(helper, "remove_nft_dns_redirect") as remove,
            mock.patch.object(helper, "run_resolvectl") as resolved,
        ):
            helper.revert_warp_dns("ozero0", "nftables", 42, owner)
            remove.assert_called_once_with(owner)
            resolved.assert_not_called()

    def test_only_a_resolved_stub_can_cover_direct_resolver_clients(self):
        cases = (
            (["nameserver 127.0.0.53"], "resolved"),
            (["nameserver 127.0.0.54"], "resolved"),
            (["nameserver 192.168.1.1"], "nftables"),
            (["nameserver 127.0.0.53", "nameserver 192.168.1.1"], "nftables"),
            ([], "nftables"),
        )
        for lines, expected in cases:
            with (
                self.subTest(lines=lines),
                mock.patch.object(helper.os.path, "lexists", return_value=True),
                mock.patch.object(helper.os.path, "isfile", return_value=True),
                mock.patch.object(helper, "read_resolver_config", return_value=lines),
            ):
                self.assertEqual(expected, helper.warp_dns_backend())

    def test_unreadable_resolver_cannot_select_resolved(self):
        with (
            mock.patch.object(helper.os.path, "lexists", return_value=True),
            mock.patch.object(helper.os.path, "isfile", return_value=True),
            mock.patch.object(helper, "read_resolver_config", side_effect=helper.ResolverInspectionError("unavailable")),
        ):
            self.assertEqual("nftables", helper.warp_dns_backend())
