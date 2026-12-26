import importlib.machinery
import importlib.util
from pathlib import Path
import stat
import types
import unittest
from unittest import mock
from desktop.tests.helper_source_module import pin_systemd_resolved_dns_backend


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_installation", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


def file_info(mode, uid=0):
    return types.SimpleNamespace(st_mode=mode, st_uid=uid)


class HelperInstallationValidationTest(unittest.TestCase):
    def setUp(self):
        pin_systemd_resolved_dns_backend(self, helper)

    def test_installed_file_requires_trusted_regular_file_and_executable_modes(self):
        regular = file_info(stat.S_IFREG | 0o755)
        with mock.patch.object(helper.os, "lstat", return_value=regular), \
                mock.patch.object(helper.os.path, "realpath", return_value="/usr/libexec/ozero/tool"), \
                mock.patch.object(helper.os, "stat", return_value=regular):
            helper.validate_installed_file("/usr/libexec/ozero/tool", executable=True)

        invalid = (
            (file_info(stat.S_IFLNK | 0o777), regular, True),
            (file_info(stat.S_IFREG | 0o777), regular, False),
            (file_info(stat.S_IFREG | 0o755, uid=1000), regular, False),
            (file_info(stat.S_IFREG | stat.S_ISUID | 0o755), regular, False),
            (regular, file_info(stat.S_IFREG | 0o777), False),
            (regular, file_info(stat.S_IFREG | 0o644), True),
        )
        for path_info, target_info, executable in invalid:
            with self.subTest(path_info=path_info, target_info=target_info, executable=executable), \
                    mock.patch.object(helper.os, "lstat", return_value=path_info), \
                    mock.patch.object(helper.os.path, "realpath", return_value="/usr/libexec/ozero/tool"), \
                    mock.patch.object(helper.os, "stat", return_value=target_info), \
                    self.assertRaisesRegex(helper.HelperError, "not trusted"):
                helper.validate_installed_file("/usr/libexec/ozero/tool", executable=executable)

        with mock.patch.object(helper.os, "lstat", side_effect=OSError("missing")), \
                self.assertRaisesRegex(helper.HelperError, "component is unavailable"):
            helper.validate_installed_file("/usr/libexec/ozero/tool")

    def test_installed_executable_handles_regular_files_symlinks_and_missing_dependencies(self):
        regular = file_info(stat.S_IFREG | 0o755)
        symlink = file_info(stat.S_IFLNK | 0o777)
        with mock.patch.object(helper.os, "lstat", return_value=regular), \
                mock.patch.object(helper, "validate_installed_file") as validate_file, \
                mock.patch.object(helper, "validate_no_file_capabilities") as validate_caps:
            helper.validate_installed_executable("/usr/bin/ip")
        validate_file.assert_called_once_with("/usr/bin/ip", executable=True)
        validate_caps.assert_called_once_with("/usr/bin/ip")

        with mock.patch.object(helper.os, "lstat", return_value=symlink), \
                mock.patch.object(helper.os.path, "realpath", return_value="/usr/libexec/ozero/tool"), \
                mock.patch.object(helper, "validate_installed_file") as validate_file, \
                mock.patch.object(helper, "validate_no_file_capabilities") as validate_caps:
            helper.validate_installed_executable("/usr/libexec/ozero/tool-link")
        validate_file.assert_called_once_with("/usr/libexec/ozero/tool", executable=True)
        validate_caps.assert_called_once_with("/usr/libexec/ozero/tool")

        for owner, target in ((1000, "/usr/bin/tool"), (0, "/tmp/tool")):
            with self.subTest(owner=owner, target=target), \
                    mock.patch.object(helper.os, "lstat", return_value=file_info(stat.S_IFLNK | 0o777, owner)), \
                    mock.patch.object(helper.os.path, "realpath", return_value=target), \
                    self.assertRaisesRegex(helper.HelperError, "not trusted"):
                helper.validate_installed_executable("/usr/libexec/tool-link")

        with mock.patch.object(helper.os, "lstat", side_effect=FileNotFoundError()), \
                self.assertRaisesRegex(helper.MissingHelperDependency, "resolvectl is unavailable"):
            helper.validate_installed_executable(helper.RESOLVECTL_PATH)
        with mock.patch.object(helper.os, "lstat", side_effect=FileNotFoundError()), \
                self.assertRaisesRegex(helper.HelperError, "component is unavailable"):
            helper.validate_installed_executable("/usr/bin/ip")
        with mock.patch.object(helper.os, "lstat", side_effect=OSError("denied")), \
                self.assertRaisesRegex(helper.HelperError, "component is unavailable"):
            helper.validate_installed_executable("/usr/bin/ip")

    def test_non_usrmerge_path_selection_uses_only_fixed_candidates(self):
        candidates = ("/usr/sbin/ip", "/sbin/ip", "/bin/ip", "/usr/bin/ip")
        self.assertEqual(candidates, helper.IP_CANDIDATES)
        self.assertEqual(("/usr/sbin/nft", "/sbin/nft", "/bin/nft", "/usr/bin/nft"), helper.NFT_CANDIDATES)
        with mock.patch.object(helper.os.path, "lexists", side_effect=lambda path: path == "/sbin/ip"):
            self.assertEqual("/sbin/ip", helper.first_existing_system_executable(candidates))
        with mock.patch.object(helper.os.path, "lexists", return_value=False):
            self.assertEqual("/usr/sbin/ip", helper.first_existing_system_executable(candidates))

    def test_non_usrmerge_direct_executable_keeps_root_owned_parent_validation(self):
        regular = file_info(stat.S_IFREG | 0o755)
        directory = file_info(stat.S_IFDIR | 0o755)
        with mock.patch.object(helper.os, "lstat", side_effect=[regular, directory]), \
                mock.patch.object(helper, "validate_root_directory") as roots, \
                mock.patch.object(helper, "validate_installed_file") as trusted_file, \
                mock.patch.object(helper, "validate_no_file_capabilities") as capabilities:
            helper.validate_installed_executable("/sbin/ip")
        roots.assert_called_once_with("/sbin")
        trusted_file.assert_called_once_with("/sbin/ip", executable=True)
        capabilities.assert_called_once_with("/sbin/ip")

    def test_non_usrmerge_known_alias_validates_exact_trusted_directories(self):
        symlink = file_info(stat.S_IFLNK | 0o777)
        for target, raw in (("/bin/ip", "../../bin/ip"), ("/sbin/ip", "/sbin/ip")):
            with self.subTest(target=target), \
                    mock.patch.object(helper.os, "lstat", return_value=symlink), \
                    mock.patch.object(helper.os.path, "realpath", return_value=target), \
                    mock.patch.object(helper.os, "readlink", return_value=raw), \
                    mock.patch.object(helper, "validate_root_directory") as roots, \
                    mock.patch.object(helper, "validate_sbin_directory") as sbin, \
                    mock.patch.object(helper, "validate_installed_file") as trusted_file, \
                    mock.patch.object(helper, "validate_no_file_capabilities") as capabilities:
                helper.validate_installed_executable(helper.IP_PATH)
                roots.assert_has_calls([mock.call("/"), mock.call("/usr"), mock.call(str(Path(target).parent))])
                sbin.assert_called_once_with()
                trusted_file.assert_called_once_with(target, executable=True)
                capabilities.assert_called_once_with(target)

    def test_non_usrmerge_alias_rejects_arbitrary_or_indirect_targets(self):
        symlink = file_info(stat.S_IFLNK | 0o777)
        for path, target, raw in (
            (helper.IP_PATH, "/bin/sh", "/bin/sh"),
            (helper.IP_PATH, "/bin/private/ip", "/bin/private/ip"),
            (helper.IP_PATH, "/bin/ip", "/tmp/mutable-alias"),
            (helper.IP_PATH, "/bin/ip", "/tmp/mutable/../../bin/ip"),
            ("/usr/libexec/tool", "/bin/tool", "/bin/tool"),
        ):
            with self.subTest(path=path, target=target, raw=raw), \
                    mock.patch.object(helper.os, "lstat", return_value=symlink), \
                    mock.patch.object(helper.os.path, "realpath", return_value=target), \
                    mock.patch.object(helper.os, "readlink", return_value=raw), \
                    mock.patch.object(helper, "validate_installed_file") as trusted_file, \
                    self.assertRaisesRegex(helper.HelperError, "not trusted"):
                helper.validate_installed_executable(path)
            trusted_file.assert_not_called()

    def test_non_usrmerge_alias_rejects_untrusted_target_directory(self):
        symlink = file_info(stat.S_IFLNK | 0o777)
        with mock.patch.object(helper.os, "lstat", return_value=symlink), \
                mock.patch.object(helper.os.path, "realpath", return_value="/bin/ip"), \
                mock.patch.object(helper.os, "readlink", return_value="/bin/ip"), \
                mock.patch.object(helper, "validate_sbin_directory"), \
                mock.patch.object(helper, "validate_root_directory", side_effect=[
                    None, None, helper.HelperError("A required system directory is not trusted"),
                ]), \
                mock.patch.object(helper, "validate_installed_file") as trusted_file, \
                self.assertRaisesRegex(helper.HelperError, "not trusted"):
            helper.validate_installed_executable(helper.IP_PATH)
        trusted_file.assert_not_called()

    def test_installation_checks_all_required_files_and_runtime_capabilities(self):
        with mock.patch.object(helper.os.path, "realpath", return_value=helper.HELPER_PATH), \
                mock.patch.object(helper.os.path, "islink", return_value=False), \
                mock.patch.object(helper, "validate_root_directory") as roots, \
                mock.patch.object(helper, "validate_installed_file") as files, \
                mock.patch.object(helper, "validate_installed_executable") as executables, \
                mock.patch.object(helper, "validate_no_file_capabilities") as caps:
            helper.validate_installation(require_hev=True, require_warp=True, require_bydpi=True, require_singbox=True)
        self.assertEqual(5, roots.call_count)
        for path in (helper.HEV_PATH, helper.AWG_GO_PATH, helper.AWG_PATH, helper.BYEDPI_PATH, helper.SINGBOX_PATH):
            self.assertIn(mock.call(path, executable=True), files.call_args_list)
        self.assertIn(mock.call(helper.IP_PATH), executables.call_args_list)
        self.assertIn(mock.call(helper.RESOLVECTL_PATH), executables.call_args_list)
        self.assertGreaterEqual(caps.call_count, 6)

        with mock.patch.object(helper.os.path, "realpath", return_value="/tmp/helper"), \
                self.assertRaisesRegex(helper.HelperError, "installed helper path is invalid"):
            helper.validate_installation()

        with mock.patch.object(helper.os.path, "realpath", return_value=helper.HELPER_PATH), \
                mock.patch.object(helper.os.path, "islink", return_value=True), \
                mock.patch.object(helper, "validate_sbin_directory") as sbin, \
                mock.patch.object(helper, "validate_root_directory") as roots, \
                mock.patch.object(helper, "validate_installed_file"), \
                mock.patch.object(helper, "validate_installed_executable"), \
                mock.patch.object(helper, "validate_no_file_capabilities"):
            helper.validate_installation()
        sbin.assert_called_once_with()
        self.assertEqual(4, roots.call_count)

        with mock.patch.object(helper, "IP_PATH", "/sbin/ip"), \
                mock.patch.object(helper.os.path, "realpath", return_value=helper.HELPER_PATH), \
                mock.patch.object(helper.os.path, "lexists", return_value=False), \
                mock.patch.object(helper.os.path, "islink", return_value=False), \
                mock.patch.object(helper, "validate_root_directory") as roots, \
                mock.patch.object(helper, "validate_installed_file"), \
                mock.patch.object(helper, "validate_installed_executable") as executables, \
                mock.patch.object(helper, "validate_no_file_capabilities"):
            helper.validate_installation()
        self.assertEqual(4, roots.call_count)
        executables.assert_called_once_with("/sbin/ip")


if __name__ == "__main__":
    unittest.main()
