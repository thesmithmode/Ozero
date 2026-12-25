import importlib.machinery
import importlib.util
import json
import os
from pathlib import Path
import stat
import tempfile
import threading
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_state_storage", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperStateStorageTest(unittest.TestCase):
    lease_id = "12345678-1234-1234-1234-123456789abc"

    def test_create_and_replace_state_atomically(self):
        with tempfile.TemporaryDirectory() as directory:
            state_directory = Path(directory)
            state = {"uuid": self.lease_id, "phase": "starting"}
            with mock.patch.object(helper, "STATE_DIRECTORY", str(state_directory)):
                helper.write_state(state, create=True)
                path = state_directory / f"{self.lease_id}.json"
                self.assertEqual(json.dumps(state, separators=(",", ":"), sort_keys=True).encode(), path.read_bytes())

                updated = dict(state, phase="active")
                helper.write_state(updated)
                self.assertEqual("active", json.loads(path.read_text())["phase"])
                self.assertEqual([self.lease_id], helper.lease_files())

    def test_create_refuses_an_existing_lease_id_and_removes_temporary_files(self):
        with tempfile.TemporaryDirectory() as directory:
            state = {"uuid": self.lease_id}
            with mock.patch.object(helper, "STATE_DIRECTORY", directory):
                helper.write_state(state, create=True)
                with self.assertRaisesRegex(helper.HelperError, "already exists"):
                    helper.write_state(state, create=True)
                self.assertEqual([f"{self.lease_id}.json"], os.listdir(directory))

    def test_write_state_cleans_temporary_file_when_write_fails(self):
        with tempfile.TemporaryDirectory() as directory:
            with mock.patch.object(helper, "STATE_DIRECTORY", directory), \
                    mock.patch.object(helper, "write_all", side_effect=OSError("disk full")):
                with self.assertRaisesRegex(helper.HelperError, "could not be written"):
                    helper.write_state({"uuid": self.lease_id})
            self.assertEqual([], os.listdir(directory))

    def test_read_state_validates_owned_regular_file_and_returns_decoded_state(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / f"{self.lease_id}.json"
            raw = {"uuid": self.lease_id, "phase": "active"}
            path.write_text(json.dumps(raw))
            trusted = mock.Mock(st_mode=stat.S_IFREG | 0o600, st_uid=0, st_nlink=1, st_size=path.stat().st_size)
            with mock.patch.object(helper, "STATE_DIRECTORY", directory), \
                    mock.patch.object(helper.os, "fstat", return_value=trusted), \
                    mock.patch.object(helper, "validate_state", side_effect=lambda value, _lease_id: value):
                self.assertEqual(raw, helper.read_state(self.lease_id))

    def test_read_state_returns_none_for_missing_state(self):
        with mock.patch.object(helper.os, "open", side_effect=FileNotFoundError):
            self.assertIsNone(helper.read_state(self.lease_id))

    def test_read_state_rejects_untrusted_or_oversized_file(self):
        for info in (
            mock.Mock(st_mode=stat.S_IFLNK | 0o777, st_uid=0, st_nlink=1, st_size=1),
            mock.Mock(st_mode=stat.S_IFREG | 0o644, st_uid=0, st_nlink=1, st_size=1),
            mock.Mock(st_mode=stat.S_IFREG | 0o600, st_uid=1000, st_nlink=1, st_size=1),
            mock.Mock(st_mode=stat.S_IFREG | 0o600, st_uid=0, st_nlink=2, st_size=1),
            mock.Mock(
                st_mode=stat.S_IFREG | 0o600,
                st_uid=0,
                st_nlink=1,
                st_size=helper.MAX_STATE_BYTES + 1,
            ),
        ):
            with self.subTest(info=info):
                with tempfile.TemporaryDirectory() as directory:
                    path = Path(directory) / f"{self.lease_id}.json"
                    path.write_text("{}")
                    with mock.patch.object(helper, "STATE_DIRECTORY", directory), \
                            mock.patch.object(helper.os, "fstat", return_value=info):
                        with self.assertRaisesRegex(helper.HelperError, "not trusted"):
                            helper.read_state(self.lease_id)

    def test_lease_lock_releases_the_advisory_lock_after_use(self):
        with tempfile.TemporaryDirectory() as directory:
            lock_path = Path(directory) / "lease.lock"
            trusted = mock.Mock(st_mode=stat.S_IFREG | 0o600, st_uid=0, st_nlink=1)
            with mock.patch.object(helper, "ensure_state_directory"), \
                    mock.patch.object(helper, "LOCK_PATH", str(lock_path)), \
                    mock.patch.object(helper.os, "fstat", return_value=trusted):
                with helper.lease_lock():
                    self.assertTrue(lock_path.exists())
            self.assertEqual(0o600, stat.S_IMODE(lock_path.stat().st_mode))

    def test_broker_admission_uses_separate_lock_and_serializes_competing_openers(self):
        entered = threading.Event()
        attempted = threading.Event()
        def compete():
            attempted.set()
            with helper.broker_admission_lock():
                entered.set()
        with tempfile.TemporaryDirectory() as directory:
            trusted = mock.Mock(st_mode=stat.S_IFREG | 0o600, st_uid=0, st_nlink=1)
            with mock.patch.object(helper, "ensure_state_directory"), \
                    mock.patch.object(helper, "STATE_DIRECTORY", directory), \
                    mock.patch.object(helper, "LOCK_PATH", str(Path(directory) / "lock")), \
                    mock.patch.object(helper.os, "fstat", return_value=trusted):
                worker = threading.Thread(target=compete)
                with helper.broker_admission_lock():
                    worker.start()
                    self.assertTrue(attempted.wait(2))
                    with helper.lease_lock():
                        self.assertFalse(entered.wait(0.1))
                worker.join(2)
                self.assertFalse(worker.is_alive())
                self.assertTrue(entered.is_set())
                self.assertEqual(0o600, stat.S_IMODE((Path(directory) / "broker-admission.lock").stat().st_mode))

    def test_lease_lock_reports_unavailable_lock_file(self):
        with mock.patch.object(helper, "ensure_state_directory"), \
                mock.patch.object(helper.os, "open", side_effect=PermissionError):
            with self.assertRaisesRegex(helper.HelperError, "lock is unavailable"):
                with helper.lease_lock():
                    self.fail("unavailable lock must not be acquired")


if __name__ == "__main__":
    unittest.main()
