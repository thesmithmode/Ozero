import importlib.machinery
import importlib.util
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock


PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
LOADER = importlib.machinery.SourceFileLoader("ozero_legacy_inspection", str(PATH))
SPEC = importlib.util.spec_from_loader(LOADER.name, LOADER)
helper = importlib.util.module_from_spec(SPEC)
LOADER.exec_module(helper)


class LegacyInspectionBoundaryTest(unittest.TestCase):
    def test_failed_name_lookup_checks_netlink_before_forgetting_dns(self):
        with (
            mock.patch.object(helper.socket, "if_nametoindex", side_effect=OSError()),
            mock.patch.object(helper, "query_ip_json") as query,
            mock.patch.object(helper, "run_resolvectl") as revert,
        ):
            query.return_value = [{"ifname": "ozero0"}]
            with self.assertRaisesRegex(helper.HelperError, "ownership"):
                helper.revert_warp_dns("ozero0", "resolved")
            query.return_value = [{"ifname": "eth0"}]
            helper.revert_warp_dns("ozero0", "resolved")
            query.return_value = [None]
            with self.assertRaisesRegex(helper.HelperError, "could not be inspected"):
                helper.revert_warp_dns("ozero0", "resolved")
        revert.assert_not_called()

    def test_nft_inspection_distinguishes_absence_from_permission_failure(self):
        def result(message):
            return subprocess.CompletedProcess([], 1, b"", message)

        with (
            mock.patch.object(helper.os.path, "lexists", return_value=True),
            mock.patch.object(helper, "run_nft") as nft,
            mock.patch.object(helper, "remove_nft_dns_redirect") as remove,
        ):
            nft.return_value = result(b"No such file or directory")
            helper.revert_warp_dns("ozero0", "nftables")
            nft.return_value = result(b"Operation not permitted")
            with self.assertRaisesRegex(helper.DnsRedirectError, "Operation not permitted"):
                helper.revert_warp_dns("ozero0", "nftables")
        remove.assert_not_called()

    def test_legacy_route_with_unreadable_destination_retains_journal(self):
        state = {"uuid": "lease", "plan": {"interfaceName": "ozero0"}, "applied": [
            {"kind": "tgwss_target_route", "family": 6, "value": "2001:db8::/32"}
        ]}
        with (
            mock.patch.object(helper, "query_ip_json", return_value=[{"dev": "ozero0", "dst": "invalid"}]),
            mock.patch.object(helper, "write_state"),
            mock.patch.object(helper, "remove_state") as remove,
            mock.patch.object(helper, "run_ip") as run,
        ):
            with self.assertRaisesRegex(helper.HelperError, "could not be inspected"):
                helper.rollback_routes(state)
        self.assertEqual(1, len(state["applied"]))
        remove.assert_not_called()
        run.assert_not_called()

    def test_duplicate_tun_descriptor_identity_is_rejected(self):
        with tempfile.TemporaryDirectory() as root:
            process = Path(root, "23")
            (process / "fd").mkdir(parents=True)
            (process / "fdinfo").mkdir()
            (process / "fd" / "9").touch()
            (process / "fdinfo" / "9").write_text("iff:\ttun0\niff:\tother0\n", encoding="ascii")
            with (
                mock.patch.object(helper, "tunnel_fd_is_device", return_value=True),
                mock.patch.object(helper, "proc_start_ticks", return_value=42),
            ):
                with self.assertRaisesRegex(helper.HelperError, "descriptor identity"):
                    list(helper.tunnel_fd_owners("tun0", root))
