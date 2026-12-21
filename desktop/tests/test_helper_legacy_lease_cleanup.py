import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
LOADER = importlib.machinery.SourceFileLoader("ozero_legacy_cleanup", str(PATH))
SPEC = importlib.util.spec_from_loader(LOADER.name, LOADER)
helper = importlib.util.module_from_spec(SPEC)
LOADER.exec_module(helper)


class LegacyLeaseCleanupTest(unittest.TestCase):
    def test_existing_link_is_never_reverted_by_name(self):
        with (
            mock.patch.object(helper, "legacy_link_exists", return_value=True),
            mock.patch.object(helper, "run_resolvectl") as resolved,
        ):
            with self.assertRaisesRegex(helper.HelperError, "ownership"):
                helper.revert_warp_dns("ozero0", "resolved")
        resolved.assert_not_called()

    def test_untagged_nft_table_is_preserved_and_absence_is_accepted(self):
        with (
            mock.patch.object(helper, "legacy_nft_table_exists", return_value=True) as exists,
            mock.patch.object(helper, "nft_dns_redirect_handle", return_value=None),
            mock.patch.object(helper, "remove_nft_dns_redirect") as remove,
        ):
            with self.assertRaisesRegex(helper.DnsRedirectError, "ownership"):
                helper.revert_warp_dns("ozero0", "nftables", owner="11111111-2222-4333-8444-555555555555")
            exists.return_value = False
            helper.revert_warp_dns("ozero0", "nftables")
        remove.assert_not_called()

    def test_legacy_route_is_not_forgotten_until_absent(self):
        state = {"uuid": "lease", "plan": {"interfaceName": "ozero0"}, "applied": [
            {"kind": "tunnel_route", "family": 4, "value": "0.0.0.0/1"}
        ]}
        with (
            mock.patch.object(helper, "write_state"),
            mock.patch.object(helper, "restore_managed_vpns"),
            mock.patch.object(helper, "remove_state") as remove,
            mock.patch.object(helper, "query_ip_json", return_value=[{"dst": "0.0.0.0/1", "dev": "ozero0"}]) as query,
            mock.patch.object(helper, "run_ip") as run,
        ):
            with self.assertRaisesRegex(helper.HelperError, "ownership"):
                helper.rollback_routes(state)
            self.assertEqual(1, len(state["applied"]))
            remove.assert_not_called()
            query.return_value = [{"dst": "0.0.0.0/1", "dev": "other0"}]
            helper.rollback_routes(state)
            self.assertEqual([], state["applied"])
            remove.assert_called_once_with("lease")
            run.assert_not_called()

    def test_reserved_table_and_rule_are_not_deleted_without_identity(self):
        plan = {"interfaceName": "ozero0"}
        with (
            mock.patch.object(helper, "query_ip_json", return_value=[{"priority": helper.TUNNEL_PRIORITY}]) as query,
            mock.patch.object(helper, "run_ip") as run,
        ):
            for kind in ("guard_route", "tunnel_rule"):
                with self.subTest(kind=kind), self.assertRaisesRegex(helper.HelperError, "ownership"):
                    helper.remove_route_operation({"kind": kind, "family": 4}, plan)
            query.return_value = []
            helper.remove_route_operation({"kind": "guard_route", "family": 4}, plan)
            helper.remove_route_operation({"kind": "tunnel_rule", "family": 4}, plan)
        run.assert_not_called()

    def test_legacy_bridge_table_is_preserved(self):
        table = helper.BRIDGE_TABLE_INDEX_BASE
        with (
            mock.patch.object(helper, "bridge_route_table_routes", return_value=[{"dev": "other0"}]),
            mock.patch.object(helper, "cleanup_bridge_route_table") as cleanup,
        ):
            with self.assertRaisesRegex(helper.HelperError, "ownership"):
                helper.remove_route_operation({"kind": "bridge_route_table", "value": table},
                                              {"bridgeRouteTables": [table]})
        cleanup.assert_not_called()
