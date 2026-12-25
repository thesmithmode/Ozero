import socket
import contextlib
import importlib.machinery
import importlib.util
import io
import json
from pathlib import Path
import stat
import tempfile
import threading
import types
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_remaining_state_io", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


LEASE_ID = "01234567-89ab-cdef-0123-456789abcdef"


class HelperAtomicStateTest(unittest.TestCase):
    def test_write_state_creates_replaces_and_rejects_existing_lease_ids(self):
        with tempfile.TemporaryDirectory() as directory, \
                mock.patch.object(helper, "STATE_DIRECTORY", directory):
            state = {"uuid": LEASE_ID, "phase": "starting"}
            helper.write_state(state, create=True)
            target = Path(directory) / (LEASE_ID + ".json")
            self.assertEqual(state, json.loads(target.read_text(encoding="utf-8")))
            helper.write_state(dict(state, phase="active"))
            self.assertEqual("active", json.loads(target.read_text(encoding="utf-8"))["phase"])
            with self.assertRaisesRegex(helper.HelperError, "already exists"):
                helper.write_state(state, create=True)

    def test_write_state_cleans_temporary_files_on_open_write_fsync_and_replace_errors(self):
        state = {"uuid": LEASE_ID, "phase": "starting"}
        with tempfile.TemporaryDirectory() as directory, \
                mock.patch.object(helper, "STATE_DIRECTORY", directory):
            with mock.patch.object(helper.os, "open", side_effect=OSError("denied")), \
                    self.assertRaisesRegex(helper.HelperError, "could not be written"):
                helper.write_state(state)

            for failing_call in (
                mock.patch.object(helper, "write_all", side_effect=OSError("short write")),
                mock.patch.object(helper.os, "fsync", side_effect=OSError("sync failed")),
            ):
                with failing_call, self.assertRaisesRegex(helper.HelperError, "could not be written"):
                    helper.write_state(state)
                self.assertEqual([], list(Path(directory).iterdir()))

            with mock.patch.object(helper.os, "replace", side_effect=OSError("rename failed")), \
                    self.assertRaisesRegex(helper.HelperError, "could not be written"):
                helper.write_state(state)
            self.assertEqual([], list(Path(directory).iterdir()))

    def test_read_broker_manifest_checks_metadata_schema_and_duplicate_leases(self):
        value = {
            "version": helper.STATE_VERSION,
            "pid": 4321,
            "uid": 1000,
            "startTicks": 77,
            "leaseIds": [LEASE_ID],
        }
        raw = json.dumps(value).encode("utf-8")
        metadata = types.SimpleNamespace(st_mode=stat.S_IFREG | 0o600, st_uid=0, st_size=len(raw))

        def read_with(data=raw, info=metadata, open_error=None):
            with mock.patch.object(helper, "broker_manifest_path", return_value="/run/state.json"), \
                    mock.patch.object(helper.os, "open", side_effect=open_error or [7]), \
                    mock.patch.object(helper.os, "fstat", return_value=info), \
                    mock.patch.object(helper.os, "fdopen", return_value=io.BytesIO(data)), \
                    mock.patch.object(helper.os, "close"):
                return helper.read_broker_manifest(4321)

        self.assertEqual([LEASE_ID], read_with()["leaseIds"])
        with mock.patch.object(helper, "broker_manifest_path", return_value="/missing"), \
                mock.patch.object(helper.os, "open", side_effect=FileNotFoundError):
            self.assertIsNone(helper.read_broker_manifest(4321))
        with mock.patch.object(helper, "broker_manifest_path", return_value="/denied"), \
                mock.patch.object(helper.os, "open", side_effect=PermissionError), \
                self.assertRaisesRegex(helper.HelperError, "state is unavailable"):
            helper.read_broker_manifest(4321)

        unsafe = types.SimpleNamespace(st_mode=stat.S_IFREG | 0o666, st_uid=0, st_size=len(raw))
        with self.assertRaisesRegex(helper.HelperError, "state is not trusted"):
            read_with(info=unsafe)
        for invalid in (
            b"not-json",
            json.dumps(dict(value, pid=1)).encode(),
            json.dumps(dict(value, leaseIds=[LEASE_ID, LEASE_ID])).encode(),
            json.dumps(dict(value, uid=True)).encode(),
        ):
            with self.subTest(invalid=invalid), self.assertRaises(helper.HelperError):
                read_with(data=invalid)


class HelperPackageMarkerTest(unittest.TestCase):
    def test_package_shutdown_marker_writes_idempotently_and_reports_bad_existing_marker(self):
        with tempfile.TemporaryDirectory() as directory, \
                mock.patch.object(helper, "STATE_DIRECTORY", directory), \
                mock.patch.object(helper, "PACKAGE_SHUTDOWN_MARKER_PATH", directory + "/shutdown"), \
                mock.patch.object(helper, "ensure_state_directory"), \
                mock.patch.object(helper, "fsync_state_directory"):
            helper.write_package_shutdown_marker()
            self.assertEqual(b"shutdown\n", Path(directory, "shutdown").read_bytes())
            with mock.patch.object(helper, "package_shutdown_in_progress", return_value=True):
                helper.write_package_shutdown_marker()
            with mock.patch.object(helper, "package_shutdown_in_progress", return_value=False), \
                    self.assertRaisesRegex(helper.HelperError, "state is invalid"):
                helper.write_package_shutdown_marker()
            with mock.patch.object(helper, "package_shutdown_in_progress", return_value=True):
                helper.remove_package_shutdown_marker()
            self.assertFalse(Path(directory, "shutdown").exists())

    def test_package_shutdown_marker_removes_partial_write_after_io_failure(self):
        with tempfile.TemporaryDirectory() as directory, \
                mock.patch.object(helper, "STATE_DIRECTORY", directory), \
                mock.patch.object(helper, "PACKAGE_SHUTDOWN_MARKER_PATH", directory + "/shutdown"), \
                mock.patch.object(helper, "ensure_state_directory"), \
                mock.patch.object(helper, "fsync_state_directory"), \
                mock.patch.object(helper, "write_all", side_effect=OSError("short write")), \
                self.assertRaisesRegex(helper.HelperError, "state could not be written"):
            helper.write_package_shutdown_marker()
        self.assertFalse(Path(directory, "shutdown").exists())


class HelperBridgeCleanupTest(unittest.TestCase):
    def test_cleanup_removes_only_routes_and_rules_with_provable_ownership(self):
        routes4 = [{"dst": "198.18.0.0/15", "dev": helper.POLICY_TUN_INTERFACE}]
        routes6 = [{"dst": "2001:db8::/32", "dev": helper.POLICY_TUN_INTERFACE}]
        route_batches = [routes4, routes6, [], []]
        rules = [{"priority": 100, "table": helper.BRIDGE_TABLE_INDEX_BASE}]
        rule_batches = [rules, [], rules, []]
        with mock.patch.object(helper, "bridge_route_table_routes", side_effect=route_batches), \
                mock.patch.object(helper, "bridge_route_delete_arguments", side_effect=lambda route, *_: ["route", "delete", route["dst"]]), \
                mock.patch.object(helper, "bridge_route_table_rules", side_effect=rule_batches), \
                mock.patch.object(helper, "bridge_rule_delete_arguments", return_value=["rule", "delete"]), \
                mock.patch.object(helper, "run_ip") as run_ip:
            helper.cleanup_bridge_route_table(helper.BRIDGE_TABLE_INDEX_BASE)
        self.assertEqual(4, run_ip.call_count)

        with self.assertRaisesRegex(helper.HelperError, "outside its reserved range"):
            helper.cleanup_bridge_route_table(helper.BRIDGE_TABLE_INDEX_BASE + helper.BRIDGE_TABLE_INDEX_COUNT)

    def test_cleanup_refuses_unsafe_routes_and_surfaces_delete_or_inspection_failures(self):
        unsafe = [{"dst": "default", "dev": "eth0"}]
        with mock.patch.object(helper, "bridge_route_table_routes", side_effect=[unsafe, []]), \
                mock.patch.object(helper, "bridge_route_delete_arguments", return_value=None), \
                mock.patch.object(helper, "bridge_route_table_rules", return_value=[]), \
                self.assertRaisesRegex(helper.HelperError, "without provable sing-box ownership"):
            helper.cleanup_bridge_route_table(helper.BRIDGE_TABLE_INDEX_BASE)

        route = {"dst": "198.18.0.0/15", "dev": helper.POLICY_TUN_INTERFACE}
        with mock.patch.object(helper, "bridge_route_table_routes", side_effect=[[route], [], [route], []]), \
                mock.patch.object(helper, "bridge_route_delete_arguments", return_value=["route", "delete"]), \
                mock.patch.object(helper, "bridge_route_table_rules", return_value=[]), \
                mock.patch.object(helper, "run_ip", side_effect=helper.HelperError("ip failed")), \
                self.assertRaisesRegex(helper.HelperError, "could not be removed"):
            helper.cleanup_bridge_route_table(helper.BRIDGE_TABLE_INDEX_BASE)

        with mock.patch.object(helper, "bridge_route_table_routes", side_effect=helper.HelperError("inspect")), \
                mock.patch.object(helper, "bridge_route_table_rules", side_effect=helper.HelperError("rules")), \
                self.assertRaisesRegex(helper.HelperError, "could not be inspected"):
            helper.cleanup_bridge_route_table(helper.BRIDGE_TABLE_INDEX_BASE)


class HelperRelayStreamTest(unittest.TestCase):
    def test_relay_stream_forwards_both_directions_and_stops_on_eof_or_exceptional_fd(self):
        client, upstream = mock.Mock(), mock.Mock()
        closing = threading.Event()
        with mock.patch.object(helper.select, "select", side_effect=[
            ([client], [], []), ([client], [], []), ([upstream], [], []), ([upstream], [], []),
        ]), mock.patch.object(client, "recv", side_effect=[b"client bytes", b""]), \
                mock.patch.object(upstream, "recv", side_effect=[b"upstream bytes", b""]):
            helper.relay_tgwss_socks_stream(client, upstream, closing)
        upstream.sendall.assert_called_once_with(b"client bytes")
        client.sendall.assert_called_once_with(b"upstream bytes")
        upstream.shutdown.assert_called_once_with(socket.SHUT_WR)
        client.shutdown.assert_called_once_with(socket.SHUT_WR)

        with mock.patch.object(helper.select, "select", return_value=([], [], [client])):
            helper.relay_tgwss_socks_stream(client, upstream, closing)


class HelperHevConfigTest(unittest.TestCase):
    def test_create_hev_config_writes_root_generated_file_and_syncs_directory(self):
        request = {
            "interfaceName": "ozero0", "mtu": 1400, "ipv4Address": "198.18.0.1/30",
            "ipv6Address": None, "socksHost": "127.0.0.1", "socksPort": 1080, "udpMode": "tcp",
        }
        with tempfile.TemporaryDirectory() as directory, \
                mock.patch.object(helper, "HEV_CONFIG_DIRECTORY", directory + "/hev"), \
                mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os, "fchown"), \
                mock.patch.object(helper.os, "fsync") as sync:
            path = helper.create_hev_config(LEASE_ID, request, 1000, 1000)
            self.assertEqual(Path(directory, "hev", "hev-" + LEASE_ID + ".yaml"), Path(path))
            self.assertIn("address: '127.0.0.1'", Path(path).read_text(encoding="utf-8"))
        self.assertEqual(2, sync.call_count)

    def test_ensure_hev_config_directory_accepts_existing_directory_and_reports_creation_failure(self):
        with mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os, "mkdir", side_effect=FileExistsError):
            helper.ensure_hev_config_directory()
        with mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os, "mkdir", side_effect=PermissionError), \
                self.assertRaisesRegex(helper.HelperError, "configuration directory is unavailable"):
            helper.ensure_hev_config_directory()


class HelperBrokerManifestWriteTest(unittest.TestCase):
    def test_manifest_write_is_atomic_and_reports_open_or_replace_failures(self):
        with tempfile.TemporaryDirectory() as directory, \
                mock.patch.object(helper, "STATE_DIRECTORY", directory), \
                mock.patch.object(helper, "fsync_state_directory"):
            helper.write_broker_manifest(4321, 1000, 77, [LEASE_ID])
            path = Path(directory, helper.BROKER_MANIFEST_PREFIX + "4321.json")
            self.assertEqual(
                {"version": helper.STATE_VERSION, "pid": 4321, "uid": 1000, "startTicks": 77,
                 "leaseIds": [LEASE_ID]},
                json.loads(path.read_text(encoding="utf-8")),
            )

        with mock.patch.object(helper, "STATE_DIRECTORY", "/run/ozero"), \
                mock.patch.object(helper.os, "open", side_effect=OSError("denied")), \
                self.assertRaisesRegex(helper.HelperError, "session state could not be written"):
            helper.write_broker_manifest(4321, 1000, 77, [])

        with mock.patch.object(helper, "STATE_DIRECTORY", "/run/ozero"), \
                mock.patch.object(helper.os, "open", return_value=42), \
                mock.patch.object(helper, "write_all"), \
                mock.patch.object(helper.os, "fsync"), \
                mock.patch.object(helper.os, "close"), \
                mock.patch.object(helper.os, "replace", side_effect=OSError("rename failed")), \
                mock.patch.object(helper.os, "unlink") as unlink, \
                self.assertRaisesRegex(helper.HelperError, "session state could not be written"):
            helper.write_broker_manifest(4321, 1000, 77, [])
        unlink.assert_called_once()


class HelperAwgSocketRemovalTest(unittest.TestCase):
    def test_remove_awg_socket_checks_trust_and_handles_filesystem_failures(self):
        info = types.SimpleNamespace(st_mode=stat.S_IFSOCK | 0o600, st_uid=0)
        with mock.patch.object(helper, "ensure_awg_uapi_directory", return_value="/run/awg"), \
                mock.patch.object(helper.os, "lstat", return_value=info), \
                mock.patch.object(helper.os, "unlink") as unlink:
            helper.remove_awg_socket("awg0")
        unlink.assert_called_once_with("/run/awg/awg0.sock")

        for failure in (FileNotFoundError(), PermissionError()):
            with self.subTest(failure=type(failure).__name__), \
                    mock.patch.object(helper, "ensure_awg_uapi_directory", return_value="/run/awg"), \
                    mock.patch.object(helper.os, "lstat", side_effect=failure):
                if isinstance(failure, FileNotFoundError):
                    helper.remove_awg_socket("awg0")
                else:
                    with self.assertRaisesRegex(helper.HelperError, "socket is unavailable"):
                        helper.remove_awg_socket("awg0")

        for unsafe in (types.SimpleNamespace(st_mode=stat.S_IFREG | 0o600, st_uid=0),
                       types.SimpleNamespace(st_mode=stat.S_IFSOCK | 0o633, st_uid=0),
                       types.SimpleNamespace(st_mode=stat.S_IFSOCK | 0o600, st_uid=1000)):
            with self.subTest(unsafe=unsafe), \
                    mock.patch.object(helper, "ensure_awg_uapi_directory", return_value="/run/awg"), \
                    mock.patch.object(helper.os, "lstat", return_value=unsafe), \
                    self.assertRaisesRegex(helper.HelperError, "socket is not trusted"):
                helper.remove_awg_socket("awg0")

        with mock.patch.object(helper, "ensure_awg_uapi_directory", return_value="/run/awg"), \
                mock.patch.object(helper.os, "lstat", return_value=info), \
                mock.patch.object(helper.os, "unlink", side_effect=OSError("denied")), \
                self.assertRaisesRegex(helper.HelperError, "socket could not be removed"):
            helper.remove_awg_socket("awg0")


if __name__ == "__main__":
    unittest.main()
