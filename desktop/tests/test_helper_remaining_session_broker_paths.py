import importlib.machinery
import importlib.util
import io
import json
from pathlib import Path
import threading
import traceback
import unittest
from unittest import mock

from test_singbox_run_mode import run_request, socks_config


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_remaining_broker_paths", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)
LEASE_ID = "01234567-89ab-cdef-0123-456789abcdef"
REQUEST_ID = "12345678-1234-4234-8234-123456789abc"
POLICY_ID = "87654321-4321-4321-8321-cba987654321"


class HelperDiagnosticFrameTest(unittest.TestCase):
    def broker(self, output=None):
        return helper.SessionBroker(1000, 1000, 0, io.StringIO(), error_output=output or io.StringIO(),
                                    persistent_recovery=False)

    def test_diagnostic_sanitizes_bad_correlation_and_bounds_large_frames(self):
        output = io.StringIO()
        broker = self.broker(output)
        frames = [traceback.FrameSummary("/tmp/private.py", line, "deep_function") for line in range(1, 20)]
        try:
            raise RuntimeError("token=secret https://example.invalid/path")
        except RuntimeError as failure:
            with mock.patch.object(helper.traceback, "extract_tb", return_value=frames), \
                    mock.patch.object(helper, "MAX_DIAGNOSTIC_FRAME_BYTES", 300):
                broker._emit_diagnostic("unknown", failure, "bad-id", "unsupported")
        diagnostic = json.loads(output.getvalue())
        self.assertEqual("request", diagnostic["operation"])
        self.assertIsNone(diagnostic["requestId"])
        self.assertIsNone(diagnostic["mode"])
        self.assertNotIn("secret", output.getvalue())
        self.assertNotIn("example.invalid", output.getvalue())
        self.assertLess(len(diagnostic["stack"]), len(frames))
        self.assertLessEqual(len(output.getvalue().encode("utf-8")), 300)

    def test_diagnostic_replaces_payload_when_frame_limit_is_smaller_than_metadata(self):
        output = io.StringIO()
        broker = self.broker(output)
        broker._emit_diagnostic("stop", RuntimeError("failure"), REQUEST_ID, "routes")
        with mock.patch.object(helper, "MAX_DIAGNOSTIC_FRAME_BYTES", 10):
            broker._emit_diagnostic("stop", RuntimeError("failure"), REQUEST_ID, "routes")
        diagnostic = json.loads(output.getvalue().splitlines()[-1])
        self.assertEqual("The network helper operation failed", diagnostic["message"])
        self.assertEqual([], diagnostic["stack"])

    def test_diagnostic_swallows_error_output_failure(self):
        output = mock.Mock()
        output.write.side_effect = OSError("pipe closed")
        broker = self.broker(output)
        broker._emit_diagnostic("stop", RuntimeError("failure"), REQUEST_ID, "routes")


class HelperStartWorkerTest(unittest.TestCase):
    def make_broker(self, start, stop):
        return helper.SessionBroker(
            1000, 1000, 0, io.StringIO(), error_output=io.StringIO(),
            start_handler=start, stop_handler=stop, persistent_recovery=False,
        )

    def run_worker(self, start, stop, pending=None, closing=False):
        broker = self.make_broker(start, stop)
        broker._closing = closing
        pending = pending or helper._PendingBrokerStart(REQUEST_ID, LEASE_ID)
        broker._pending[LEASE_ID] = pending
        broker._start_worker(REQUEST_ID, LEASE_ID, {"mode": "routes"}, pending)
        return broker, pending

    def test_worker_commits_valid_lease_and_handles_invalid_start_result(self):
        lease = helper.SessionBrokerLease({"ready": "READY"}, lambda: None)
        broker, _ = self.run_worker(lambda *_args: lease, lambda *_args: None)
        self.assertIs(broker._leases[LEASE_ID], lease)
        self.assertEqual({"requestId": REQUEST_ID, "ok": True, "result": {"ready": "READY"}},
                         json.loads(broker.output.getvalue()))

        stops = []
        broker, _ = self.run_worker(lambda *_args: object(), lambda *args: stops.append(args[2]))
        self.assertEqual([None], stops)
        self.assertEqual({}, broker._leases)
        self.assertFalse(json.loads(broker.output.getvalue())["ok"])

    def test_worker_cancellation_and_cleanup_failure_are_retryable(self):
        cleanup = []
        pending = helper._PendingBrokerStart(REQUEST_ID, LEASE_ID)
        pending.cancel_event.set()
        lease = helper.SessionBrokerLease({"ready": "READY"}, lambda: cleanup.append("lease"))
        broker, _ = self.run_worker(lambda *_args: lease,
                                    lambda _id, _uid, value: value.stop() if value else None,
                                    pending=pending)
        self.assertEqual(["lease"], cleanup)
        self.assertEqual("Start cancelled", json.loads(broker.output.getvalue())["error"])

        pending = helper._PendingBrokerStart(REQUEST_ID, LEASE_ID)
        pending.stop_request_ids.append("87654321-1234-4234-8234-123456789abc")
        broker, _ = self.run_worker(
            lambda *_args: object(), lambda *_args: (_ for _ in ()).throw(RuntimeError("stop failed")),
            pending=pending,
        )
        self.assertIn(LEASE_ID, broker._leases)
        responses = [json.loads(line) for line in broker.output.getvalue().splitlines()]
        self.assertEqual([False, False], [item["ok"] for item in responses])

    def test_worker_does_not_respond_after_broker_closes(self):
        lease = helper.SessionBrokerLease({}, lambda: None)
        broker, _ = self.run_worker(lambda *_args: lease, lambda *_args: None, closing=True)
        self.assertEqual("", broker.output.getvalue())
        self.assertEqual({}, broker._leases)


class HelperSingboxRunCleanupTest(unittest.TestCase):
    def start_lease(self, process):
        stack = mock.patch.multiple(
            helper,
            validate_installation=mock.DEFAULT,
            lease_lock=mock.DEFAULT,
            validate_singbox_run_leases=mock.DEFAULT,
            write_state=mock.DEFAULT,
            start_singbox_process=mock.DEFAULT,
            wait_for_singbox_process_privileges=mock.DEFAULT,
            monitor_managed_process=mock.DEFAULT,
        )
        patches = stack.start()
        patches["validate_singbox_run_leases"].return_value = {"uuid": POLICY_ID}
        patches["start_singbox_process"].return_value = process, 12
        patches["wait_for_singbox_process_privileges"].return_value = True
        patches["monitor_managed_process"].return_value = None
        self.addCleanup(stack.stop)
        return patches

    def request(self):
        return helper.validate_singbox_run_request(run_request(socks_config()))

    def test_cleanup_stops_process_and_removes_policy_state(self):
        process = mock.Mock(pid=42)
        process.poll.return_value = 0
        patches = self.start_lease(process)
        with mock.patch.object(helper, "terminate_started_process") as terminate, \
                mock.patch.object(helper, "cleanup_singbox_policy_tun") as cleanup:
            lease = helper.start_singbox_run_lease(LEASE_ID, 1000, 1000, self.request(), None)
            lease.stop()
        terminate.assert_called_once_with(process)
        cleanup.assert_called_once_with(POLICY_ID, 1000, LEASE_ID)
        patches["validate_installation"].assert_called_once_with(require_singbox=True)

    def test_cleanup_preserves_both_process_and_tun_failures(self):
        process = mock.Mock(pid=42)
        process.poll.return_value = 2
        self.start_lease(process)
        with mock.patch.object(helper, "terminate_started_process", side_effect=helper.HelperError("stop")), \
                mock.patch.object(helper, "cleanup_singbox_policy_tun", side_effect=RuntimeError("tun")):
            lease = helper.start_singbox_run_lease(LEASE_ID, 1000, 1000, self.request(), None)
            with self.assertRaisesRegex(helper.HelperError, "stop") as raised:
                lease.stop()
        self.assertIn("Policy TUN cleanup also failed", raised.exception.__notes__)
        self.assertIsInstance(raised.exception.__context__, RuntimeError)

    def test_start_failure_includes_captured_log_and_preserves_tun_cleanup_error(self):
        process = mock.Mock(pid=42)
        process.poll.return_value = 2
        capture = object.__new__(helper.BoundedSingboxLog)
        capture.diagnostic = mock.Mock(return_value="proxy authentication was rejected")
        process._ozero_log_capture = capture
        patches = self.start_lease(process)
        patches["wait_for_singbox_process_privileges"].return_value = False
        with mock.patch.object(helper, "terminate_started_process"), \
                mock.patch.object(helper, "cleanup_singbox_policy_tun", side_effect=RuntimeError("tun cleanup")), \
                self.assertRaisesRegex(helper.HelperError, "proxy authentication was rejected") as raised:
            helper.start_singbox_run_lease(LEASE_ID, 1000, 1000, self.request(), None)
        capture.diagnostic.assert_called_once()
        self.assertIn("Policy TUN cleanup also failed", raised.exception.__notes__)
        self.assertIsInstance(raised.exception.__context__, RuntimeError)


class HelperBrokerShutdownTest(unittest.TestCase):
    def broker(self, stop):
        return helper.SessionBroker(1000, 1000, 0, io.StringIO(), error_output=io.StringIO(),
                                    stop_handler=stop, persistent_recovery=False)

    def test_shutdown_leaves_leases_and_manifest_when_a_worker_is_still_running(self):
        pending = helper._PendingBrokerStart(REQUEST_ID, LEASE_ID)
        lease = helper.SessionBrokerLease({}, lambda: None)
        lease.monitor_thread = mock.Mock()
        worker = mock.Mock()
        worker.is_alive.return_value = True
        stop = mock.Mock()
        broker = self.broker(stop)
        broker._pending[LEASE_ID] = pending
        broker._workers.add(worker)
        broker._leases[LEASE_ID] = lease
        with mock.patch.object(broker, "_manifest_stopped") as manifest_stopped, \
                mock.patch.object(broker, "_remove_manifest") as remove_manifest:
            broker._close_owned_leases()
        self.assertTrue(pending.cancel_event.is_set())
        self.assertTrue(broker._cleanup_failed)
        self.assertIn(LEASE_ID, broker._leases)
        self.assertTrue(broker._closing)
        worker.join.assert_called_once_with(timeout=helper.MAX_WORKER_JOIN_SECONDS)
        worker.is_alive.assert_called_once_with()
        lease.monitor_thread.join.assert_not_called()
        stop.assert_not_called()
        manifest_stopped.assert_not_called()
        remove_manifest.assert_not_called()

    def test_shutdown_removes_successfully_stopped_leases_and_manifest(self):
        lease = helper.SessionBrokerLease({}, lambda: None)
        worker = mock.Mock()
        worker.is_alive.return_value = False
        broker = self.broker(lambda *_args: None)
        broker._leases[LEASE_ID] = lease
        broker._workers.add(worker)
        with mock.patch.object(broker, "_manifest_stopped"), \
                mock.patch.object(broker, "_remove_manifest") as remove_manifest:
            broker._close_owned_leases()
        self.assertNotIn(LEASE_ID, broker._leases)
        self.assertFalse(broker._cleanup_failed)
        remove_manifest.assert_called_once_with()


class HelperSingboxLogFrameTest(unittest.TestCase):
    def test_engine_log_frame_is_bounded_sanitized_and_write_errors_are_ignored(self):
        output = io.StringIO()
        with mock.patch.object(helper.sys, "stderr", output):
            helper.emit_singbox_log_frame("warn", "engine\nwarning")
            helper.emit_singbox_log_frame("warn", "")
        frame = json.loads(output.getvalue())
        self.assertEqual("engine warning", frame["message"])
        self.assertEqual(1, len(output.getvalue().splitlines()))

        with mock.patch.object(helper, "MAX_DIAGNOSTIC_FRAME_BYTES", 1), \
                mock.patch.object(helper.sys, "stderr") as stderr:
            helper.emit_singbox_log_frame("warn", "too long")
        stderr.write.assert_not_called()

        broken_output = mock.Mock()
        broken_output.write.side_effect = OSError("closed")
        with mock.patch.object(helper.sys, "stderr", broken_output):
            helper.emit_singbox_log_frame("warn", "warning")


class HelperBrokerStopFailureTest(unittest.TestCase):
    def test_shutdown_retains_manifest_and_lease_when_stop_handler_fails(self):
        def fail_stop(*_args):
            raise RuntimeError("cleanup failed")

        broker = helper.SessionBroker(1000, 1000, 0, io.StringIO(), error_output=io.StringIO(),
                                      stop_handler=fail_stop, persistent_recovery=False)
        lease = helper.SessionBrokerLease({}, lambda: None)
        broker._leases[LEASE_ID] = lease
        with mock.patch.object(broker, "_manifest_stopped") as manifest_stopped, \
                mock.patch.object(broker, "_remove_manifest") as remove_manifest:
            broker._close_owned_leases()
        self.assertTrue(broker._cleanup_failed)
        self.assertIn(LEASE_ID, broker._leases)
        manifest_stopped.assert_not_called()
        remove_manifest.assert_not_called()
        self.assertIn('"event":"diagnostic"', broker.error_output.getvalue())


if __name__ == "__main__":
    unittest.main()
