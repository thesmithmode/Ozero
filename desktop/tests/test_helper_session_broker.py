import importlib.machinery
import importlib.util
import contextlib
import io
import json
import os
import shutil
import stat
import subprocess
import sys
import tempfile
import types
from pathlib import Path
import threading
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_session", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


LEASE_A = "12345678-1234-4234-8234-123456789abc"
LEASE_B = "12345678-1234-4234-8234-123456789abd"
REQUEST_A = "22345678-1234-4234-8234-123456789abc"
REQUEST_B = "22345678-1234-4234-8234-123456789abd"
REQUEST_C = "22345678-1234-4234-8234-123456789abe"


def frame(request_id, operation, lease_id, payload):
    return json.dumps({
        "requestId": request_id,
        "operation": operation,
        "leaseId": lease_id,
        "payload": payload,
    }) + "\n"


def read_frames(output):
    return [json.loads(line) for line in output.getvalue().splitlines()]


class ResponseOutput(io.StringIO):
    def __init__(self):
        super().__init__()
        self._response_lock = threading.Lock()
        self._responses = {}

    def write(self, text):
        written = super().write(text)
        for line in text.splitlines():
            try:
                frame_value = json.loads(line)
            except json.JSONDecodeError:
                continue
            request_id = frame_value.get("requestId")
            if request_id is not None:
                with self._response_lock:
                    self._responses.setdefault(request_id, threading.Event()).set()
        return written

    def wait_for(self, request_id, timeout=1):
        with self._response_lock:
            event = self._responses.setdefault(request_id, threading.Event())
        return event.wait(timeout)


class SessionBrokerFixture(unittest.TestCase):
    def setUp(self):
        patch = mock.patch.object(helper, "broker_admission_lock", side_effect=contextlib.nullcontext)
        patch.start()
        self.addCleanup(patch.stop)

    def run_broker(self, input_fd, output, start_handler, stop_handler, error_output=None, start_validator=None):
        broker = helper.SessionBroker(
            uid=1000,
            gid=1000,
            input_fd=input_fd,
            output=output,
            error_output=error_output if error_output is not None else io.StringIO(),
            start_handler=start_handler,
            stop_handler=stop_handler,
            start_validator=start_validator or (lambda payload, _uid: payload),
            persistent_recovery=False,
        )
        return broker.run()

    def run_until_reply(self, operation, payload, start_handler, stop_handler):
        # EOF is a request to clean up the session, not a flush for asynchronous replies.
        read_fd, write_fd = os.pipe()
        output = ResponseOutput()
        errors = io.StringIO()
        results = []
        broker = helper.SessionBroker(
            1000, 1000, read_fd, output, error_output=errors,
            start_handler=start_handler, stop_handler=stop_handler,
            start_validator=lambda value, _uid: value, persistent_recovery=False,
        )
        thread = threading.Thread(target=lambda: results.append(broker.run()), daemon=True)
        thread.start()
        try:
            os.write(write_fd, frame(REQUEST_A, operation, LEASE_A, payload).encode())
            self.assertTrue(output.wait_for(REQUEST_A, timeout=3), errors.getvalue())
        finally:
            os.close(write_fd)
            thread.join(3)
            os.close(read_fd)
        self.assertFalse(thread.is_alive())
        self.assertEqual([0], results, errors.getvalue())
        response = next(item for item in read_frames(output) if item.get("requestId") == REQUEST_A)
        return broker, response, errors.getvalue()

    @staticmethod
    def pipe_for(data):
        read_fd, write_fd = os.pipe()
        os.write(write_fd, data.encode("utf-8"))
        os.close(write_fd)
        return read_fd


class HelperBrokerPackageMaintenanceTest(SessionBrokerFixture):
    def test_package_shutdown_stops_brokers_before_recovering_orphaned_leases(self):
        manifests = [
            {"pid": 4321, "uid": 1000, "startTicks": 77, "leaseIds": [LEASE_A]},
            {"pid": 4322, "uid": 1001, "startTicks": 88, "leaseIds": [LEASE_B]},
        ]
        events = []

        def send_signal(pid, start_ticks):
            events.append(("signal", pid, start_ticks))
            return pid

        def wait_for_exit(pidfd, _timeout):
            events.append(("wait", pidfd))
            return True

        with mock.patch.object(helper, "ensure_state_directory"), \
             mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
             mock.patch.object(helper, "write_package_shutdown_marker") as write_marker, \
             mock.patch.object(helper, "read_broker_manifests", return_value=manifests), \
             mock.patch.object(helper, "send_broker_sigterm", side_effect=send_signal), \
             mock.patch.object(helper, "wait_for_broker_exit", side_effect=wait_for_exit), \
             mock.patch.object(helper, "close_process_handle", side_effect=lambda pidfd: events.append(("close", pidfd))), \
             mock.patch.object(helper, "recover_orphaned_broker_manifests", side_effect=lambda: events.append(("recover-brokers",))), \
             mock.patch.object(helper, "recover_remaining_lease_state", side_effect=lambda: events.append(("recover-leases",))):
            helper.shutdown_package_sessions()

        write_marker.assert_called_once_with()
        self.assertEqual(
            [
                ("signal", 4321, 77),
                ("signal", 4322, 88),
                ("wait", 4321),
                ("wait", 4322),
                ("recover-brokers",),
                ("recover-leases",),
                ("close", 4321),
                ("close", 4322),
            ],
            events,
        )

    def test_package_shutdown_keeps_marker_and_aborts_when_broker_does_not_exit(self):
        with mock.patch.object(helper, "ensure_state_directory"), \
             mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
             mock.patch.object(helper, "write_package_shutdown_marker") as write_marker, \
             mock.patch.object(
                 helper,
                 "read_broker_manifests",
                 return_value=[{"pid": 4321, "uid": 1000, "startTicks": 77, "leaseIds": [LEASE_A]}],
             ), \
             mock.patch.object(helper, "send_broker_sigterm", return_value=23), \
             mock.patch.object(helper, "wait_for_broker_exit", return_value=False), \
             mock.patch.object(helper, "close_process_handle") as close_handle, \
             mock.patch.object(helper, "recover_orphaned_broker_manifests") as recover:
            with self.assertRaises(helper.HelperError):
                helper.shutdown_package_sessions()

        write_marker.assert_called_once_with()
        close_handle.assert_called_once_with(23)
        recover.assert_not_called()

    def test_session_broker_refuses_to_start_while_package_shutdown_is_active(self):
        read_fd, write_fd = os.pipe()
        os.close(write_fd)
        broker = helper.SessionBroker(1000, 1000, read_fd, io.StringIO())
        try:
            with mock.patch.object(helper, "recover_orphaned_broker_manifests"), \
                 mock.patch.object(helper, "package_shutdown_in_progress", return_value=True), \
                 mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()):
                with self.assertRaises(helper.HelperError):
                    broker.run()
        finally:
            os.close(read_fd)

    def test_resume_clears_shutdown_marker_only_after_recovery(self):
        events = []
        with mock.patch.object(helper, "package_shutdown_in_progress", return_value=True), \
             mock.patch.object(helper, "recover_orphaned_broker_manifests", side_effect=lambda: events.append("brokers")), \
             mock.patch.object(helper, "recover_remaining_lease_state", side_effect=lambda: events.append("leases")), \
             mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
             mock.patch.object(helper, "read_broker_manifests", return_value=[]), \
             mock.patch.object(helper, "remove_package_shutdown_marker", side_effect=lambda: events.append("resume")):
            helper.resume_package_sessions()

        self.assertEqual(["brokers", "leases", "resume"], events)

    def test_resume_leaves_marker_when_a_broker_is_still_alive(self):
        with mock.patch.object(helper, "package_shutdown_in_progress", return_value=True), \
             mock.patch.object(
                 helper,
                 "read_broker_manifests",
                 return_value=[{"pid": 4321, "uid": 1000, "startTicks": 77, "leaseIds": [LEASE_A]}],
             ), \
             mock.patch.object(helper, "proc_start_ticks", return_value=77), \
             mock.patch.object(helper, "recover_orphaned_broker_manifests") as recover, \
             mock.patch.object(helper, "remove_package_shutdown_marker") as remove_marker:
            with self.assertRaises(helper.HelperError):
                helper.resume_package_sessions()

        recover.assert_not_called()
        remove_marker.assert_not_called()

    def test_package_shutdown_marker_uses_trusted_atomic_file(self):
        directory = tempfile.mkdtemp(prefix="ozero-package-shutdown-")
        old_directory = helper.STATE_DIRECTORY
        old_marker = helper.PACKAGE_SHUTDOWN_MARKER_PATH
        helper.STATE_DIRECTORY = directory
        helper.PACKAGE_SHUTDOWN_MARKER_PATH = os.path.join(directory, "package-shutdown")
        stat_result = types.SimpleNamespace(
            st_mode=stat.S_IFREG | 0o600,
            st_uid=0,
            st_nlink=1,
            st_size=len(b"shutdown\n"),
        )
        try:
            with mock.patch.object(helper, "ensure_state_directory"), \
                 mock.patch.object(helper, "fsync_state_directory"), \
                 mock.patch.object(helper.os, "fstat", return_value=stat_result):
                helper.write_package_shutdown_marker()
                self.assertTrue(helper.package_shutdown_in_progress())
                helper.remove_package_shutdown_marker()
                self.assertFalse(helper.package_shutdown_in_progress())
            self.assertFalse(os.path.exists(helper.PACKAGE_SHUTDOWN_MARKER_PATH))
        finally:
            helper.STATE_DIRECTORY = old_directory
            helper.PACKAGE_SHUTDOWN_MARKER_PATH = old_marker
            shutil.rmtree(directory)

    def test_package_shutdown_marker_rejects_unexpected_content(self):
        directory = tempfile.mkdtemp(prefix="ozero-package-shutdown-invalid-")
        old_marker = helper.PACKAGE_SHUTDOWN_MARKER_PATH
        marker = os.path.join(directory, "package-shutdown")
        helper.PACKAGE_SHUTDOWN_MARKER_PATH = marker
        Path(marker).write_bytes(b"not-safe\n")
        stat_result = types.SimpleNamespace(
            st_mode=stat.S_IFREG | 0o600,
            st_uid=0,
            st_nlink=1,
            st_size=len(b"not-safe\n"),
        )
        try:
            with mock.patch.object(helper.os, "fstat", return_value=stat_result):
                with self.assertRaises(helper.HelperError):
                    helper.package_shutdown_in_progress()
        finally:
            helper.PACKAGE_SHUTDOWN_MARKER_PATH = old_marker
            shutil.rmtree(directory)

    def test_pidfd_shutdown_targets_only_the_manifested_process(self):
        process = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(30)"])
        descriptor = None
        try:
            start_ticks = helper.proc_start_ticks(process.pid)
            self.assertIsNotNone(start_ticks)
            descriptor = helper.send_broker_sigterm(process.pid, start_ticks)
            self.assertIsNotNone(descriptor)
            self.assertTrue(helper.wait_for_broker_exit(descriptor, 5))
            process.wait(timeout=5)
        finally:
            if descriptor is not None:
                helper.close_process_handle(descriptor)
            if process.poll() is None:
                process.kill()
                process.wait(timeout=5)

    def test_pidfd_shutdown_ignores_a_pid_with_changed_start_ticks(self):
        with mock.patch.object(helper, "proc_start_ticks", return_value=78), \
             mock.patch.object(helper.os, "pidfd_open") as open_pidfd:
            self.assertIsNone(helper.send_broker_sigterm(4321, 77))

        open_pidfd.assert_not_called()

    def test_main_rejects_package_maintenance_commands_for_unprivileged_callers(self):
        errors = io.StringIO()
        with mock.patch.object(helper.os, "geteuid", return_value=1000), \
             mock.patch.object(helper.sys, "stderr", errors):
            result = helper.main(["ozero-net-helper", "shutdown"])

        self.assertEqual(1, result)
        self.assertIn("could not be started", errors.getvalue().lower())


class HelperBrokerStartupRecoveryTest(SessionBrokerFixture):
    def test_structured_failure_codes_only_include_whitelisted_parameters(self):
        self.assertEqual(
            ("ROUTE_CONFLICT", {}),
            helper.SessionBroker._safe_error_payload(helper.SessionBroker.ROUTE_CONFLICT_MESSAGE),
        )
        self.assertEqual(
            ("ROUTE_CONFLICT", {"interface": "karing0"}),
            helper.SessionBroker._safe_error_payload(
                "A conflicting VPN route policy is active",
                helper.RouteConflictError("route conflict", interface_name="karing0"),
            ),
        )
        self.assertEqual(
            (
                "ROUTE_CONFLICT",
                {"interface": "wg0", "owner": "wireguard", "handoverManager": "systemd-wg-quick"},
            ),
            helper.SessionBroker._safe_error_payload(
                "A conflicting VPN route policy is active",
                helper.RouteConflictError(
                    "route conflict",
                    interface_name="wg0",
                    owner_name="wireguard",
                    handover_manager="systemd-wg-quick",
                ),
            ),
        )
        self.assertEqual(
            (
                "ROUTE_CONFLICT",
                {"interface": "awg0", "owner": "amneziawg", "handoverManager": "systemd-awg-quick"},
            ),
            helper.SessionBroker._safe_error_payload(
                "A conflicting VPN route policy is active",
                helper.RouteConflictError(
                    "route conflict",
                    interface_name="awg0",
                    owner_name="amneziawg",
                    handover_manager="systemd-awg-quick",
                ),
            ),
        )
        self.assertEqual(
            ("ROUTE_CONFLICT", {}),
            helper.SessionBroker._safe_error_payload(
                "A conflicting VPN route policy is active",
                helper.RouteConflictError("route conflict", interface_name="unsafe name"),
            ),
        )
        self.assertEqual(
            ("DEPENDENCY_MISSING", {"dependency": "network-manager"}),
            helper.SessionBroker._safe_error_payload("nmcli is unavailable"),
        )
        self.assertEqual(
            ("DEPENDENCY_MISSING", {"dependency": "iproute2"}),
            helper.SessionBroker._safe_error_payload("iproute2 is unavailable"),
        )
        self.assertEqual(
            ("TUN_UNAVAILABLE", {}),
            helper.SessionBroker._safe_error_payload(
                "private path /tmp/tun-device", helper.TunUnavailableError("private path /tmp/tun-device")
            ),
        )
        self.assertEqual(
            ("TOOL_UNSUPPORTED", {"tool": "iproute2"}),
            helper.SessionBroker._safe_error_payload(
                "private command detail", helper.UnsupportedHelperToolError("private command detail")
            ),
        )
        self.assertEqual(
            ("WORKER_START_FAILED", {}),
            helper.SessionBroker._safe_error_payload(
                "private failure", helper.WorkerStartupError("private failure")
            ),
        )
        self.assertEqual(("HELPER_FAILED", {}), helper.SessionBroker._safe_error_payload("sensitive detail"))

    def test_iproute2_unsupported_operation_is_typed_without_forwarding_tool_output(self):
        result = types.SimpleNamespace(
            stdout=b"",
            stderr=b'Object "sample" is unknown, try "ip help".\n',
            returncode=255,
        )
        with mock.patch.object(helper.subprocess, "run", return_value=result):
            with self.assertRaises(helper.UnsupportedHelperToolError) as raised:
                helper.run_ip(["sample"])

        self.assertEqual(
            "The installed iproute2 does not support a required operation",
            str(raised.exception),
        )

    def test_missing_iproute2_is_reported_as_an_allowlisted_dependency(self):
        with mock.patch.object(helper.subprocess, "run", side_effect=FileNotFoundError):
            with self.assertRaises(helper.MissingHelperDependency) as raised:
                helper.run_ip(["route", "show"])

        self.assertEqual("iproute2 is unavailable", str(raised.exception))

    def test_worker_thread_start_failure_is_typed_and_unregistered(self):
        broker = helper.SessionBroker(1000, 1000, 0, io.StringIO(), persistent_recovery=False)
        with mock.patch.object(helper.threading.Thread, "start", side_effect=RuntimeError("private command detail")):
            with self.assertRaises(helper.WorkerStartupError) as raised:
                broker._track_worker(lambda: None, "ozero-helper-session-start")

        self.assertEqual("The network helper could not start an operation worker", str(raised.exception))
        self.assertEqual(set(), broker._workers)

    def test_dead_broker_manifest_recovery_stops_leases_in_reverse_order(self):
        state_directory = tempfile.mkdtemp(prefix="ozero-broker-recovery-")
        old_directory = helper.STATE_DIRECTORY
        helper.STATE_DIRECTORY = state_directory
        try:
            helper.write_broker_manifest(4321, 1000, 77, [LEASE_A, LEASE_B])
            stat_result = types.SimpleNamespace(
                st_mode=stat.S_IFREG | 0o600,
                st_uid=0,
                st_size=256,
            )
            stopped = []
            with mock.patch.object(helper, "ensure_state_directory"), \
                 mock.patch.object(helper, "fsync_state_directory"), \
                 mock.patch.object(helper.os, "fstat", return_value=stat_result), \
                 mock.patch.object(helper, "proc_start_ticks", return_value=None), \
                 mock.patch.object(helper, "stop_owned_lease", side_effect=lambda lease_id, _uid: stopped.append(lease_id)):
                helper.recover_orphaned_broker_manifests()
            self.assertEqual([LEASE_B, LEASE_A], stopped)
            self.assertFalse(os.path.exists(helper.broker_manifest_path(4321)))
        finally:
            helper.STATE_DIRECTORY = old_directory
            shutil.rmtree(state_directory)

    def test_clean_session_removes_its_persistent_manifest(self):
        state_directory = tempfile.mkdtemp(prefix="ozero-broker-cleanup-")
        old_directory = helper.STATE_DIRECTORY
        helper.STATE_DIRECTORY = state_directory
        read_fd, write_fd = os.pipe()
        os.close(write_fd)
        try:
            broker = helper.SessionBroker(1000, 1000, read_fd, io.StringIO())
            with mock.patch.object(helper, "recover_orphaned_broker_manifests"), \
                 mock.patch.object(helper, "proc_start_ticks", return_value=77), \
                 mock.patch.object(helper, "package_shutdown_in_progress", return_value=False), \
                 mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()):
                self.assertEqual(0, broker.run())
            self.assertFalse(os.path.exists(helper.broker_manifest_path(os.getpid())))
        finally:
            os.close(read_fd)
            helper.STATE_DIRECTORY = old_directory
            shutil.rmtree(state_directory)

    def test_helper_reports_polkit_authorization_before_readiness_work(self):
        output = io.StringIO()

        def run_broker(broker):
            broker.output.write(json.dumps({"event": "ready", "version": 1, "uid": broker.uid}) + "\n")
            return 0

        with mock.patch.object(helper.sys, "stdout", output), \
             mock.patch.object(helper.sys.stdin, "fileno", return_value=7), \
             mock.patch.object(helper, "validate_caller_identity", return_value=(1000, 1000)), \
             mock.patch.object(helper, "install_user_authorization"), \
             mock.patch.object(helper, "validate_installation") as validate_installation, \
             mock.patch.object(helper.SessionBroker, "run", run_broker):
            result = helper.main(["ozero-net-helper", "session"])

        self.assertEqual(0, result)
        frames = [json.loads(line) for line in output.getvalue().splitlines()]
        self.assertEqual(
            [
                {"event": "authorized", "version": 1, "uid": 1000},
                {"event": "ready", "version": 1, "uid": 1000},
            ],
            frames,
        )
        validate_installation.assert_called_once_with()

    def test_failed_hev_start_stops_its_child_after_lease_record_disappears_and_allows_retry(self):
        class FakeChild:
            def __init__(self, pid):
                self.pid = pid
                self.exit_code = None
                self.terminate_calls = 0

            def poll(self):
                return self.exit_code

            def terminate(self):
                self.terminate_calls += 1
                self.exit_code = 0

            def wait(self, timeout=None):
                self.exit_code = 0
                return 0

        failed_child = FakeChild(43210)
        retry_child = FakeChild(43211)
        failures = iter([helper.HelperError("lease disappeared"), None])

        def wait_ready(*_args):
            failure = next(failures)
            if failure is not None:
                raise failure
            return "READY"

        with (
            mock.patch.object(helper, "validate_installation"),
            mock.patch.object(helper, "validate_hev_binary"),
            mock.patch.object(
                helper,
                "create_hev_lease",
                side_effect=[(failed_child, 111), (retry_child, 112)],
            ),
            mock.patch.object(helper, "wait_for_managed_process_ready", side_effect=wait_ready),
            mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()),
            mock.patch.object(helper, "lease_files", return_value=[]),
            mock.patch.object(helper, "read_state", return_value=None),
            mock.patch.object(helper, "proc_start_ticks", return_value=111),
            mock.patch.object(helper, "remove_hev_config") as remove_config,
        ):
            request = {"mode": "hev", "interfaceName": "ozero-test0", "runtimeSha256": "a" * 64}
            with self.assertRaisesRegex(helper.HelperError, "lease disappeared"):
                helper.start_session_lease(LEASE_A, 1000, 1000, request, threading.Event(), lambda _code: None)

            self.assertEqual(1, failed_child.terminate_calls)
            remove_config.assert_called_once_with(LEASE_A, 1000)

            retry = helper.start_session_lease(LEASE_A, 1000, 1000, request, threading.Event(), lambda _code: None)

        self.assertEqual({"ready": "READY"}, retry.result)
        self.assertEqual(0, retry_child.terminate_calls)

    def test_failed_bydpi_start_does_not_clean_a_mismatched_lease_record(self):
        class FakeChild:
            pid = 43212

            def __init__(self):
                self.exit_code = None
                self.terminate_calls = 0

            def poll(self):
                return self.exit_code

            def terminate(self):
                self.terminate_calls += 1
                self.exit_code = 0

            def wait(self, timeout=None):
                self.exit_code = 0
                return 0

        child = FakeChild()
        foreign_state = {"uid": 2000, "mode": "hev", "pid": 9999, "startTicks": 55}
        with (
            mock.patch.object(helper, "validate_installation"),
            mock.patch.object(helper, "validate_bydpi_binary"),
            mock.patch.object(helper, "create_bydpi_lease", return_value=(child, 113)),
            mock.patch.object(
                helper,
                "wait_for_managed_process_ready",
                side_effect=helper.HelperError("ready check failed"),
            ),
            mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()),
            mock.patch.object(helper, "lease_files", return_value=[]),
            mock.patch.object(helper, "read_state", return_value=foreign_state),
            mock.patch.object(helper, "proc_start_ticks", return_value=113),
            mock.patch.object(helper, "write_state") as write_state,
            mock.patch.object(helper, "remove_state") as remove_state,
        ):
            with self.assertRaisesRegex(helper.HelperError, "ready check failed"):
                helper.start_session_lease(
                    LEASE_A,
                    1000,
                    1000,
                    {"mode": "byedpi", "listenPort": 1080},
                    threading.Event(),
                    lambda _code: None,
                )

        self.assertEqual(1, child.terminate_calls)
        self.assertEqual(2000, foreign_state["uid"])
        write_state.assert_not_called()
        remove_state.assert_not_called()

    def test_failed_bydpi_start_stops_its_child_after_lease_record_disappears_and_allows_retry(self):
        class FakeChild:
            def __init__(self, pid):
                self.pid = pid
                self.exit_code = None
                self.terminate_calls = 0

            def poll(self):
                return self.exit_code

            def terminate(self):
                self.terminate_calls += 1
                self.exit_code = 0

            def wait(self, timeout=None):
                self.exit_code = 0
                return 0

        failed_child = FakeChild(43212)
        retry_child = FakeChild(43213)
        failures = iter([helper.HelperError("lease disappeared"), None])

        def wait_ready(*_args):
            failure = next(failures)
            if failure is not None:
                raise failure
            return "READY 43213"

        with (
            mock.patch.object(helper, "validate_installation"),
            mock.patch.object(helper, "validate_bydpi_binary"),
            mock.patch.object(
                helper,
                "create_bydpi_lease",
                side_effect=[(failed_child, 113), (retry_child, 114)],
            ),
            mock.patch.object(helper, "wait_for_managed_process_ready", side_effect=wait_ready),
            mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()),
            mock.patch.object(helper, "lease_files", return_value=[]),
            mock.patch.object(helper, "read_state", return_value=None),
            mock.patch.object(helper, "proc_start_ticks", return_value=113),
            mock.patch.object(helper, "write_state") as write_state,
            mock.patch.object(helper, "remove_state") as remove_state,
        ):
            request = {"mode": "byedpi", "listenPort": 1080}
            with self.assertRaisesRegex(helper.HelperError, "lease disappeared"):
                helper.start_session_lease(LEASE_A, 1000, 1000, request, threading.Event(), lambda _code: None)

            self.assertEqual(1, failed_child.terminate_calls)
            write_state.assert_not_called()
            remove_state.assert_not_called()

            retry = helper.start_session_lease(LEASE_A, 1000, 1000, request, threading.Event(), lambda _code: None)

        self.assertEqual({"ready": "READY 43213", "pid": 43213}, retry.result)
        self.assertEqual(0, retry_child.terminate_calls)

    def test_failed_start_cleanup_does_not_remove_a_replaced_lease(self):
        child = mock.Mock(pid=43212)
        foreign_state = {"uid": 1000, "mode": "hev", "pid": 9999, "startTicks": 55}
        with (
            mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()),
            mock.patch.object(helper, "read_state", return_value=foreign_state),
            mock.patch.object(helper, "terminate_started_child") as terminate_started,
            mock.patch.object(helper, "terminate_owned_process") as terminate_foreign,
            mock.patch.object(helper, "remove_state") as remove_state,
        ):
            with self.assertRaisesRegex(helper.HelperError, "identity changed"):
                helper.stop_owned_lease(LEASE_A, 1000, started_process=child, started_mode="hev", start_ticks=113)

        terminate_started.assert_called_once_with(child, 113)
        terminate_foreign.assert_not_called()
        remove_state.assert_not_called()


class HelperSessionBrokerTest(SessionBrokerFixture):
    def test_ready_event_start_stop_and_eof_cleanup_share_session_owner(self):
        output = ResponseOutput()
        calls = []

        def start(lease_id, uid, gid, payload, cancel_event, on_exit):
            calls.append(("start", lease_id, uid, gid, payload["mode"]))
            return helper.SessionBrokerLease(
                {"ready": "READY"},
                lambda: calls.append(("cleanup", lease_id, uid)),
            )

        def stop(lease_id, uid, lease):
            calls.append(("stop", lease_id, uid))
            if lease is not None:
                lease.stop()

        read_fd, write_fd = os.pipe()
        broker = helper.SessionBroker(
            uid=1000,
            gid=1000,
            input_fd=read_fd,
            output=output,
            error_output=io.StringIO(),
            start_handler=start,
            stop_handler=stop,
            start_validator=lambda payload, _uid: payload,
            persistent_recovery=False,
        )
        broker_thread = threading.Thread(target=broker.run, daemon=True)
        broker_thread.start()
        try:
            os.write(write_fd, frame(REQUEST_A, "start", LEASE_A, {"version": 1, "mode": "routes"}).encode())
            self.assertTrue(output.wait_for(REQUEST_A))
            os.write(write_fd, frame(REQUEST_B, "stop", LEASE_A, None).encode())
            self.assertTrue(output.wait_for(REQUEST_B))
            os.write(write_fd, frame(REQUEST_C, "start", LEASE_B, {"version": 1, "mode": "fptn-tun"}).encode())
            self.assertTrue(output.wait_for(REQUEST_C))
            os.close(write_fd)
            write_fd = -1
        finally:
            if write_fd >= 0:
                os.close(write_fd)
            broker_thread.join(3)
            os.close(read_fd)
        self.assertFalse(broker_thread.is_alive())

        frames = read_frames(output)
        self.assertEqual({"event": "ready", "version": 1, "uid": 1000}, frames[0])
        responses = {item.get("requestId"): item for item in frames if "requestId" in item}
        self.assertEqual({"requestId": REQUEST_A, "ok": True, "result": {"ready": "READY"}}, responses[REQUEST_A])
        self.assertEqual({"requestId": REQUEST_B, "ok": True, "result": {}}, responses[REQUEST_B])
        self.assertEqual({"requestId": REQUEST_C, "ok": True, "result": {"ready": "READY"}}, responses[REQUEST_C])
        self.assertIn(("start", LEASE_A, 1000, 1000, "routes"), calls)
        self.assertIn(("stop", LEASE_A, 1000), calls)
        self.assertIn(("cleanup", LEASE_B, 1000), calls)

    def test_application_sigkill_releases_tun_lease_and_next_broker_can_connect(self):
        requests = (
            {"version": helper.PLAN_VERSION, "mode": "fptn-tun", "interfaceName": "ozero-fptn"},
            {
                "version": helper.PLAN_VERSION,
                "mode": "urnetwork-tun",
                "interfaceName": "ozero-urnet",
                "addresses": ["198.18.0.1/30"],
                "mtu": 1500,
            },
        )
        for request in requests:
            with self.subTest(mode=request["mode"]):
                journal = {}
                interfaces = set()

                def write_state(state, create=False):
                    if create:
                        self.assertNotIn(state["uuid"], journal)
                    journal[state["uuid"]] = dict(state)

                def path_exists(path):
                    if path.startswith("/sys/class/net/"):
                        return path.rsplit("/", 1)[-1] in interfaces
                    return any(path == helper.state_path(lease_id) for lease_id in journal)

                def run_ip(arguments, **_options):
                    if arguments[:2] == ["tuntap", "add"]:
                        self.assertNotIn(arguments[3], interfaces)
                        interfaces.add(arguments[3])
                    elif arguments[:2] == ["tuntap", "del"]:
                        interfaces.remove(arguments[3])

                with mock.patch.object(helper, "STOP_REQUESTED", False), \
                     mock.patch.object(helper, "lease_lock", side_effect=contextlib.nullcontext), \
                     mock.patch.object(helper, "lease_files", side_effect=lambda: list(journal)), \
                     mock.patch.object(helper, "write_state", side_effect=write_state), \
                     mock.patch.object(helper, "read_state", side_effect=journal.get), \
                     mock.patch.object(helper, "remove_state", side_effect=journal.pop), \
                     mock.patch.object(helper.os.path, "lexists", side_effect=path_exists), \
                     mock.patch.object(helper, "tunnel_link_index", return_value=42), \
                     mock.patch.object(helper, "tunnel_link_matches",
                                       side_effect=lambda name, index: name in interfaces and index == 42), \
                     mock.patch.object(helper, "query_ip_json", return_value=[]), \
                     mock.patch.object(helper, "run_ip", side_effect=run_ip):
                    for lease_id in (LEASE_A, LEASE_B):
                        self.assert_tun_broker_disconnects_on_application_death(
                            lease_id, request, journal, interfaces,
                        )

    def assert_tun_broker_disconnects_on_application_death(self, lease_id, request, journal, interfaces):
        read_fd, write_fd = os.pipe()
        output = ResponseOutput()
        broker_exit_codes = []
        broker = helper.SessionBroker(
            1000, 1000, read_fd, output, error_output=io.StringIO(), persistent_recovery=False,
        )
        thread = threading.Thread(target=lambda: broker_exit_codes.append(broker.run()), daemon=True)
        try:
            application = subprocess.Popen(
                [sys.executable, "-c", "import signal; signal.pause()"],
                pass_fds=(write_fd,),
            )
            try:
                os.write(write_fd, frame(REQUEST_A, "start", lease_id, request).encode("utf-8"))
                os.close(write_fd)
                write_fd = -1
                thread.start()

                self.assertTrue(output.wait_for(REQUEST_A, timeout=3), broker.error_output.getvalue())
                self.assertIn({"requestId": REQUEST_A, "ok": True, "result": {}}, read_frames(output))
                self.assertEqual("active", journal[lease_id]["phase"])
                self.assertEqual(42, journal[lease_id]["linkIndex"])
                self.assertEqual({request["interfaceName"]}, interfaces)
            finally:
                application.kill()
                application.wait(timeout=3)

            thread.join(timeout=3)
            self.assertFalse(thread.is_alive())
            self.assertEqual([0], broker_exit_codes, broker.error_output.getvalue())
            self.assertEqual({}, journal)
            self.assertEqual(set(), interfaces)
        finally:
            if write_fd >= 0:
                os.close(write_fd)
            os.close(read_fd)

    def test_new_broker_can_stop_only_the_persisted_lease_after_owner_crash(self):
        persisted = {LEASE_A: {"uid": 1000}, LEASE_B: {"uid": 2000}}
        cleanup_calls = []

        def stop(lease_id, uid, _lease):
            self.assertEqual(1000, uid)
            self.assertEqual(1000, persisted[lease_id]["uid"])
            cleanup_calls.append(lease_id)
            del persisted[lease_id]

        _broker, response, _errors = self.run_until_reply("stop", None, None, stop)

        self.assertEqual([LEASE_A], cleanup_calls)
        self.assertEqual({LEASE_B: {"uid": 2000}}, persisted)
        self.assertEqual({"requestId": REQUEST_A, "ok": True, "result": {}}, response)

    def test_invalid_operation_and_stop_payload_are_rejected_with_bounded_errors(self):
        output = io.StringIO()
        calls = []
        fd = self.pipe_for(
            frame(REQUEST_A, "exec", LEASE_A, {"command": "id"})
            + frame(REQUEST_B, "stop", LEASE_A, {})
        )
        try:
            self.run_broker(
                fd,
                output,
                lambda *args: calls.append("start"),
                lambda *args: calls.append("stop"),
            )
        finally:
            os.close(fd)

        frames = read_frames(output)
        failures = [item for item in frames if item.get("ok") is False]
        self.assertEqual([REQUEST_A, REQUEST_B], [item["requestId"] for item in failures])
        self.assertTrue(all(isinstance(item["error"], str) and len(item["error"]) <= 256 for item in failures))
        self.assertEqual([], calls)

    def test_stop_during_start_does_not_block_read_loop(self):
        read_fd, write_fd = os.pipe()
        output = ResponseOutput()
        started = threading.Event()
        calls = []

        def start(lease_id, uid, gid, payload, cancel_event, on_exit):
            started.set()
            cancel_event.wait(2)
            calls.append(("start-return", lease_id))
            return helper.SessionBrokerLease(
                {"ready": "READY"},
                lambda: calls.append(("cleanup", lease_id)),
            )

        def stop(lease_id, uid, lease):
            calls.append(("stop", lease_id, uid))
            if lease is not None:
                lease.stop()

        broker_thread = threading.Thread(
            target=lambda: self.run_broker(read_fd, output, start, stop),
            daemon=True,
        )
        broker_thread.start()
        try:
            os.write(write_fd, frame(REQUEST_A, "start", LEASE_A, {"version": 1, "mode": "hev"}).encode())
            self.assertTrue(started.wait(1))
            os.write(write_fd, frame(REQUEST_B, "stop", LEASE_A, None).encode())
            self.assertTrue(output.wait_for(REQUEST_A, timeout=3))
            self.assertTrue(output.wait_for(REQUEST_B, timeout=3))
            os.close(write_fd)
            write_fd = -1
            broker_thread.join(3)
            self.assertFalse(broker_thread.is_alive())
        finally:
            if write_fd >= 0:
                os.close(write_fd)
            os.close(read_fd)

        self.assertIn(("cleanup", LEASE_A), calls)
        self.assertLess(calls.index(("start-return", LEASE_A)), calls.index(("cleanup", LEASE_A)))
        frames = read_frames(output)
        by_id = {item.get("requestId"): item for item in frames if "requestId" in item}
        self.assertFalse(by_id[REQUEST_A]["ok"])
        self.assertTrue(by_id[REQUEST_B]["ok"])

    def test_repeated_stop_requests_share_one_cleanup_and_succeed(self):
        output = ResponseOutput()
        entered = threading.Event()
        finish = threading.Event()
        calls = []

        def stop(lease_id, _uid, _lease):
            calls.append(lease_id)
            entered.set()
            finish.wait(2)

        broker = helper.SessionBroker(1000, 1000, 0, output, stop_handler=stop)
        broker._leases[LEASE_A] = helper.SessionBrokerLease({}, lambda: None)

        broker._handle_stop(REQUEST_A, LEASE_A)
        self.assertTrue(entered.wait(1))
        broker._handle_stop(REQUEST_B, LEASE_A)
        finish.set()
        for worker in list(broker._workers):
            worker.join(2)

        responses = {item.get("requestId"): item for item in read_frames(output) if "requestId" in item}
        self.assertEqual([LEASE_A], calls)
        self.assertEqual({"requestId": REQUEST_A, "ok": True, "result": {}}, responses[REQUEST_A])
        self.assertEqual({"requestId": REQUEST_B, "ok": True, "result": {}}, responses[REQUEST_B])
        self.assertEqual(set(), broker._stopping)
        self.assertEqual({}, broker._stop_waiters)

    def test_repeated_stop_requests_all_finish_when_shared_cleanup_fails(self):
        output = ResponseOutput()
        error_output = io.StringIO()
        entered = threading.Event()
        finish = threading.Event()
        calls = []

        def stop(lease_id, _uid, _lease):
            calls.append(lease_id)
            entered.set()
            finish.wait(2)
            raise helper.HelperError("route rollback failed")

        broker = helper.SessionBroker(
            1000,
            1000,
            0,
            output,
            error_output=error_output,
            stop_handler=stop,
        )
        broker._leases[LEASE_A] = helper.SessionBrokerLease({}, lambda: None)

        broker._handle_stop(REQUEST_A, LEASE_A)
        self.assertTrue(entered.wait(1))
        broker._handle_stop(REQUEST_B, LEASE_A)
        finish.set()
        for worker in list(broker._workers):
            worker.join(2)

        responses = {item.get("requestId"): item for item in read_frames(output) if "requestId" in item}
        self.assertEqual([LEASE_A], calls)
        self.assertEqual(helper.SessionBroker.ERROR_MESSAGE, responses[REQUEST_A]["error"])
        self.assertEqual(helper.SessionBroker.ERROR_MESSAGE, responses[REQUEST_B]["error"])
        self.assertEqual(set(), broker._stopping)
        self.assertEqual({}, broker._stop_waiters)
        self.assertTrue(error_output.getvalue().startswith('{"event":"diagnostic"'))

    def test_stop_during_start_finalization_cannot_commit_an_uncleaned_lease(self):
        read_fd, write_fd = os.pipe()
        output = ResponseOutput()
        finalize_reached = threading.Event()
        allow_finalize = threading.Event()
        cancellation = {}
        calls = []

        def start(lease_id, uid, gid, payload, cancel_event, on_exit):
            cancellation["event"] = cancel_event
            return helper.SessionBrokerLease(
                {"ready": "READY"},
                lambda: calls.append(("cleanup", lease_id)),
            )

        def stop(lease_id, uid, lease):
            if lease is not None:
                lease.stop()

        broker = helper.SessionBroker(
            uid=1000,
            gid=1000,
            input_fd=read_fd,
            output=output,
            start_handler=start,
            stop_handler=stop,
            start_validator=lambda payload, _uid: payload,
            persistent_recovery=False,
        )

        def pause_before_finalize():
            finalize_reached.set()
            allow_finalize.wait(2)

        broker._before_start_finalize = pause_before_finalize
        broker_thread = threading.Thread(target=broker.run, daemon=True)
        broker_thread.start()
        try:
            os.write(write_fd, frame(REQUEST_A, "start", LEASE_A, {"version": 1, "mode": "hev"}).encode())
            self.assertTrue(finalize_reached.wait(1))
            os.write(write_fd, frame(REQUEST_B, "stop", LEASE_A, None).encode())
            self.assertTrue(cancellation["event"].wait(1))
            allow_finalize.set()
            self.assertTrue(output.wait_for(REQUEST_A, timeout=3))
            self.assertTrue(output.wait_for(REQUEST_B, timeout=3))
            os.close(write_fd)
            write_fd = -1
        finally:
            allow_finalize.set()
            if write_fd >= 0:
                os.close(write_fd)
            broker_thread.join(3)
            os.close(read_fd)

        self.assertFalse(broker_thread.is_alive())
        self.assertEqual([("cleanup", LEASE_A)], calls)
        frames = read_frames(output)
        by_id = {item.get("requestId"): item for item in frames if "requestId" in item}
        self.assertEqual("Start cancelled", by_id[REQUEST_A]["error"])
        self.assertEqual({"requestId": REQUEST_B, "ok": True, "result": {}}, by_id[REQUEST_B])


class HelperBrokerMonitoredLeaseTest(SessionBrokerFixture):
    def test_classifier_restart_preserves_lease_and_rejects_stale_exit(self):
        output = ResponseOutput()
        cleanup = mock.Mock()
        restart = mock.Mock(return_value=({"ready": "READY", "pid": 44}, None))
        lease = helper.SessionBrokerLease(
            {"ready": "READY", "pid": 42}, cleanup, retain_on_exit=True,
            restart=restart, abort_restart=mock.Mock(),
        )
        broker = helper.SessionBroker(1000, 1000, 0, output, persistent_recovery=False)
        broker._leases[LEASE_A] = lease
        old_identity = lease._stop_requested
        broker._on_exit(LEASE_A, 17, lease, old_identity)
        broker._handle_request(json.loads(frame(REQUEST_A, "restart-singbox", LEASE_A, None)))
        self.assertTrue(output.wait_for(REQUEST_A))
        response = next(value for value in read_frames(output) if value.get("requestId") == REQUEST_A)
        self.assertTrue(response["ok"])
        self.assertEqual(44, response["result"]["pid"])
        broker._on_exit(LEASE_A, 17, lease, old_identity)
        self.assertEqual(1, len([value for value in read_frames(output) if value.get("event") == "exit"]))
        cleanup.assert_not_called()
        broker._handle_request(json.loads(frame(REQUEST_B, "stop", LEASE_A, None)))
        self.assertTrue(output.wait_for(REQUEST_B))
        cleanup.assert_called_once()

    def test_quiesce_classifier_is_terminal_and_does_not_release_owned_guard(self):
        output = ResponseOutput()
        cleanup = mock.Mock()
        terminate = mock.Mock(return_value=-15)
        restart = mock.Mock()
        lease = helper.SessionBrokerLease(
            {"ready": "READY", "pid": 42}, cleanup, retain_on_exit=True,
            restart=restart, abort_restart=terminate,
        )
        other = helper.SessionBrokerLease({"ready": "READY"}, mock.Mock(), retain_on_exit=True)
        broker = helper.SessionBroker(1000, 1000, 0, output, persistent_recovery=False)
        broker._leases.update({LEASE_A: lease, LEASE_B: other})

        def request(index, operation, lease_id, payload=None):
            request_id = f"32345678-1234-4234-8234-{index:012x}"
            self.assertTrue(broker._handle_request(json.loads(frame(request_id, operation, lease_id, payload))))
            self.assertTrue(output.wait_for(request_id))
            return next(item for item in read_frames(output) if item.get("requestId") == request_id)

        self.assertFalse(request(1, "quiesce-singbox", LEASE_B)["ok"])
        self.assertFalse(request(2, "quiesce-singbox", LEASE_A, {})["ok"])
        self.assertEqual({"exitCode": -15}, request(3, "quiesce-singbox", LEASE_A)["result"])
        self.assertEqual({"exitCode": -15}, request(4, "quiesce-singbox", LEASE_A)["result"])
        terminate.assert_called_once()
        cleanup.assert_not_called()
        self.assertIs(lease, broker._leases[LEASE_A])
        self.assertFalse(lease.can_restart())
        self.assertFalse(request(5, "restart-singbox", LEASE_A)["ok"])
        restart.assert_not_called()
        broker._on_exit(LEASE_A, -15, lease, lease._stop_requested)
        self.assertFalse(any(item.get("event") == "exit" for item in read_frames(output)))
        self.assertTrue(request(6, "stop", LEASE_A)["ok"])
        cleanup.assert_called_once()
        self.assertNotIn(LEASE_A, broker._leases)
        self.assertFalse(request(7, "quiesce-singbox", LEASE_A)["ok"])

    def test_failed_quiescence_can_retry_exact_process_but_never_restart(self):
        cleanup = mock.Mock()
        terminate = mock.Mock(side_effect=[helper.HelperError("still running"), None, -9])
        restart = mock.Mock()
        lease = helper.SessionBrokerLease(
            {"ready": "READY", "pid": 42}, cleanup, retain_on_exit=True,
            restart=restart, abort_restart=terminate,
        )
        output = ResponseOutput()
        broker = helper.SessionBroker(1000, 1000, 0, output, persistent_recovery=False)
        broker._leases[LEASE_A] = lease
        for index in range(3):
            request_id = f"42345678-1234-4234-8234-{index:012x}"
            broker._handle_request(json.loads(frame(request_id, "quiesce-singbox", LEASE_A, None)))
            self.assertTrue(output.wait_for(request_id))
            response = next(value for value in read_frames(output) if value.get("requestId") == request_id)
            self.assertEqual(index == 2, response["ok"])
            self.assertFalse(lease.can_restart())
            cleanup.assert_not_called()
        self.assertEqual(-9, response["result"]["exitCode"])
        self.assertIs(lease, broker._leases[LEASE_A])
        self.assertEqual(3, terminate.call_count)
        restart.assert_not_called()
        lease.stop()
        cleanup.assert_called_once()

    def test_failed_explicit_stop_still_allows_exact_terminal_quiescence(self):
        cleanup = mock.Mock(side_effect=[helper.HelperError("still running"), None])
        terminate = mock.Mock(return_value=-15)
        restart = mock.Mock()
        lease = helper.SessionBrokerLease(
            {"ready": "READY", "pid": 42}, cleanup, retain_on_exit=True,
            restart=restart, abort_restart=terminate,
        )
        output = ResponseOutput()
        broker = helper.SessionBroker(1000, 1000, 0, output, persistent_recovery=False)
        broker._leases[LEASE_A] = lease

        def request(index, operation):
            request_id = f"52345678-1234-4234-8234-{index:012x}"
            broker._handle_request(json.loads(frame(request_id, operation, LEASE_A, None)))
            self.assertTrue(output.wait_for(request_id))
            return next(value for value in read_frames(output) if value.get("requestId") == request_id)

        self.assertFalse(request(1, "stop")["ok"])
        self.assertIs(lease, broker._leases[LEASE_A])
        self.assertFalse(lease.can_restart())
        self.assertEqual({"exitCode": -15}, request(2, "quiesce-singbox")["result"])
        terminate.assert_called_once()
        cleanup.assert_called_once()
        self.assertFalse(request(3, "restart-singbox")["ok"])
        restart.assert_not_called()
        self.assertTrue(request(4, "stop")["ok"])
        self.assertEqual(2, cleanup.call_count)
        self.assertNotIn(LEASE_A, broker._leases)

    def test_explicit_stop_waits_for_quiescence_and_capacity_rejection_keeps_lease(self):
        entered = threading.Event()
        release = threading.Event()
        cleanup = mock.Mock()

        def terminate():
            entered.set()
            if not release.wait(3):
                raise helper.HelperError("test did not release quiescence")
            return -15

        lease = helper.SessionBrokerLease(
            {"ready": "READY", "pid": 42}, cleanup, retain_on_exit=True,
            restart=mock.Mock(), abort_restart=terminate,
        )
        output = ResponseOutput()
        broker = helper.SessionBroker(1000, 1000, 0, output, persistent_recovery=False)
        broker._leases[LEASE_A] = lease
        with mock.patch.object(broker, "_track_worker", side_effect=helper.SessionCapacityError("busy")):
            broker._handle_request(json.loads(frame(REQUEST_A, "quiesce-singbox", LEASE_A, None)))
            self.assertTrue(output.wait_for(REQUEST_A))
        self.assertFalse(broker._quiescing)
        self.assertFalse(read_frames(output)[-1]["ok"])
        try:
            broker._handle_request(json.loads(frame(REQUEST_B, "quiesce-singbox", LEASE_A, None)))
            self.assertTrue(entered.wait(1))
            broker._handle_request(json.loads(frame(REQUEST_C, "stop", LEASE_A, None)))
            self.assertFalse(output.wait_for(REQUEST_C, timeout=0.05))
            cleanup.assert_not_called()
            release.set()
            self.assertTrue(output.wait_for(REQUEST_B, timeout=3))
            self.assertTrue(output.wait_for(REQUEST_C, timeout=3))
            cleanup.assert_called_once()
            self.assertNotIn(LEASE_A, broker._leases)
        finally:
            release.set()

    def test_explicit_stop_failure_cannot_resurrect_classifier(self):
        cleanup = mock.Mock(side_effect=helper.HelperError("cleanup incomplete"))
        restart = mock.Mock()
        lease = helper.SessionBrokerLease(
            {"ready": "READY", "pid": 42}, cleanup, retain_on_exit=True, restart=restart,
        )
        self.assertTrue(lease.cleanup_after_exit())
        self.assertTrue(lease.can_restart())
        with self.assertRaises(helper.HelperError):
            lease.stop()
        self.assertFalse(lease.can_restart())
        with self.assertRaises(helper.HelperError):
            lease.restart_after_exit(threading.Event())
        restart.assert_not_called()

    def test_failed_classifier_restart_retains_guard_and_explicit_stop_cancels_pending(self):
        output = ResponseOutput()
        cleanup = mock.Mock()
        abort = mock.Mock()
        entered = threading.Event()

        def restart(cancel):
            entered.set()
            if not cancel.wait(2):
                raise helper.HelperError("replacement failed")
            raise helper.HelperError("cancelled replacement")

        lease = helper.SessionBrokerLease(
            {"ready": "READY", "pid": 42}, cleanup, retain_on_exit=True,
            restart=restart, abort_restart=abort,
        )
        broker = helper.SessionBroker(1000, 1000, 0, output, persistent_recovery=False)
        broker._leases[LEASE_A] = lease
        broker._on_exit(LEASE_A, 17, lease, lease._stop_requested)
        # First failure is immediate and does not free the original protection.
        lease._restart = mock.Mock(side_effect=helper.HelperError("replacement failed"))
        broker._handle_request(json.loads(frame(REQUEST_A, "restart-singbox", LEASE_A, None)))
        self.assertTrue(output.wait_for(REQUEST_A))
        response = next(value for value in read_frames(output) if value.get("requestId") == REQUEST_A)
        self.assertFalse(response["ok"])
        cleanup.assert_not_called()
        self.assertIs(lease, broker._leases[LEASE_A])
        lease._restart = restart
        broker._handle_request(json.loads(frame(REQUEST_B, "restart-singbox", LEASE_A, None)))
        self.assertTrue(entered.wait(1))
        self.assertTrue(broker._handle_request(json.loads(frame(REQUEST_C, "stop", LEASE_A, None))))
        self.assertTrue(output.wait_for(REQUEST_B, 3))
        self.assertTrue(output.wait_for(REQUEST_C, 3))
        response = next(value for value in read_frames(output) if value.get("requestId") == REQUEST_C)
        self.assertTrue(response["ok"])
        self.assertNotIn(LEASE_A, broker._leases)
        cleanup.assert_called_once()
        self.assertEqual(2, abort.call_count)

    def test_monitor_start_failure_cleans_lease_before_reporting_start_failure(self):
        cleanup_calls = []

        class MonitorFailureLease(helper.SessionBrokerLease):
            def start_monitor(self, _on_exit):
                raise RuntimeError("monitor thread could not start")

        def start(lease_id, _uid, _gid, _payload, _cancel_event, _on_exit):
            return MonitorFailureLease({}, lambda: cleanup_calls.append(lease_id))

        def stop(_lease_id, _uid, lease):
            lease.stop()

        broker, response, _errors = self.run_until_reply("start", {"mode": "routes"}, start, stop)
        self.assertFalse(response["ok"])
        self.assertEqual([LEASE_A], cleanup_calls)
        self.assertNotIn(LEASE_A, broker._leases)
        self.assertEqual(set(), broker._workers)

    def test_unexpected_monitored_process_exit_cleans_its_lease_before_reporting(self):
        output = io.StringIO()
        cleanup_calls = []
        lease = helper.SessionBrokerLease({}, lambda: cleanup_calls.append("cleanup"))
        broker = helper.SessionBroker(1000, 1000, 0, output)
        broker._leases[LEASE_A] = lease

        broker._on_exit(LEASE_A, 17, lease)

        self.assertEqual(["cleanup"], cleanup_calls)
        self.assertEqual(
            [{"event": "exit", "leaseId": LEASE_A, "exitCode": 17}],
            read_frames(output),
        )
        self.assertTrue(lease.stop_requested)
        lease.stop()
        self.assertEqual(["cleanup"], cleanup_calls)

    def test_exit_racing_with_an_explicit_stop_does_not_run_cleanup_twice(self):
        output = io.StringIO()
        cleanup_calls = []
        lease = helper.SessionBrokerLease({}, lambda: cleanup_calls.append("cleanup"))
        broker = helper.SessionBroker(1000, 1000, 0, output)
        broker._leases[LEASE_A] = lease

        lease.stop()
        broker._on_exit(LEASE_A, 0, lease)

        self.assertEqual(["cleanup"], cleanup_calls)
        self.assertEqual([], read_frames(output))

    def test_unexpected_exit_cleanup_failure_is_reported_and_remains_retryable(self):
        output = io.StringIO()
        error_output = io.StringIO()
        attempts = []

        def cleanup():
            attempts.append("cleanup")
            if len(attempts) == 1:
                raise RuntimeError("network cleanup failed")

        lease = helper.SessionBrokerLease({}, cleanup)
        broker = helper.SessionBroker(1000, 1000, 0, output, error_output=error_output)
        broker._leases[LEASE_A] = lease

        broker._on_exit(LEASE_A, 17, lease)

        self.assertEqual(["cleanup"], attempts)
        self.assertTrue(broker._cleanup_failed)
        self.assertIn("cleanup is incomplete", error_output.getvalue())
        self.assertEqual("exit", read_frames(output)[0]["event"])

        lease.stop()
        self.assertEqual(["cleanup", "cleanup"], attempts)

    def test_eof_attempts_all_owned_leases_in_reverse_start_order(self):
        output = ResponseOutput()
        calls = []

        def start(lease_id, uid, gid, payload, cancel_event, on_exit):
            return helper.SessionBrokerLease(
                {"ready": "READY"},
                lambda: calls.append(lease_id),
            )

        def stop(lease_id, uid, lease):
            if lease is not None:
                lease.stop()

        read_fd, write_fd = os.pipe()
        broker = helper.SessionBroker(
            uid=1000,
            gid=1000,
            input_fd=read_fd,
            output=output,
            error_output=io.StringIO(),
            start_handler=start,
            stop_handler=stop,
            start_validator=lambda payload, _uid: payload,
            persistent_recovery=False,
        )
        broker_thread = threading.Thread(target=broker.run, daemon=True)
        broker_thread.start()
        try:
            os.write(write_fd, frame(REQUEST_A, "start", LEASE_A, {"version": 1, "mode": "routes"}).encode())
            self.assertTrue(output.wait_for(REQUEST_A))
            os.write(write_fd, frame(REQUEST_B, "start", LEASE_B, {"version": 1, "mode": "singbox-tun"}).encode())
            self.assertTrue(output.wait_for(REQUEST_B))
            os.close(write_fd)
            write_fd = -1
        finally:
            if write_fd >= 0:
                os.close(write_fd)
            broker_thread.join(3)
            os.close(read_fd)
        self.assertFalse(broker_thread.is_alive())

        self.assertEqual([LEASE_B, LEASE_A], calls)


class HelperBrokerRequestHandlingTest(SessionBrokerFixture):
    def test_start_payload_is_strictly_validated_and_unknown_modes_fail_closed(self):
        with self.assertRaises(helper.HelperError):
            helper.validate_session_start_payload(
                {"version": 1, "mode": "exec", "command": "id"},
                1000,
            )

    def test_start_payload_accepts_only_validated_warp_egress_tgwss_routes(self):
        payload = {
            "version": 1,
            "mode": "warp-full-egress", "fullFallback": True, "ipv6Enabled": False,
            "ownerUid": 1000,
            "socketMark": helper.TGWSS_FWMARK,
            "parentLeaseId": LEASE_B,
            "interfaceName": "ozero-warp0",
        }
        validated = helper.validate_session_start_payload(payload, 1000)
        self.assertEqual(payload, validated)

        for invalid in (
            dict(payload, ownerUid=1001),
            dict(payload, socketMark=helper.FWMARK),
            dict(payload, interfaceName="eth0"),
            dict(payload, parentLeaseId="not-a-uuid"),
            dict(payload, unexpected="value"),
        ):
            with self.subTest(invalid=invalid), self.assertRaises(helper.HelperError):
                helper.validate_session_start_payload(invalid, 1000)

    def test_warp_egress_tgwss_start_binds_routes_and_relay_to_the_same_session_lease(self):
        payload = {
            "version": 1,
            "mode": "warp-full-egress", "fullFallback": True, "ipv6Enabled": False,
            "ownerUid": 1000,
            "socketMark": helper.TGWSS_FWMARK,
            "parentLeaseId": LEASE_B,
            "interfaceName": "ozero-warp0",
        }
        events = []

        class FakeRelay:
            def __init__(self, socket_mark, scope):
                self.socket_mark = socket_mark
                events.append(("relay-start", socket_mark, scope.interface_name, scope.link_index))

            @property
            def port(self):
                return 32123

            @property
            def token(self):
                return "A" * 43

            def close(self):
                events.append(("relay-stop",))

            def monitor(self, _on_exit, _stop_requested):
                return None

        with (
            mock.patch.object(helper, "start_warp_relay_routes",
                              side_effect=lambda *args, **kwargs: events.append(("route-start", *args, kwargs)) or
                              {"interfaceName": "ozero-warp0", "linkIndex": 42}),
            mock.patch.object(helper, "stop_owned_lease", side_effect=lambda *args: events.append(("route-stop", *args))),
            mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()),
            mock.patch.object(helper, "lease_files", return_value=[]),
            mock.patch.object(helper, "WarpRelaySession", FakeRelay),
        ):
            lease = helper.start_session_lease(
                LEASE_A,
                1000,
                1000,
                payload,
                threading.Event(),
                lambda _exit_code: None,
            )
            self.assertEqual(
                {"ready": "READY", "port": 32123, "token": "A" * 43},
                lease.result,
            )
            lease.stop()

        self.assertEqual(
            [
                ("route-start", LEASE_A, 1000, LEASE_B, "ozero-warp0", {"ipv6_enabled": False}),
                ("relay-start", helper.TGWSS_FWMARK, "ozero-warp0", 42),
                ("relay-stop",),
                ("route-stop", LEASE_A, 1000),
            ],
            events,
        )

    def test_start_rejects_when_worker_limit_is_reached_without_registering_pending_lease(self):
        output = io.StringIO()
        error_output = io.StringIO()
        broker = helper.SessionBroker(
            1000, 1000, 0, output, error_output=error_output, start_validator=lambda payload, _uid: payload
        )
        with mock.patch.object(helper, "MAX_SESSION_WORKERS", 0):
            broker._handle_start(REQUEST_A, LEASE_A, {"mode": "routes"})

        self.assertEqual({}, broker._pending)
        self.assertEqual(set(), broker._workers)
        self.assertFalse(read_frames(output)[0]["ok"])
        self.assertEqual("", error_output.getvalue())

    def test_start_rejects_when_active_lease_limit_is_reached(self):
        output = io.StringIO()
        error_output = io.StringIO()
        broker = helper.SessionBroker(
            1000, 1000, 0, output, error_output=error_output, start_validator=lambda payload, _uid: payload
        )
        broker._leases[LEASE_B] = helper.SessionBrokerLease({}, lambda: None)
        with mock.patch.object(helper, "MAX_SESSION_LEASES", 1):
            broker._handle_start(REQUEST_A, LEASE_A, {"mode": "routes"})

        self.assertEqual({}, broker._pending)
        self.assertEqual(set(), broker._workers)
        self.assertFalse(read_frames(output)[0]["ok"])

    def test_stop_waiters_are_bounded_per_pending_start(self):
        output = io.StringIO()
        broker = helper.SessionBroker(1000, 1000, 0, output)
        pending = helper._PendingBrokerStart(REQUEST_A, LEASE_A)
        broker._pending[LEASE_A] = pending
        with mock.patch.object(helper, "MAX_STOP_WAITERS_PER_START", 1):
            broker._handle_stop(REQUEST_B, LEASE_A)
            broker._handle_stop(REQUEST_C, LEASE_A)

        self.assertTrue(pending.cancel_event.is_set())
        self.assertEqual([REQUEST_B], pending.stop_request_ids)
        failure = read_frames(output)[0]
        self.assertEqual(REQUEST_C, failure["requestId"])
        self.assertFalse(failure["ok"])

    def test_start_thread_failure_rolls_back_pending_entry_and_unstarted_worker(self):
        output = io.StringIO()
        error_output = io.StringIO()
        broker = helper.SessionBroker(
            1000, 1000, 0, output, error_output=error_output, start_validator=lambda payload, _uid: payload
        )
        with mock.patch.object(helper.threading.Thread, "start", side_effect=RuntimeError("thread limit")):
            broker._handle_start(REQUEST_A, LEASE_A, {"mode": "routes"})

        self.assertEqual({}, broker._pending)
        self.assertEqual(set(), broker._workers)
        failure = read_frames(output)[0]
        self.assertEqual(REQUEST_A, failure["requestId"])
        self.assertFalse(failure["ok"])
        self.assertEqual("WORKER_START_FAILED", failure["error_code"])
        self.assertEqual({}, failure["error_params"])
        self.assertTrue(error_output.getvalue().startswith('{"event":"diagnostic"'))

    def test_stop_failure_reports_typed_cause_and_keeps_exact_lease_retryable(self):
        output = ResponseOutput()
        error_output = io.StringIO()
        attempts = []

        def cleanup():
            attempts.append(True)
            if len(attempts) == 1:
                try:
                    raise helper.ResolverInspectionError("controlled private resolver detail")
                except helper.ResolverInspectionError as cause:
                    raise helper.HelperError("dependent cleanup failed") from cause

        lease = helper.SessionBrokerLease({}, cleanup)
        broker = helper.SessionBroker(
            1000, 1000, 0, output, error_output=error_output, persistent_recovery=False,
        )
        broker._leases[LEASE_A] = lease
        broker._handle_stop(REQUEST_A, LEASE_A)
        self.assertTrue(output.wait_for(REQUEST_A))
        failure = next(value for value in read_frames(output) if value.get("requestId") == REQUEST_A)
        self.assertFalse(failure["ok"])
        self.assertEqual("RESOLVER_UNAVAILABLE", failure["error_code"])
        self.assertNotIn("private resolver detail", failure["error"])
        self.assertIs(lease, broker._leases[LEASE_A])
        broker._handle_stop(REQUEST_B, LEASE_A)
        self.assertTrue(output.wait_for(REQUEST_B))
        response = next(value for value in read_frames(output) if value.get("requestId") == REQUEST_B)
        self.assertTrue(response["ok"])
        self.assertNotIn(LEASE_A, broker._leases)
        self.assertEqual(2, len(attempts))

    def test_stop_thread_failure_rolls_back_stopping_marker_and_keeps_lease_retryable(self):
        output = io.StringIO()
        error_output = io.StringIO()
        lease = helper.SessionBrokerLease({}, lambda: None)
        broker = helper.SessionBroker(1000, 1000, 0, output, error_output=error_output)
        broker._leases[LEASE_A] = lease
        with mock.patch.object(helper.threading.Thread, "start", side_effect=RuntimeError("thread limit")):
            broker._handle_stop(REQUEST_A, LEASE_A)

        self.assertNotIn(LEASE_A, broker._stopping)
        self.assertIs(broker._leases[LEASE_A], lease)
        self.assertEqual(set(), broker._workers)
        failure = read_frames(output)[0]
        self.assertEqual(REQUEST_A, failure["requestId"])
        self.assertFalse(failure["ok"])
        self.assertEqual("WORKER_START_FAILED", failure["error_code"])
        self.assertEqual({}, failure["error_params"])
        self.assertTrue(error_output.getvalue().startswith('{"event":"diagnostic"'))


class HelperBrokerDiagnosticsTest(SessionBrokerFixture):
    def test_worker_failure_emits_bounded_sanitized_cause_and_stack_to_stderr(self):
        output = io.StringIO()
        error_output = io.StringIO()
        secret = "private-session-token-123"
        secret_uri = "https://account:password@example.invalid/private"

        def fail_with_cause(*_args):
            def raise_cause():
                raise ValueError(
                    f"token={secret} Authorization: Bearer authorization-secret "
                    f"uri={secret_uri} config={{\"token\":\"private-config-secret\"}} "
                    "path=/home/private-user/vpn/profile.json command=ip route show table 100"
                )

            try:
                raise_cause()
            except ValueError as cause:
                raise RuntimeError("start wrapper failed") from cause

        read_fd, write_fd = os.pipe()
        broker = helper.SessionBroker(
            uid=1000,
            gid=1000,
            input_fd=read_fd,
            output=output,
            error_output=error_output,
            start_handler=fail_with_cause,
            stop_handler=lambda *_args: None,
            start_validator=lambda payload, _uid: payload,
            persistent_recovery=False,
        )
        worker_finished = threading.Event()
        original_worker_finished = broker._worker_finished

        def mark_worker_finished(thread):
            original_worker_finished(thread)
            worker_finished.set()

        broker._worker_finished = mark_worker_finished
        broker_thread = threading.Thread(target=broker.run, daemon=True)
        broker_thread.start()
        try:
            os.write(write_fd, frame(REQUEST_A, "start", LEASE_A, {"version": 1, "mode": "hev"}).encode())
            self.assertTrue(worker_finished.wait(1))
            os.close(write_fd)
            write_fd = -1
        finally:
            if write_fd >= 0:
                os.close(write_fd)
            broker_thread.join(3)
            os.close(read_fd)
        self.assertFalse(broker_thread.is_alive())

        frames = [json.loads(line) for line in error_output.getvalue().splitlines() if line.startswith("{")]
        self.assertEqual(1, len(frames))
        diagnostic = frames[0]
        self.assertEqual(
            {"event", "version", "operation", "requestId", "mode", "type", "message", "stack"},
            set(diagnostic),
        )
        self.assertEqual("diagnostic", diagnostic["event"])
        self.assertEqual(1, diagnostic["version"])
        self.assertEqual("start", diagnostic["operation"])
        self.assertEqual(REQUEST_A, diagnostic["requestId"])
        self.assertEqual("hev", diagnostic["mode"])
        self.assertEqual("ValueError", diagnostic["type"])
        self.assertIn("[redacted]", diagnostic["message"])
        self.assertNotIn(secret, error_output.getvalue())
        self.assertNotIn("authorization-secret", error_output.getvalue())
        self.assertNotIn(secret_uri, error_output.getvalue())
        self.assertNotIn("private-config-secret", error_output.getvalue())
        self.assertNotIn("/home/private-user/vpn/profile.json", error_output.getvalue())
        self.assertNotIn("ip route show table 100", error_output.getvalue())
        self.assertTrue(any(frame["function"] == "raise_cause" for frame in diagnostic["stack"]))
        self.assertLessEqual(len(error_output.getvalue().encode("utf-8")), 8192)
        response = next(item for item in read_frames(output) if item.get("requestId") == REQUEST_A)
        self.assertFalse(response["ok"])
        self.assertEqual(helper.SessionBroker.ERROR_MESSAGE, response["error"])

    def test_cleanup_failure_keeps_the_existing_incomplete_cleanup_signal(self):
        output = io.StringIO()
        error_output = io.StringIO()
        fd = self.pipe_for(frame(REQUEST_A, "start", LEASE_A, {"version": 1, "mode": "routes"}))

        def start(lease_id, uid, gid, payload, cancel_event, on_exit):
            return helper.SessionBrokerLease({}, lambda: None)

        def stop(lease_id, uid, lease):
            raise RuntimeError("route rollback failed")

        try:
            exit_code = self.run_broker(fd, output, start, stop, error_output=error_output)
        finally:
            os.close(fd)

        self.assertIn("session cleanup is incomplete", error_output.getvalue())
        self.assertEqual(1, exit_code)
        diagnostics = [
            json.loads(line)
            for line in error_output.getvalue().splitlines()
            if line.startswith("{")
        ]
        self.assertTrue(any(item["operation"] == "stop" for item in diagnostics))

    def test_unsupported_request_mode_emits_correlated_diagnostic_without_payload(self):
        output = io.StringIO()
        error_output = io.StringIO()
        secret = "profile-secret-value"
        fd = self.pipe_for(
            frame(REQUEST_A, "start", LEASE_A, {"version": 1, "mode": "invalid", "profile": secret})
        )

        try:
            self.run_broker(
                fd,
                output,
                lambda *_args: None,
                lambda *_args: None,
                error_output=error_output,
                start_validator=lambda payload, uid: helper.validate_session_start_payload(payload, uid),
            )
        finally:
            os.close(fd)

        diagnostics = [
            json.loads(line)
            for line in error_output.getvalue().splitlines()
            if line.startswith("{")
        ]
        self.assertEqual(1, len(diagnostics))
        self.assertEqual("request", diagnostics[0]["operation"])
        self.assertEqual(REQUEST_A, diagnostics[0]["requestId"])
        self.assertEqual("HelperError", diagnostics[0]["type"])
        self.assertEqual("Request mode is unsupported", diagnostics[0]["message"])
        self.assertIsNone(diagnostics[0]["mode"])
        self.assertTrue(any(frame["function"] == "validate_session_start_payload" for frame in diagnostics[0]["stack"]))
        self.assertNotIn(secret, error_output.getvalue())
        response = next(item for item in read_frames(output) if item.get("requestId") == REQUEST_A)
        self.assertEqual(helper.SessionBroker.ERROR_MESSAGE, response["error"])

    def test_route_conflict_returns_safe_actionable_error_to_the_client(self):
        def reject_route_start(*_args):
            raise helper.RouteConflictError(
                "An earlier routing policy rule can bypass the Ozero tunnel. "
                "Disconnect the other VPN and retry; Ozero leaves existing routes unchanged."
            )

        _broker, response, diagnostics = self.run_until_reply(
            "start", {"version": 1, "mode": "routes"}, reject_route_start, lambda *_args: None,
        )
        self.assertEqual(
            helper.SessionBroker.ROUTE_CONFLICT_MESSAGE,
            response["error"],
        )
        self.assertIn("An earlier routing policy rule can bypass the Ozero tunnel", diagnostics)

    def test_identified_foreign_tunnel_failure_remains_actionable_without_touching_its_lease(self):
        def reject_route_start(*_args):
            raise helper.RouteConflictError(
                "A routing policy conflict was detected",
                "Active VPN route: table 2022 device karing0 owner karing uid=1000. "
                "Turn it off in its VPN app or NetworkManager, then retry. "
                "If no manager recognizes it, inspect the interface with `ip link show dev karing0` "
                "and disable that VPN using the app or service that created it; Ozero left routes unchanged.",
                interface_name=interface_name,
            )

        for interface_name, expected_params in ((None, {}), ("karing0", {"interface": "karing0"})):
            with self.subTest(interface_name=interface_name):
                stop_calls = []
                _broker, response, diagnostics = self.run_until_reply(
                    "start", {"version": 1, "mode": "routes"}, reject_route_start,
                    lambda lease_id, *_args: stop_calls.append(lease_id),
                )
                self.assertIn("table 2022 device karing0 owner karing uid=1000", response["error"])
                self.assertIn("Turn it off in its VPN app or NetworkManager", response["error"])
                self.assertIn("ip link show dev karing0", response["error"])
                self.assertEqual("ROUTE_CONFLICT", response["error_code"])
                self.assertEqual(expected_params, response["error_params"])
                self.assertEqual([LEASE_A], stop_calls)
                self.assertNotIn("karing0", diagnostics)

    def test_route_conflict_can_retry_after_external_tunnel_is_disabled(self):
        output = ResponseOutput()
        conflict_active = True
        attempts = []

        def start(lease_id, _uid, _gid, _payload, _cancel_event, _on_exit):
            attempts.append(lease_id)
            if conflict_active:
                raise helper.RouteConflictError("route conflict")
            return helper.SessionBrokerLease({"ready": "READY"}, lambda: None)

        stop_calls = []

        broker = helper.SessionBroker(
            1000,
            1000,
            0,
            output,
            start_handler=start,
            stop_handler=lambda lease_id, *_args: stop_calls.append(lease_id),
            start_validator=lambda payload, _uid: payload,
        )

        broker._handle_start(REQUEST_A, LEASE_A, {"mode": "routes"})
        self.assertTrue(output.wait_for(REQUEST_A))
        first = next(item for item in read_frames(output) if item.get("requestId") == REQUEST_A)
        self.assertFalse(first["ok"])
        self.assertEqual(helper.SessionBroker.ROUTE_CONFLICT_MESSAGE, first["error"])
        self.assertNotIn(LEASE_A, broker._leases)
        self.assertEqual([LEASE_A], stop_calls)

        conflict_active = False
        broker._handle_start(REQUEST_B, LEASE_B, {"mode": "routes"})
        self.assertTrue(output.wait_for(REQUEST_B))
        second = next(item for item in read_frames(output) if item.get("requestId") == REQUEST_B)
        self.assertTrue(second["ok"])
        self.assertEqual([LEASE_A, LEASE_B], attempts)


if __name__ == "__main__":
    unittest.main()

