import importlib.machinery
import importlib.util
import io
import os
import unittest
from pathlib import Path
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_stale_lease", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)

LEASE = "11111111-2222-4333-8444-555555555555"


class UnownedLeaseRecoveryTest(unittest.TestCase):
    def test_lease_left_without_any_live_broker_is_removed_before_the_next_connect(self):
        dead = {"pid": 4242, "startTicks": 7, "uid": 1000, "leaseIds": []}
        with (
            mock.patch.object(helper, "read_broker_manifests", return_value=[dead]),
            mock.patch.object(helper, "proc_start_ticks", return_value=None),
            mock.patch.object(helper, "lease_files", return_value=[LEASE]),
            mock.patch.object(helper, "recover_remaining_lease_state") as recover,
        ):
            self.assertTrue(helper.recover_unowned_lease_state())
        recover.assert_called_once_with()

    def test_a_live_broker_keeps_its_unrecorded_lease(self):
        live = {"pid": 4242, "startTicks": 7, "uid": 1000, "leaseIds": []}
        with (
            mock.patch.object(helper, "read_broker_manifests", return_value=[live]),
            mock.patch.object(helper, "proc_start_ticks", return_value=7),
            mock.patch.object(helper, "lease_files", return_value=[LEASE]) as files,
            mock.patch.object(helper, "recover_remaining_lease_state") as recover,
        ):
            self.assertFalse(helper.recover_unowned_lease_state())
        recover.assert_not_called()
        files.assert_not_called()

    def test_nothing_to_recover_without_lease_files(self):
        with (
            mock.patch.object(helper, "read_broker_manifests", return_value=[]),
            mock.patch.object(helper, "lease_files", return_value=[]),
            mock.patch.object(helper, "recover_remaining_lease_state") as recover,
        ):
            self.assertFalse(helper.recover_unowned_lease_state())
        recover.assert_not_called()

    def test_broker_start_runs_recovery_and_survives_a_failed_cleanup(self):
        for failure in (None, helper.HelperError("A VPN network lease could not be fully removed")):
            with self.subTest(failure=failure):
                read_fd, write_fd = os.pipe()
                os.close(write_fd)
                errors = io.StringIO()
                broker = helper.SessionBroker(
                    uid=1000, gid=1000, input_fd=read_fd, output=io.StringIO(), error_output=errors,
                )
                lock = mock.MagicMock()
                with (
                    mock.patch.object(helper, "recover_orphaned_broker_manifests") as orphaned,
                    mock.patch.object(helper, "recover_unowned_lease_state", side_effect=failure) as unowned,
                    mock.patch.object(helper, "lease_lock", return_value=lock),
                    mock.patch.object(helper, "package_shutdown_in_progress", return_value=False),
                    mock.patch.object(helper, "proc_start_ticks", return_value=99),
                    mock.patch.object(broker, "_write_manifest"),
                    mock.patch.object(broker, "_remove_manifest"),
                ):
                    try:
                        broker.run()
                    finally:
                        os.close(read_fd)
                orphaned.assert_called_once_with()
                unowned.assert_called_once_with()
                if failure is not None:
                    self.assertIn("could not be fully removed", errors.getvalue())


if __name__ == "__main__":
    unittest.main()
