import importlib.machinery
import importlib.util
import io
import threading
import unittest
from io import StringIO
from pathlib import Path
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_start_cleanup", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class StartedProcess:
    pid = 12345

    def __init__(self):
        self.returncode = None
        self.terminated = False
        self.stderr = io.BytesIO()

    def poll(self):
        return self.returncode

    def terminate(self):
        self.terminated = True
        self.returncode = -15

    def wait(self, timeout=None):
        if self.returncode is None:
            raise helper.subprocess.TimeoutExpired("fake-runtime", timeout)
        return self.returncode


class LinuxHelperStartCleanupTest(unittest.TestCase):
    def test_session_hev_start_stops_owned_child_after_lease_disappears_and_retry_succeeds(self):
        class Child(StartedProcess):
            def __init__(self, pid):
                super().__init__()
                self.pid = pid

        failed_child = Child(12345)
        retry_child = Child(12346)
        wait_results = iter([helper.HelperError("The tunnel lease disappeared before becoming ready"), "READY"])

        def wait_ready(*_args):
            result = next(wait_results)
            if isinstance(result, BaseException):
                raise result
            return result

        with mock.patch.object(helper, "STOP_REQUESTED", False), \
             mock.patch.object(helper, "validate_installation"), \
             mock.patch.object(helper, "validate_hev_binary"), \
             mock.patch.object(helper, "create_hev_lease", side_effect=[(failed_child, 987), (retry_child, 988)]), \
             mock.patch.object(helper, "wait_for_managed_process_ready", side_effect=wait_ready), \
             mock.patch.object(helper, "lease_lock"), \
             mock.patch.object(helper, "lease_files", return_value=[]), \
             mock.patch.object(helper, "read_state", return_value=None), \
             mock.patch.object(helper, "remove_hev_config"), \
             mock.patch.object(helper, "proc_start_ticks", return_value=987):
            request = {
                "mode": "hev",
                "interfaceName": "ozero-test0",
                "runtimeSha256": "a" * 64,
            }
            with self.assertRaisesRegex(helper.HelperError, "lease disappeared before becoming ready"):
                helper.start_session_lease(
                    "12345678-1234-4234-8234-123456789abc",
                    1000,
                    1000,
                    request,
                    threading.Event(),
                    lambda _code: None,
                )
            self.assertTrue(failed_child.terminated)
            self.assertNotIn("12345678-1234-4234-8234-123456789abc", helper.FAILED_START_CLEANUPS)

            lease = helper.start_session_lease(
                "12345678-1234-4234-8234-123456789abc",
                1000,
                1000,
                request,
                threading.Event(),
                lambda _code: None,
            )

        self.assertEqual({"ready": "READY"}, lease.result)
        self.assertFalse(retry_child.terminated)

    def test_session_cleanup_never_removes_replaced_same_user_lease(self):
        class Child(StartedProcess):
            pid = 12345

        process = Child()
        lease_id = "12345678-1234-4234-8234-123456789abc"
        state = {"uid": 1000, "mode": "hev", "pid": 99999, "startTicks": 55, "phase": "active"}
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
             mock.patch.object(helper, "validate_installation"), \
             mock.patch.object(helper, "validate_bydpi_binary"), \
             mock.patch.object(helper, "create_bydpi_lease", return_value=(process, 987)), \
             mock.patch.object(helper, "wait_for_managed_process_ready", side_effect=helper.HelperError("ready failed")), \
             mock.patch.object(helper, "lease_lock"), \
             mock.patch.object(helper, "lease_files", return_value=[]), \
             mock.patch.object(helper, "read_state", return_value=state), \
             mock.patch.object(helper, "proc_start_ticks", return_value=987), \
             mock.patch.object(helper, "remove_state") as remove_state:
            with self.assertRaisesRegex(helper.HelperError, "ready failed"):
                helper.start_session_lease(
                    lease_id,
                    1000,
                    1000,
                    {"mode": "byedpi", "listenPort": 1080},
                    threading.Event(),
                    lambda _code: None,
                )

            self.assertTrue(process.terminated)
            with self.assertRaisesRegex(helper.HelperError, "identity changed"):
                helper.stop_session_lease(lease_id, 1000, None)

        self.assertEqual({"uid": 1000, "mode": "hev", "pid": 99999, "startTicks": 55, "phase": "active"}, state)
        remove_state.assert_not_called()

    def test_byedpi_child_is_stopped_when_its_lease_record_disappears(self):
        process = StartedProcess()
        output = StringIO()
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
             mock.patch.object(helper.sys, "stdout", output), \
             mock.patch.object(helper.sys.stdin, "fileno", return_value=0), \
             mock.patch.object(helper.select, "select", return_value=([], [], [])), \
             mock.patch.object(helper, "verify_bydpi_process_privileges", return_value=True), \
             mock.patch.object(helper, "lease_lock"), \
             mock.patch.object(helper, "read_state", return_value=None), \
             mock.patch.object(helper, "proc_start_ticks", return_value=987), \
             mock.patch.object(
                 helper,
                 "terminate_started_process",
                 wraps=helper.terminate_started_process,
             ) as terminate:
            result = helper.supervise_bydpi(
                "12345678-1234-4234-8234-123456789abc", 1000, 1000, process, 987,
            )

        self.assertNotEqual(result, 0)
        self.assertNotIn("READY", output.getvalue())
        self.assertTrue(process.terminated)
        terminate.assert_called_once_with(process)

    def test_hev_child_is_stopped_when_its_lease_record_disappears(self):
        process = StartedProcess()
        output = StringIO()
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
             mock.patch.object(helper.sys, "stdout", output), \
             mock.patch.object(helper.sys.stdin, "fileno", return_value=0), \
             mock.patch.object(helper.select, "select", return_value=([], [], [])), \
             mock.patch.object(helper, "verify_hev_process_privileges", return_value=True), \
             mock.patch.object(helper, "active_interface", return_value=True), \
             mock.patch.object(helper, "lease_lock"), \
             mock.patch.object(helper, "read_state", return_value=None), \
             mock.patch.object(helper, "proc_start_ticks", return_value=987), \
             mock.patch.object(
                 helper,
                 "terminate_started_process",
                 wraps=helper.terminate_started_process,
             ) as terminate, \
             mock.patch.object(helper, "remove_hev_config") as remove_config:
            result = helper.supervise_hev(
                "12345678-1234-4234-8234-123456789abc", 1000, 1000, process, 987, "ozero-hev123",
            )

        self.assertNotEqual(result, 0)
        self.assertNotIn("READY", output.getvalue())
        self.assertTrue(process.terminated)
        terminate.assert_called_once_with(process)
        remove_config.assert_called_once_with("12345678-1234-4234-8234-123456789abc", 1000)

    def test_missing_record_does_not_signal_a_reused_process_identity(self):
        process = StartedProcess()
        with mock.patch.object(helper, "read_state", return_value=None), \
             mock.patch.object(helper, "proc_start_ticks", return_value=988), \
             mock.patch.object(helper, "terminate_started_process") as terminate, \
             mock.patch.object(helper, "remove_hev_config") as remove_config:
            with self.assertRaisesRegex(helper.HelperError, "identity changed"):
                helper.stop_lease(
                    "12345678-1234-4234-8234-123456789abc", 1000, process, "hev", 987,
                )

        self.assertFalse(process.terminated)
        terminate.assert_not_called()
        remove_config.assert_not_called()

    def test_foreign_lease_record_is_unchanged_while_owned_child_is_stopped(self):
        process = StartedProcess()
        state = {
            "uuid": "12345678-1234-4234-8234-123456789abc",
            "uid": 1001,
            "mode": "hev",
            "pid": process.pid,
            "startTicks": 987,
        }
        with mock.patch.object(helper, "read_state", return_value=state), \
             mock.patch.object(helper, "proc_start_ticks", return_value=987), \
             mock.patch.object(
                 helper,
                 "terminate_started_process",
                 wraps=helper.terminate_started_process,
             ) as terminate, \
             mock.patch.object(helper, "terminate_owned_process") as terminate_owned, \
             mock.patch.object(helper, "write_state") as write_state, \
             mock.patch.object(helper, "remove_state") as remove_state, \
             mock.patch.object(helper, "remove_hev_config") as remove_config:
            with self.assertRaisesRegex(helper.HelperError, "another user"):
                helper.stop_lease(
                    "12345678-1234-4234-8234-123456789abc", 1000, process, "hev", 987,
                )

        self.assertTrue(process.terminated)
        self.assertEqual(state["uid"], 1001)
        terminate.assert_called_once_with(process)
        terminate_owned.assert_not_called()
        write_state.assert_not_called()
        remove_state.assert_not_called()
        remove_config.assert_not_called()

    def test_same_user_record_with_another_process_identity_is_not_modified(self):
        process = StartedProcess()
        state = {
            "uuid": "12345678-1234-4234-8234-123456789abc",
            "uid": 1000,
            "mode": "hev",
            "pid": 54321,
            "startTicks": 654,
            "phase": "active",
        }
        with mock.patch.object(helper, "read_state", return_value=state), \
             mock.patch.object(helper, "proc_start_ticks", return_value=987), \
             mock.patch.object(
                 helper,
                 "terminate_started_process",
                 wraps=helper.terminate_started_process,
             ) as terminate, \
             mock.patch.object(helper, "terminate_owned_process") as terminate_owned, \
             mock.patch.object(helper, "write_state") as write_state, \
             mock.patch.object(helper, "remove_state") as remove_state, \
             mock.patch.object(helper, "remove_hev_config") as remove_config:
            with self.assertRaisesRegex(helper.HelperError, "identity changed"):
                helper.stop_lease(
                    "12345678-1234-4234-8234-123456789abc", 1000, process, "hev", 987,
                )

        self.assertTrue(process.terminated)
        self.assertEqual(state["pid"], 54321)
        self.assertEqual(state["startTicks"], 654)
        terminate.assert_called_once_with(process)
        terminate_owned.assert_not_called()
        write_state.assert_not_called()
        remove_state.assert_not_called()
        remove_config.assert_not_called()

    def test_missing_record_cleanup_fails_if_its_child_does_not_stop(self):
        process = StartedProcess()
        with mock.patch.object(helper, "read_state", return_value=None), \
             mock.patch.object(helper, "proc_start_ticks", return_value=987), \
             mock.patch.object(helper, "terminate_started_process"), \
             mock.patch.object(helper, "remove_hev_config") as remove_config:
            with self.assertRaisesRegex(helper.HelperError, "process did not stop"):
                helper.stop_lease(
                    "12345678-1234-4234-8234-123456789abc", 1000, process, "hev", 987,
                )

        remove_config.assert_not_called()

    def test_child_exit_during_identity_check_is_a_clean_stop_race(self):
        process = StartedProcess()
        with mock.patch.object(helper, "read_state", return_value=None), \
             mock.patch.object(helper, "proc_start_ticks", side_effect=lambda _pid: setattr(process, "returncode", 0)), \
             mock.patch.object(helper, "terminate_started_process") as terminate, \
             mock.patch.object(helper, "remove_hev_config") as remove_config:
            helper.stop_lease(
                "12345678-1234-4234-8234-123456789abc", 1000, process, "hev", 987,
            )

        self.assertEqual(process.returncode, 0)
        terminate.assert_not_called()
        remove_config.assert_called_once_with("12345678-1234-4234-8234-123456789abc", 1000)

    def test_cleanup_error_preserves_the_original_readiness_failure(self):
        process = StartedProcess()
        output = StringIO()
        process.terminate = mock.Mock(side_effect=OSError("synthetic termination failure"))
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
             mock.patch.object(helper.sys, "stdout", output), \
             mock.patch.object(helper.sys.stdin, "fileno", return_value=0), \
             mock.patch.object(helper.select, "select", return_value=([], [], [])), \
             mock.patch.object(
                 helper,
                 "verify_bydpi_process_privileges",
                 side_effect=helper.HelperError("primary readiness failure"),
             ), \
             mock.patch.object(helper, "lease_lock"), \
             mock.patch.object(helper, "read_state", return_value=None), \
             mock.patch.object(helper, "proc_start_ticks", return_value=987), \
             mock.patch.object(helper, "remove_hev_config") as remove_config:
            with self.assertRaisesRegex(
                helper.HelperError,
                "primary readiness failure.*cleanup.*process did not stop",
            ):
                helper.supervise_bydpi(
                    "12345678-1234-4234-8234-123456789abc", 1000, 1000, process, 987,
                )

        self.assertIsNone(process.poll())
        self.assertNotIn("READY", output.getvalue())
        remove_config.assert_not_called()

    def test_hev_cleanup_error_preserves_the_original_readiness_failure(self):
        process = StartedProcess()
        output = StringIO()
        process.terminate = mock.Mock(side_effect=OSError("synthetic termination failure"))
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
             mock.patch.object(helper.sys, "stdout", output), \
             mock.patch.object(helper.sys.stdin, "fileno", return_value=0), \
             mock.patch.object(helper.select, "select", return_value=([], [], [])), \
             mock.patch.object(
                 helper,
                 "verify_hev_process_privileges",
                 side_effect=helper.HelperError("primary HEV readiness failure"),
             ), \
             mock.patch.object(helper, "lease_lock"), \
             mock.patch.object(helper, "read_state", return_value=None), \
             mock.patch.object(helper, "proc_start_ticks", return_value=987), \
             mock.patch.object(helper, "remove_hev_config") as remove_config:
            with self.assertRaisesRegex(
                helper.HelperError,
                "primary HEV readiness failure.*cleanup.*process did not stop",
            ):
                helper.supervise_hev(
                    "12345678-1234-4234-8234-123456789abc",
                    1000,
                    1000,
                    process,
                    987,
                    "ozero-hev123",
                )

        self.assertIsNone(process.poll())
        self.assertNotIn("READY", output.getvalue())
        remove_config.assert_not_called()

    def test_hev_can_be_started_again_after_missing_lease_cleanup(self):
        lease_id = "12345678-1234-4234-8234-123456789abc"
        first_process = StartedProcess()
        second_process = StartedProcess()
        record_exists = False
        config_exists = False
        state = {
            "version": helper.STATE_VERSION,
            "uuid": lease_id,
            "uid": 1000,
            "mode": "hev",
            "phase": "starting",
            "interfaceName": "ozero-hev123",
            "configName": "hev-" + lease_id + ".yaml",
            "pid": first_process.pid,
            "startTicks": 987,
        }

        def fake_lexists(path):
            if path == helper.state_path(lease_id):
                return record_exists
            if path == "/sys/class/net/ozero-hev123":
                return False
            return False

        def fake_read_state(_lease_id):
            return dict(state) if record_exists else None

        def fake_write_state(_state, create=False):
            nonlocal record_exists
            record_exists = True

        def fake_create_config(config_lease_id, request, uid, gid):
            nonlocal config_exists
            self.assertEqual(lease_id, config_lease_id)
            self.assertEqual("ozero-hev123", request["interfaceName"])
            self.assertEqual((1000, 1000), (uid, gid))
            if config_exists:
                raise helper.HelperError("stale HEV config blocks reconnect")
            config_exists = True
            return "/tmp/fake-hev-config"

        def fake_remove_config(_lease_id, _uid):
            nonlocal config_exists
            config_exists = False

        with mock.patch.object(helper, "STOP_REQUESTED", False), \
             mock.patch.object(helper.os.path, "lexists", side_effect=fake_lexists), \
             mock.patch.object(helper, "validate_tun_device_access"), \
             mock.patch.object(helper, "lease_files", return_value=[]), \
             mock.patch.object(helper, "create_hev_config", side_effect=fake_create_config), \
             mock.patch.object(helper, "remove_hev_config", side_effect=fake_remove_config), \
             mock.patch.object(helper, "write_state", side_effect=fake_write_state) as write_state, \
             mock.patch.object(helper, "read_state", side_effect=fake_read_state), \
             mock.patch.object(helper, "proc_start_ticks", return_value=987), \
             mock.patch.object(helper, "terminate_started_process", wraps=helper.terminate_started_process), \
             mock.patch.object(helper.subprocess, "Popen", side_effect=[first_process, second_process]):
            helper.create_hev_lease(
                lease_id, 1000, 1000, {"interfaceName": "ozero-hev123"},
            )
            record_exists = False
            helper.stop_lease(lease_id, 1000, first_process, "hev", 987)
            self.assertFalse(config_exists)

            second, start_ticks = helper.create_hev_lease(
                lease_id, 1000, 1000, {"interfaceName": "ozero-hev123"},
            )

        self.assertIs(second, second_process)
        self.assertEqual(start_ticks, 987)
        self.assertTrue(config_exists)
        self.assertEqual(write_state.call_count, 4)


if __name__ == "__main__":
    unittest.main()
