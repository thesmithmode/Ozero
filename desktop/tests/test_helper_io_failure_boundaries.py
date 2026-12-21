import importlib.machinery
import importlib.util
import os
from pathlib import Path
import stat
from types import SimpleNamespace
import unittest
from unittest import mock

HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_io_boundaries_helper", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperIoFailureBoundariesTest(unittest.TestCase):
    def test_write_all_retries_partial_writes_and_rejects_zero_progress(self):
        chunks = []

        def write(_descriptor, data):
            chunks.append(bytes(data))
            return min(2, len(data))

        with mock.patch.object(helper.os, "write", side_effect=write):
            helper.write_all(71, b"abcde")
        self.assertEqual([b"abcde", b"cde", b"e"], chunks)
        with mock.patch.object(helper.os, "write", return_value=0), \
                self.assertRaisesRegex(OSError, "short write"):
            helper.write_all(71, b"abc")

    def test_lock_rejects_untrusted_file_and_closes_descriptor(self):
        info = SimpleNamespace(st_mode=stat.S_IFREG | 0o600, st_uid=1000, st_nlink=1)
        with mock.patch.object(helper, "ensure_state_directory"), \
                mock.patch.object(helper.os, "open", return_value=71), \
                mock.patch.object(helper.os, "fstat", return_value=info), \
                mock.patch.object(helper.os, "close") as close, \
                mock.patch.object(helper.fcntl, "flock") as flock:
            with self.assertRaisesRegex(helper.HelperError, "lock is not trusted"):
                with helper.lease_lock():
                    self.fail("untrusted lock was acquired")
        close.assert_called_once_with(71)
        flock.assert_called_once_with(71, helper.fcntl.LOCK_UN)

    def test_sbin_directory_validates_directory_and_merged_usr_link(self):
        for mode, target in ((stat.S_IFDIR | 0o755, "/usr/sbin"), (stat.S_IFLNK | 0o777, "/usr/bin")):
            with self.subTest(target=target), \
                    mock.patch.object(helper.os, "lstat", return_value=SimpleNamespace(st_mode=mode, st_uid=0)), \
                    mock.patch.object(helper.os.path, "realpath", return_value="/usr/bin"), \
                    mock.patch.object(helper, "validate_root_directory") as validate:
                helper.validate_sbin_directory()
            validate.assert_called_once_with(target)

    def test_hev_config_removal_rejects_untrusted_owner(self):
        info = SimpleNamespace(st_mode=stat.S_IFREG | 0o400, st_uid=1001, st_nlink=1)
        with mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os, "lstat", return_value=info), \
                mock.patch.object(helper.os, "unlink") as unlink, \
                self.assertRaisesRegex(helper.HelperError, "configuration is not trusted"):
            helper.remove_hev_config("01234567-89ab-cdef-0123-456789abcdef", 1000)
        unlink.assert_not_called()

    def test_hev_configuration_includes_ipv6_only_when_provided(self):
        request = {"interfaceName": "ozero-hev0", "mtu": 1280, "ipv4Address": "10.0.0.2",
                   "ipv6Address": "fd00::2", "socksPort": 1080, "socksHost": "127.0.0.1", "udpMode": "udp"}
        self.assertIn(b"ipv6: 'fd00::2'", helper.build_hev_config(request))
        request["ipv6Address"] = None
        self.assertNotIn(b"ipv6:", helper.build_hev_config(request))


if __name__ == "__main__":
    unittest.main()
