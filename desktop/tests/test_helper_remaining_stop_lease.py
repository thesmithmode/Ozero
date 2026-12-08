import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_stop_lease", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)
LEASE_ID = "01234567-89ab-cdef-0123-456789abcdef"


class HelperStopLeaseEdgeTest(unittest.TestCase):
    def test_missing_state_still_cleans_started_hev_process_and_config(self):
        process = mock.Mock(pid=42)
        with mock.patch.object(helper, "read_state", return_value=None), \
                mock.patch.object(helper, "terminate_started_child") as terminate, \
                mock.patch.object(helper, "remove_hev_config") as remove_config:
            helper.stop_lease(LEASE_ID, 1000, process, "hev", 12)
        terminate.assert_called_once_with(process, 12)
        remove_config.assert_called_once_with(LEASE_ID, 1000)

        with mock.patch.object(helper, "read_state", return_value=None), \
                mock.patch.object(helper, "terminate_started_child") as no_process, \
                mock.patch.object(helper, "remove_hev_config") as no_config:
            helper.stop_lease(LEASE_ID, 1000)
        no_process.assert_not_called()
        no_config.assert_not_called()

    def test_warp_cannot_stop_before_dependent_telegram_lease(self):
        parent = {"uid": 1000, "mode": "warp"}
        child = {"uid": 1000, "mode": "tgwss-warp-egress", "parentUuid": LEASE_ID}
        with mock.patch.object(helper, "read_state", side_effect=[parent, child]), \
                mock.patch.object(helper, "lease_files", return_value=["child"]), \
                self.assertRaisesRegex(helper.HelperError, "Telegram WSS must stop"):
            helper.stop_lease(LEASE_ID, 1000)

    def test_hev_cleanup_skips_self_and_reports_unreadable_dependent_routes(self):
        state = {
            "uid": 1000, "mode": "hev", "phase": "active", "pid": 42,
            "startTicks": 12, "interfaceName": "ozero0",
        }
        with mock.patch.object(helper, "read_state", side_effect=[state, None]), \
                mock.patch.object(helper, "lease_files", return_value=[LEASE_ID, "dependent"]), \
                mock.patch.object(helper, "write_state"), \
                mock.patch.object(helper, "terminate_owned_process"), \
                mock.patch.object(helper, "remove_hev_config") as remove_config, \
                mock.patch.object(helper, "remove_state") as remove_state:
            helper.stop_lease(LEASE_ID, 1000)
        remove_config.assert_called_once_with(LEASE_ID, 1000)
        remove_state.assert_called_once_with(LEASE_ID)

        with mock.patch.object(helper, "read_state", side_effect=[state, helper.HelperError("unreadable")]), \
                mock.patch.object(helper, "lease_files", return_value=["dependent"]), \
                mock.patch.object(helper, "write_state"), \
                mock.patch.object(helper, "terminate_owned_process"), \
                mock.patch.object(helper, "remove_hev_config"), \
                mock.patch.object(helper, "remove_state"), \
                self.assertRaisesRegex(helper.HelperError, "could not be fully removed"):
            helper.stop_lease(LEASE_ID, 1000)


if __name__ == "__main__":
    unittest.main()
