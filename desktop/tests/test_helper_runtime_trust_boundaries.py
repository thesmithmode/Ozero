import importlib.machinery
import importlib.util
import io
from pathlib import Path
import stat
from types import SimpleNamespace
import unittest
from unittest import mock

HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_runtime_trust_helper", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperRuntimeTrustBoundariesTest(unittest.TestCase):
    def test_broker_manifest_rejects_non_object_and_closes_descriptor(self):
        info = SimpleNamespace(st_mode=stat.S_IFREG | 0o600, st_uid=0, st_size=2)
        with mock.patch.object(helper.os, "open", return_value=71), \
                mock.patch.object(helper.os, "fstat", return_value=info), \
                mock.patch.object(helper.os, "fdopen", return_value=io.BytesIO(b"[]")), \
                mock.patch.object(helper.os, "close") as close:
            with self.assertRaisesRegex(helper.HelperError, "session state is invalid"):
                helper.read_broker_manifest(42)
        close.assert_called_once_with(71)

    def test_shutdown_marker_removal_reports_unlink_failure(self):
        with mock.patch.object(helper, "package_shutdown_in_progress", return_value=True), \
                mock.patch.object(helper.os, "unlink", side_effect=PermissionError), \
                mock.patch.object(helper, "fsync_state_directory") as sync:
            with self.assertRaisesRegex(helper.HelperError, "could not be removed"):
                helper.remove_package_shutdown_marker()
        sync.assert_not_called()

    def test_bridge_cleanup_rejects_route_for_wrong_address_family(self):
        route = {"dst": "2001:db8::/32", "dev": "ozero0"}
        self.assertIsNone(helper.bridge_route_delete_arguments(route, 123, 4))
        self.assertIsNotNone(helper.bridge_route_delete_arguments(route, 123, 6))

    def test_awg_directory_rejects_redirected_path(self):
        with mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os, "mkdir", side_effect=FileExistsError), \
                mock.patch.object(helper.os.path, "realpath", return_value="/unexpected"):
            with self.assertRaisesRegex(helper.HelperError, "UAPI directory path is not trusted"):
                helper.ensure_awg_uapi_directory()

    def test_hev_preflight_rejects_incomplete_auxiliary_vector(self):
        with mock.patch("builtins.open", return_value=io.BytesIO(b"")):
            with self.assertRaisesRegex(helper.HelperError, "сигнального стека"):
                helper.validate_hev_signal_stack_preflight()

    def test_resolver_activation_timeout_is_distinguished(self):
        result = SimpleNamespace(returncode=1, stdout=b"", stderr=b"Failed to activate org.freedesktop.resolve1: timed out")
        with mock.patch.object(helper.subprocess, "run", return_value=result):
            with self.assertRaises(helper.ResolverActivationTimeout):
                helper.resolved_status(["status"])


if __name__ == "__main__":
    unittest.main()
