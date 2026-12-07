import importlib.machinery
import importlib.util
import os
from pathlib import Path
import stat
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_installation", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperInstallationTest(unittest.TestCase):
    def test_ip_may_be_the_merged_usr_symlink_shipped_by_debian_13_and_ubuntu_25_04(self):
        real_realpath = os.path.realpath

        def realpath(path):
            return helper.HELPER_PATH if path == helper.__file__ else real_realpath(path)

        with mock.patch.object(helper.os.path, "realpath", side_effect=realpath), \
                mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper, "validate_sbin_directory"), \
                mock.patch.object(helper, "validate_installed_file") as installed_file, \
                mock.patch.object(helper, "validate_installed_executable") as installed_executable:
            helper.validate_installation()

        installed_executable.assert_any_call(helper.IP_PATH)
        self.assertNotIn(mock.call(helper.IP_PATH, executable=True), installed_file.call_args_list)

    @unittest.skipUnless(
        os.path.islink(helper.IP_PATH)
        and os.path.realpath(helper.IP_PATH).startswith("/usr/")
        and os.lstat(helper.IP_PATH).st_uid == 0
        and os.stat(helper.IP_PATH).st_uid == 0,
        "needs a root-owned merged-usr ip symlink",
    )
    def test_trusted_ip_symlink_on_this_host_is_accepted(self):
        info = os.lstat(helper.IP_PATH)
        self.assertTrue(stat.S_ISLNK(info.st_mode))

        helper.validate_installed_executable(helper.IP_PATH)

    def test_root_owned_ip_symlink_to_usr_executable_is_accepted(self):
        link = mock.Mock(st_mode=stat.S_IFLNK | 0o777, st_uid=0)
        target = mock.Mock(st_mode=stat.S_IFREG | 0o755, st_uid=0)

        def lstat(path):
            return link if path == helper.IP_PATH else target

        with mock.patch.object(helper.os, "lstat", side_effect=lstat), \
                mock.patch.object(helper.os, "stat", return_value=target), \
                mock.patch.object(helper.os.path, "realpath", return_value="/usr/bin/ip"), \
                mock.patch.object(helper, "validate_no_file_capabilities") as validate_capabilities:
            helper.validate_installed_executable(helper.IP_PATH)

        validate_capabilities.assert_called_once_with("/usr/bin/ip")

    def test_missing_resolvectl_reaches_the_broker_client_without_local_paths(self):
        with mock.patch.object(helper.os, "lstat", side_effect=FileNotFoundError("/private/location")):
            with self.assertRaises(helper.HelperError) as raised:
                helper.validate_installed_executable(helper.RESOLVECTL_PATH)
        self.assertEqual("resolvectl is unavailable", helper.SessionBroker._safe_failure_message(raised.exception))

    def test_missing_nmcli_reaches_the_broker_client_without_local_paths(self):
        with mock.patch.object(helper.subprocess, "run", side_effect=FileNotFoundError("/private/location")):
            with self.assertRaises(helper.HelperError) as raised:
                helper.active_network_manager_vpns()
        self.assertEqual("nmcli is unavailable", helper.SessionBroker._safe_failure_message(raised.exception))

    def test_ip_symlink_outside_usr_is_rejected(self):
        link = mock.Mock(st_mode=stat.S_IFLNK | 0o777, st_uid=0)
        with mock.patch.object(helper.os, "lstat", return_value=link), \
                mock.patch.object(helper.os.path, "realpath", return_value="/tmp/ip"):
            with self.assertRaisesRegex(helper.HelperError, "not trusted"):
                helper.validate_installed_executable(helper.IP_PATH)


if __name__ == "__main__":
    unittest.main()
