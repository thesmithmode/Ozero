import contextlib
import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_package_recovery_helper", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)

MANIFEST = {"pid": 42, "startTicks": 100, "uid": 1000, "leaseIds": []}


class HelperPackageRecoveryBoundariesTest(unittest.TestCase):
    def setUp(self):
        patch = mock.patch.object(helper, "broker_admission_lock", side_effect=contextlib.nullcontext)
        patch.start()
        self.addCleanup(patch.stop)

    def test_shutdown_closes_all_handles_when_a_broker_does_not_exit(self):
        manifests = [MANIFEST, dict(MANIFEST, pid=43)]
        with mock.patch.object(helper, "ensure_state_directory"), \
                mock.patch.object(helper, "lease_lock", side_effect=contextlib.nullcontext), \
                mock.patch.object(helper, "write_package_shutdown_marker") as marker, \
                mock.patch.object(helper, "read_broker_manifests", return_value=manifests), \
                mock.patch.object(helper, "send_broker_sigterm", side_effect=[71, 72]), \
                mock.patch.object(helper, "wait_for_broker_exit", side_effect=[True, False]), \
                mock.patch.object(helper, "close_process_handle") as close, \
                mock.patch.object(helper, "recover_remaining_lease_state") as recover:
            with self.assertRaisesRegex(helper.HelperError, "did not finish network cleanup"):
                helper.shutdown_package_sessions()
        marker.assert_called_once_with()
        self.assertEqual([mock.call(71), mock.call(72)], close.call_args_list)
        recover.assert_not_called()

    def test_shutdown_rechecks_identity_before_recovering_network(self):
        with mock.patch.object(helper, "ensure_state_directory"), \
                mock.patch.object(helper, "lease_lock", side_effect=contextlib.nullcontext), \
                mock.patch.object(helper, "write_package_shutdown_marker"), \
                mock.patch.object(helper, "read_broker_manifests", return_value=[MANIFEST]), \
                mock.patch.object(helper, "send_broker_sigterm", return_value=71), \
                mock.patch.object(helper, "wait_for_broker_exit", return_value=True), \
                mock.patch.object(helper, "proc_start_ticks", return_value=100), \
                mock.patch.object(helper, "close_process_handle") as close, \
                mock.patch.object(helper, "recover_orphaned_broker_manifests") as recover:
            with self.assertRaisesRegex(helper.HelperError, "remained active"):
                helper.shutdown_package_sessions()
        close.assert_called_once_with(71)
        recover.assert_not_called()

    def test_shutdown_recovers_only_after_all_brokers_exit(self):
        with mock.patch.object(helper, "ensure_state_directory"), \
                mock.patch.object(helper, "lease_lock", side_effect=contextlib.nullcontext), \
                mock.patch.object(helper, "write_package_shutdown_marker"), \
                mock.patch.object(helper, "read_broker_manifests", return_value=[MANIFEST]), \
                mock.patch.object(helper, "send_broker_sigterm", return_value=None), \
                mock.patch.object(helper, "proc_start_ticks", return_value=101), \
                mock.patch.object(helper, "recover_orphaned_broker_manifests") as orphaned, \
                mock.patch.object(helper, "recover_remaining_lease_state") as remaining:
            helper.shutdown_package_sessions()
        orphaned.assert_called_once_with()
        remaining.assert_called_once_with()

    def test_resume_preserves_marker_while_a_broker_is_active(self):
        with mock.patch.object(helper, "package_shutdown_in_progress", return_value=True), \
                mock.patch.object(helper, "read_broker_manifests", return_value=[MANIFEST]), \
                mock.patch.object(helper, "proc_start_ticks", return_value=100), \
                mock.patch.object(helper, "remove_package_shutdown_marker") as remove:
            with self.assertRaisesRegex(helper.HelperError, "active during package recovery"):
                helper.resume_package_sessions()
        remove.assert_not_called()

    def test_resume_recovers_stale_brokers_before_removing_marker(self):
        events = []
        with mock.patch.object(helper, "package_shutdown_in_progress", return_value=True), \
                mock.patch.object(helper, "read_broker_manifests", return_value=[MANIFEST]), \
                mock.patch.object(helper, "proc_start_ticks", return_value=101), \
                mock.patch.object(helper, "recover_orphaned_broker_manifests", side_effect=lambda: events.append("brokers")), \
                mock.patch.object(helper, "recover_remaining_lease_state", side_effect=lambda: events.append("leases")), \
                mock.patch.object(helper, "lease_lock", side_effect=contextlib.nullcontext), \
                mock.patch.object(helper, "remove_package_shutdown_marker", side_effect=lambda: events.append("marker")):
            helper.resume_package_sessions()
        self.assertEqual(["brokers", "leases", "marker"], events)

    def test_unowned_recovery_preserves_live_broker_and_skips_empty_state(self):
        with mock.patch.object(helper, "read_broker_manifests", return_value=[MANIFEST]), \
                mock.patch.object(helper, "proc_start_ticks", return_value=100), \
                mock.patch.object(helper, "lease_files") as files, \
                mock.patch.object(helper, "recover_remaining_lease_state") as recover:
            self.assertFalse(helper.recover_unowned_lease_state())
            files.assert_not_called()
            recover.assert_not_called()
        with mock.patch.object(helper, "read_broker_manifests", return_value=[MANIFEST]), \
                mock.patch.object(helper, "proc_start_ticks", return_value=101), \
                mock.patch.object(helper, "lease_files", return_value=[]), \
                mock.patch.object(helper, "recover_remaining_lease_state") as recover:
            self.assertFalse(helper.recover_unowned_lease_state())
            recover.assert_not_called()


if __name__ == "__main__":
    unittest.main()
