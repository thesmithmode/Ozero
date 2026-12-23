import importlib.machinery
import importlib.util
import json
import subprocess
import unittest
from pathlib import Path
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_dns_exclusive", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


def status_result(status):
    output = status.encode() if isinstance(status, str) else json.dumps(status).encode()
    return subprocess.CompletedProcess([], 0, output, b"")


class ResolvedRootExclusivityTest(unittest.TestCase):
    def test_foreign_explicit_root_blocks_before_any_mutation(self):
        cases = (
            {"Interfaces": [{"Name": "eth0", "Domains": [{"Name": ".", "RouteOnly": True}]}]},
            {"Interfaces": [], "Global": {"Domains": ["~."]}},
            "Global\n  Protocols: -LLMNR\n  DNS Domain: ~.\n",
            "Global\n  Protocols: -LLMNR\nLink 2 (eth0)\n"
            "  Current Scopes: DNS\n  Protocols: +DefaultRoute\n  DNS Domain: ~.\n",
        )
        for status in cases:
            with (
                self.subTest(status=status),
                mock.patch.object(helper, "resolved_status", return_value=status_result(status)),
                mock.patch.object(helper, "describe_tunnel_device", return_value=None),
                mock.patch.object(helper, "run_resolvectl") as mutate,
                mock.patch.object(helper, "apply_nft_dns_redirect") as nft,
                self.assertRaisesRegex(helper.ResolverInspectionError, "explicit root route"),
            ):
                helper.apply_warp_dns("ozero0", ["1.1.1.1"], "resolved")
            mutate.assert_not_called()
            nft.assert_not_called()

    def test_default_route_and_specific_domains_allow_own_root(self):
        status = (
            "Global\n  Protocols: -LLMNR\n  DNS Domain: example.org\n"
            "Link 2 (eth0)\n  Current Scopes: DNS\n  Protocols: +DefaultRoute\n"
            "  DNS Domain: ~corp.example\n"
            "Link 3 (ozero0)\n  Current Scopes: DNS\n  Protocols: -DefaultRoute\n"
            "  DNS Domain: ~.\n"
        )
        with (
            mock.patch.object(helper, "resolved_status", return_value=status_result(status)),
            mock.patch.object(helper, "describe_tunnel_device") as describe,
            mock.patch.object(helper, "run_resolvectl") as mutate,
            mock.patch.object(helper, "verify_system_dns") as verify,
        ):
            helper.apply_warp_dns("ozero0", ["1.1.1.1"], "resolved")
        describe.assert_not_called()
        self.assertEqual(mutate.call_args_list, [
            mock.call(["dns", "ozero0", "1.1.1.1"]),
            mock.call(["domain", "ozero0", "~."]),
            mock.call(["default-route", "ozero0", "yes"]),
        ])
        verify.assert_called_once_with(["1.1.1.1"])

    def test_known_vpn_conflict_takes_precedence_over_physical_root(self):
        status = {"Interfaces": [
            {"Name": "eth0", "Domains": ["~."]},
            {"Name": "tun9", "Domains": ["~."]},
        ]}
        conflict = ("DNS", "tun9", None)
        with (
            mock.patch.object(helper, "resolved_status", return_value=status_result(status)),
            mock.patch.object(helper, "describe_tunnel_device", side_effect=[None, conflict]),
            mock.patch.object(helper, "run_resolvectl") as mutate,
            self.assertRaisesRegex(helper.ResolverInspectionError, "Another VPN"),
        ):
            helper.apply_warp_dns("ozero0", ["1.1.1.1"], "resolved")
        mutate.assert_not_called()

    def test_incomplete_or_unavailable_status_never_writes(self):
        for status in ({"Interfaces": [], "Global": None}, {"Interfaces": [{"Name": "eth0"}]}):
            with (
                self.subTest(status=status),
                mock.patch.object(helper, "resolved_status", return_value=status_result(status)),
                mock.patch.object(helper, "run_resolvectl") as mutate,
                self.assertRaises(helper.ResolverInspectionError),
            ):
                helper.apply_warp_dns("ozero0", ["1.1.1.1"], "resolved")
            mutate.assert_not_called()
        with (
            mock.patch.object(helper, "resolved_status", return_value=None),
            mock.patch.object(helper, "run_resolvectl") as mutate,
            self.assertRaises(helper.MissingHelperDependency),
        ):
            helper.apply_warp_dns("ozero0", ["1.1.1.1"], "resolved")
        mutate.assert_not_called()

    def test_text_fallback_detects_global_root(self):
        unavailable = subprocess.CompletedProcess([], 1, b"", b"")
        status = "Global\n  Protocols: -LLMNR\n  DNS Domain: ~.\n"
        with (
            mock.patch.object(helper, "resolved_status", side_effect=[unavailable, status_result(status)]),
            mock.patch.object(helper, "run_resolvectl") as mutate,
            self.assertRaisesRegex(helper.ResolverInspectionError, "explicit root route"),
        ):
            helper.apply_warp_dns("ozero0", ["1.1.1.1"], "resolved")
        mutate.assert_not_called()
