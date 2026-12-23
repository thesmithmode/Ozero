import hashlib
import importlib.machinery
import importlib.util
import io
import os
from pathlib import Path
import stat
import subprocess
import types
import unittest
from unittest import mock
from desktop.tests.helper_source_module import pin_systemd_resolved_dns_backend, pin_tunnel_link_index


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_preflight", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


def file_info(mode, uid=0, gid=0, size=0):
    return types.SimpleNamespace(
        st_mode=mode,
        st_uid=uid,
        st_gid=gid,
        st_size=size,
        st_rdev=os.makedev(10, 200),
        st_nlink=1,
    )


class HelperRuntimePreflightTest(unittest.TestCase):
    def setUp(self):
        pin_systemd_resolved_dns_backend(self, helper)
        pin_tunnel_link_index(self, helper)

    def test_file_sha256_checks_root_owned_regular_file_and_reads_to_eof(self):
        contents = b"runtime binary"
        digest = hashlib.sha256(contents).hexdigest()
        with mock.patch.object(helper.os, "open", return_value=9), \
                mock.patch.object(helper.os, "fstat", return_value=file_info(stat.S_IFREG | 0o755)), \
                mock.patch.object(helper.os, "read", side_effect=[contents[:4], contents[4:], b""]), \
                mock.patch.object(helper.os, "close"):
            self.assertEqual(digest, helper.file_sha256("/runtime"))

        for metadata in (file_info(stat.S_IFDIR | 0o755),
                         file_info(stat.S_IFREG | 0o777),
                         file_info(stat.S_IFREG | 0o755, uid=1000)):
            with self.subTest(metadata=metadata), \
                    mock.patch.object(helper.os, "open", return_value=9), \
                    mock.patch.object(helper.os, "fstat", return_value=metadata), \
                    mock.patch.object(helper.os, "close"), \
                    self.assertRaisesRegex(helper.HelperError, "not trusted"):
                helper.file_sha256("/runtime")

        with mock.patch.object(helper.os, "open", side_effect=OSError("missing")), \
                self.assertRaisesRegex(helper.HelperError, "unavailable"):
            helper.file_sha256("/runtime")

    def test_hev_identity_file_is_trusted_and_contains_a_sha256(self):
        digest = "a" * 64
        with mock.patch.object(helper, "validate_installed_file"), \
                mock.patch.object(helper.os, "open", return_value=9), \
                mock.patch.object(helper.os, "fstat", return_value=file_info(stat.S_IFREG | 0o644, size=65)), \
                mock.patch.object(helper.os, "read", return_value=(digest + "\n").encode()), \
                mock.patch.object(helper.os, "close"):
            self.assertEqual(digest, helper.read_hev_runtime_sha256())

        invalid_files = (
            file_info(stat.S_IFLNK | 0o777, size=65),
            file_info(stat.S_IFREG | 0o666, size=65),
            file_info(stat.S_IFREG | 0o644, uid=1000, size=65),
            file_info(stat.S_IFREG | 0o644, size=129),
        )
        for metadata in invalid_files:
            with self.subTest(metadata=metadata), \
                    mock.patch.object(helper, "validate_installed_file"), \
                    mock.patch.object(helper.os, "open", return_value=9), \
                    mock.patch.object(helper.os, "fstat", return_value=metadata), \
                    mock.patch.object(helper.os, "close"), \
                    self.assertRaisesRegex(helper.HelperError, "not trusted"):
                helper.read_hev_runtime_sha256()

        for value in (b"not-a-digest", b"\xff"):
            with self.subTest(value=value), \
                    mock.patch.object(helper, "validate_installed_file"), \
                    mock.patch.object(helper.os, "open", return_value=9), \
                    mock.patch.object(helper.os, "fstat", return_value=file_info(stat.S_IFREG | 0o644)), \
                    mock.patch.object(helper.os, "read", return_value=value), \
                    mock.patch.object(helper.os, "close"), \
                    self.assertRaisesRegex(helper.HelperError, "identity is invalid"):
                helper.read_hev_runtime_sha256()

    def test_hev_and_bydpi_binaries_are_pinned_and_executable(self):
        contents = b"hev binary"
        digest = hashlib.sha256(contents).hexdigest()
        with mock.patch.object(helper, "validate_installed_file"), \
                mock.patch.object(helper, "read_hev_runtime_sha256", return_value=digest), \
                mock.patch.object(helper.os, "open", return_value=9), \
                mock.patch.object(helper.os, "fstat", return_value=file_info(stat.S_IFREG | 0o755, size=len(contents))), \
                mock.patch.object(helper.os, "read", side_effect=[contents, b""]), \
                mock.patch.object(helper.os, "close"):
            helper.validate_hev_binary(digest)

        with mock.patch.object(helper, "validate_installed_file"), \
                mock.patch.object(helper, "read_hev_runtime_sha256", return_value=digest), \
                self.assertRaisesRegex(helper.HelperError, "identity is unsupported"):
            helper.validate_hev_binary("b" * 64)

        with mock.patch.object(helper, "validate_installed_file"), \
                mock.patch.object(helper, "read_hev_runtime_sha256", return_value=digest), \
                mock.patch.object(helper.os, "open", return_value=9), \
                mock.patch.object(helper.os, "fstat", return_value=file_info(stat.S_IFREG | 0o755)), \
                mock.patch.object(helper.os, "read", side_effect=[b"changed", b""]), \
                mock.patch.object(helper.os, "close"), \
                self.assertRaisesRegex(helper.HelperError, "checksum does not match"):
            helper.validate_hev_binary(digest)

        with mock.patch.object(helper, "validate_installed_file"), \
                mock.patch.object(helper, "validate_no_file_capabilities"), \
                mock.patch.object(helper.os, "open", return_value=9), \
                mock.patch.object(helper.os, "fstat", return_value=file_info(stat.S_IFREG | 0o755, size=20)), \
                mock.patch.object(helper.os, "close"):
            helper.validate_bydpi_binary()

        for metadata in (
            file_info(stat.S_IFREG | 0o777, size=20),
            file_info(stat.S_IFREG | 0o4755, size=20),
            file_info(stat.S_IFREG | 0o755, size=0),
            file_info(stat.S_IFREG | 0o755, size=helper.MAX_EXECUTABLE_SIZE + 1),
        ):
            with self.subTest(metadata=metadata), \
                    mock.patch.object(helper, "validate_installed_file"), \
                    mock.patch.object(helper, "validate_no_file_capabilities"), \
                    mock.patch.object(helper.os, "open", return_value=9), \
                    mock.patch.object(helper.os, "fstat", return_value=metadata), \
                    mock.patch.object(helper.os, "close"), \
                    self.assertRaisesRegex(helper.HelperError, "not trusted"):
                helper.validate_bydpi_binary()

    def test_tun_device_access_checks_character_device_identity_and_permissions(self):
        with mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os, "lstat", return_value=file_info(stat.S_IFCHR | 0o600)):
            helper.validate_tun_device_access(0, 0)

        group_access = file_info(stat.S_IFCHR | 0o060, gid=44)
        with mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os, "lstat", return_value=group_access):
            helper.validate_tun_device_access(1000, 44)

        world_access = file_info(stat.S_IFCHR | 0o006, gid=44)
        with mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os, "lstat", return_value=world_access):
            helper.validate_tun_device_access(1000, 45)

        for metadata in (file_info(stat.S_IFREG | 0o666),
                         types.SimpleNamespace(st_mode=stat.S_IFCHR | 0o666, st_uid=0, st_gid=0,
                                               st_rdev=os.makedev(1, 2))):
            with self.subTest(metadata=metadata), \
                    mock.patch.object(helper, "validate_root_directory"), \
                    mock.patch.object(helper.os, "lstat", return_value=metadata), \
                    self.assertRaisesRegex(helper.HelperError, "TUN device is not trusted"):
                helper.validate_tun_device_access(1000, 1000)

        with mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os, "lstat", side_effect=OSError("missing")), \
                self.assertRaisesRegex(helper.HelperError, "TUN device is unavailable"):
            helper.validate_tun_device_access(1000, 1000)
        with mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os, "lstat", return_value=file_info(stat.S_IFCHR | 0o600)), \
                self.assertRaisesRegex(helper.HelperError, "cannot read and write"):
            helper.validate_tun_device_access(1000, 1000)

    def test_awg_uapi_directory_creation_and_path_trust(self):
        expected = os.path.join("/run", "amneziawg")
        with mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os.path, "realpath", side_effect=["/run", "/run", expected]), \
                mock.patch.object(helper.os, "mkdir") as mkdir, \
                mock.patch.object(helper.os, "chmod") as chmod:
            self.assertEqual(expected, helper.ensure_awg_uapi_directory())
        mkdir.assert_called_once_with(expected, 0o755)
        chmod.assert_called_once_with(expected, 0o755)

        with mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os.path, "realpath", side_effect=["/var/run", "/var/run", "/var/run/amneziawg"]), \
                mock.patch.object(helper.os, "mkdir", side_effect=FileExistsError), \
                mock.patch.object(helper.os, "chmod") as chmod:
            helper.ensure_awg_uapi_directory()
        chmod.assert_not_called()

        with mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os.path, "realpath", side_effect=["/tmp", expected]), \
                self.assertRaisesRegex(helper.HelperError, "path is not trusted"):
            helper.ensure_awg_uapi_directory()
        with mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os.path, "realpath", side_effect=["/run", "/run", expected]), \
                mock.patch.object(helper.os, "mkdir", side_effect=OSError("denied")), \
                self.assertRaisesRegex(helper.HelperError, "directory is unavailable"):
            helper.ensure_awg_uapi_directory()

    def test_resolvectl_maps_failures_and_applies_all_dns_settings(self):
        success = types.SimpleNamespace(stdout=b"", stderr=b"", returncode=0)
        with mock.patch.object(helper, "read_resolver_config", return_value=["nameserver 127.0.0.53"]), \
                mock.patch.object(helper.subprocess, "run", return_value=success) as run:
            helper.apply_warp_dns("awg0", ["1.1.1.1"], "resolved", 42)
        self.assertEqual(3, run.call_count)
        with mock.patch.object(helper.subprocess, "run", return_value=success) as run:
            helper.revert_warp_dns("awg0", "resolved", 42)
        self.assertEqual([helper.RESOLVECTL_PATH, "revert", "42"], run.call_args.args[0])

        cases = (
            (FileNotFoundError(), "MissingHelperDependency"),
            (OSError("failed"), "WARP DNS settings could not be applied"),
            (subprocess.TimeoutExpired("resolvectl", 1), "WARP DNS settings could not be applied"),
        )
        for failure, message in cases:
            expected = helper.MissingHelperDependency if message == "MissingHelperDependency" else helper.HelperError
            with self.subTest(message=message), \
                    mock.patch.object(helper.subprocess, "run", side_effect=failure), \
                    self.assertRaises(expected):
                helper.run_resolvectl(["revert", "awg0"])

        for result in (
            types.SimpleNamespace(stdout=b"x" * (helper.MAX_PROC_OUTPUT_BYTES + 1), stderr=b"", returncode=0),
            types.SimpleNamespace(stdout=b"", stderr=b"", returncode=1),
        ):
            with self.subTest(result=result), \
                    mock.patch.object(helper.subprocess, "run", return_value=result), \
                    self.assertRaises(helper.HelperError):
                helper.run_resolvectl(["revert", "awg0"])

    def test_dns_mutation_failure_is_typed_without_logging_servers_or_raw_stderr(self):
        failed = subprocess.CompletedProcess([], 1, b"", b"Access denied: private diagnostic")
        with mock.patch.object(helper, "validate_resolved_dns_root_exclusive"), \
                mock.patch.object(helper.subprocess, "run", return_value=failed), \
                self.assertRaises(helper.ResolverAccessError) as raised:
            helper.apply_warp_dns("awg0", ["192.0.2.53"])

        self.assertIn("resolvectl dns exited with status 1 (access denied)", str(raised.exception))
        self.assertNotIn("192.0.2.53", str(raised.exception))
        self.assertNotIn("private diagnostic", str(raised.exception))
        self.assertEqual(
            ("RESOLVER_ACCESS_DENIED", {}),
            helper.SessionBroker._safe_error_payload(helper.SessionBroker.ERROR_MESSAGE, raised.exception),
        )

    def test_awg_configuration_retries_until_ready_or_stops(self):
        running = mock.Mock()
        running.poll.return_value = None
        success = types.SimpleNamespace(returncode=0)
        with mock.patch.object(helper.subprocess, "run", return_value=success), \
                mock.patch.object(helper.time, "monotonic", side_effect=[0.0, 0.0]), \
                mock.patch.object(helper, "STOP_REQUESTED", False):
            helper.configure_awg("awg0", "[Interface]\n", running)

        with mock.patch.object(helper, "STOP_REQUESTED", True), \
                self.assertRaisesRegex(helper.HelperError, "startup was interrupted"):
            helper.configure_awg("awg0", "profile", running)
        cancelled = mock.Mock()
        cancelled.is_set.return_value = True
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper.subprocess, "run") as run, \
                self.assertRaisesRegex(helper.HelperError, "startup was interrupted"):
            helper.configure_awg("awg0", "profile", running, cancelled)
        run.assert_not_called()
        cancelled.is_set.side_effect = [False, True]
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper.subprocess, "run", return_value=success), \
                self.assertRaisesRegex(helper.HelperError, "startup was interrupted"):
            helper.configure_awg("awg0", "profile", running, cancelled)
        exited = mock.Mock()
        exited.poll.return_value = 1
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                self.assertRaisesRegex(helper.HelperError, "exited during startup"):
            helper.configure_awg("awg0", "profile", exited)

        failed = types.SimpleNamespace(returncode=1)
        clock = iter((0.0, 0.0, helper.AWG_STARTUP_TIMEOUT_SECONDS + 1))
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper.subprocess, "run", return_value=failed), \
                mock.patch.object(helper.time, "monotonic", side_effect=lambda: next(clock)), \
                mock.patch.object(helper.time, "sleep"), \
                self.assertRaisesRegex(helper.HelperError, "did not become ready"):
            helper.configure_awg("awg0", "profile", running)


if __name__ == "__main__":
    unittest.main()
