import contextlib
import importlib.machinery
import importlib.util
import io
import os
import threading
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

    def test_admission_serializes_no_live_owner_recovery_with_manifest_publication(self):
        admission = threading.Lock()
        recovering = threading.Event()
        release = threading.Event()
        manifests = []
        leases = [LEASE]
        recovered = []
        published = threading.Event()
        adopted_id = "22222222-2222-4222-8222-222222222222"
        brokers = [helper.SessionBroker(1000 + i, 1000 + i, 0, io.StringIO()) for i in range(2)]

        def recover():
            recovering.set()
            if not release.wait(3):
                raise AssertionError("Test recovery was not released")
            recovered.extend(leases)
            leases.clear()

        def publish(index):
            manifests.append({"pid": 10 + index, "startTicks": 77, "uid": 1000 + index, "leaseIds": []})
            if index == 0:
                leases.append(adopted_id)
            else:
                published.set()

        errors = []
        def admit(index):
            try:
                helper.admit_persistent_broker(brokers[index])
            except BaseException as failure:
                errors.append(failure)

        with (
            mock.patch.object(helper, "broker_admission_lock", side_effect=lambda: admission),
            mock.patch.object(helper, "lease_lock", side_effect=contextlib.nullcontext),
            mock.patch.object(helper, "package_shutdown_in_progress", return_value=False),
            mock.patch.object(helper, "recover_orphaned_broker_manifests"),
            mock.patch.object(helper, "read_broker_manifests", side_effect=lambda: list(manifests)),
            mock.patch.object(helper, "proc_start_ticks", return_value=77),
            mock.patch.object(helper, "lease_files", side_effect=lambda: list(leases)),
            mock.patch.object(helper, "recover_remaining_lease_state", side_effect=recover),
            mock.patch.object(brokers[0], "_write_manifest", side_effect=lambda: publish(0)),
            mock.patch.object(brokers[1], "_write_manifest", side_effect=lambda: publish(1)),
        ):
            first = threading.Thread(target=admit, args=(0,))
            second = threading.Thread(target=admit, args=(1,))
            first.start()
            try:
                self.assertTrue(recovering.wait(3))
                second.start()
                self.assertFalse(published.wait(0.1))
            finally:
                release.set()
                first.join(3)
                if second.ident is not None:
                    second.join(3)
        self.assertFalse(first.is_alive())
        self.assertFalse(second.is_alive())
        self.assertEqual([], errors)
        self.assertTrue(published.is_set())
        self.assertEqual([LEASE], recovered)
        self.assertEqual([adopted_id], leases)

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
                    mock.patch.object(helper, "broker_admission_lock", side_effect=contextlib.nullcontext),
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
