import io
import json
import threading
import unittest
from unittest import mock

from desktop.tests.helper_source_module import load_helper_with_sources


helper = load_helper_with_sources(module_name="helper_broker_cleanup_retry")
LEASE_ID = "01234567-89ab-cdef-0123-456789abcdef"
START_ID = "12345678-1234-4234-8234-123456789abc"
STOP_ID = "87654321-1234-4234-8234-123456789abc"


class BrokerCleanupRetryTest(unittest.TestCase):
    def test_pending_yield_relinquishes_before_cancelled_start_cleanup(self):
        events = []
        lease = helper.SessionBrokerLease({}, lambda: None)
        broker = helper.SessionBroker(
            1000, 1000, 0, io.StringIO(), error_output=io.StringIO(),
            start_handler=lambda *_args: lease,
            stop_handler=lambda *_args: events.append("stop"), persistent_recovery=False,
        )
        pending = helper._PendingBrokerStart(START_ID, LEASE_ID)
        broker._pending[LEASE_ID] = pending
        broker._handle_stop(STOP_ID, LEASE_ID, yield_to_other_vpn=True)
        with mock.patch.object(helper, "relinquish_handoff", side_effect=lambda *_args: events.append("yield")), \
                mock.patch.object(broker, "_manifest_stopped"):
            broker._start_worker(START_ID, LEASE_ID, {"mode": "routes"}, pending)
        self.assertEqual(["yield", "stop"], events)
        responses = [json.loads(line) for line in broker.output.getvalue().splitlines()]
        self.assertEqual([(START_ID, False), (STOP_ID, True)], [(r["requestId"], r["ok"]) for r in responses])

    def test_late_yield_is_rejected_when_cleanup_has_started(self):
        broker = helper.SessionBroker(1000, 1000, 0, io.StringIO(), persistent_recovery=False)
        pending = helper._PendingBrokerStart(START_ID, LEASE_ID)
        pending.finalizing = True
        broker._pending[LEASE_ID] = pending
        broker._handle_stop(STOP_ID, LEASE_ID, yield_to_other_vpn=True)
        self.assertFalse(json.loads(broker.output.getvalue())["ok"])
        self.assertEqual([], pending.stop_request_ids)
        broker._pending.clear()
        broker._stopping.add(LEASE_ID)
        broker._stop_waiters[LEASE_ID] = [START_ID]
        broker._handle_stop(STOP_ID, LEASE_ID, yield_to_other_vpn=True)
        self.assertFalse(json.loads(broker.output.getvalue().splitlines()[-1])["ok"])
        self.assertEqual([START_ID], broker._stop_waiters[LEASE_ID])

    def test_startup_rollback_honors_queued_yield_and_rejects_late_yield(self):
        broker = helper.SessionBroker(1000, 1000, 0, io.StringIO(), persistent_recovery=False)
        with mock.patch.object(broker, "_track_worker", return_value=mock.Mock()):
            broker._handle_start(START_ID, LEASE_ID, {"mode": "routes"})
        pending = broker._pending[LEASE_ID]
        broker._handle_stop(STOP_ID, LEASE_ID, yield_to_other_vpn=True)
        state = {"handoffConnections": [{"id": "prior"}]}
        with mock.patch.object(helper, "write_state") as write:
            helper.prepare_start_handoff_rollback(state, pending.cancel_event)
        self.assertEqual([], state["handoffConnections"])
        write.assert_called_once_with(state)
        self.assertTrue(pending.finalizing)

        broker._handle_stop(START_ID, LEASE_ID, yield_to_other_vpn=True)
        self.assertFalse(json.loads(broker.output.getvalue().splitlines()[-1])["ok"])
        self.assertEqual([STOP_ID], pending.stop_request_ids)

    def test_blocked_start_response_does_not_hold_state_lock_and_orders_stop(self):
        entered = threading.Event()
        release = threading.Event()
        stopped = threading.Event()

        class BlockingOutput(io.StringIO):
            def write(self, text):
                if '"requestId":"' + START_ID + '"' in text:
                    entered.set()
                    if not release.wait(2):
                        raise OSError("blocked output")
                return super().write(text)

        output = BlockingOutput()
        lease = helper.SessionBrokerLease({}, stopped.set)
        broker = helper.SessionBroker(
            1000, 1000, 0, output, error_output=io.StringIO(),
            start_handler=lambda *_args: lease,
            stop_handler=lambda _id, _uid, value: value.stop(), persistent_recovery=False,
        )
        pending = helper._PendingBrokerStart(START_ID, LEASE_ID)
        broker._pending[LEASE_ID] = pending
        worker = threading.Thread(target=broker._start_worker, args=(START_ID, LEASE_ID, {"mode": "routes"}, pending))
        worker.start()
        try:
            self.assertTrue(entered.wait(2))
            broker._handle_stop(STOP_ID, LEASE_ID)
            self.assertTrue(stopped.wait(2))
        finally:
            release.set()
            worker.join(2)
            for thread in list(broker._workers):
                thread.join(2)
        responses = [json.loads(line) for line in output.getvalue().splitlines()]
        self.assertEqual([(START_ID, True), (STOP_ID, True)], [(r["requestId"], r["ok"]) for r in responses])

    def test_failed_start_response_retains_published_lease_for_cleanup(self):
        class FailedOutput(io.StringIO):
            def write(self, _text):
                raise OSError("pipe closed")

        lease = helper.SessionBrokerLease({}, lambda: None)
        broker = helper.SessionBroker(
            1000, 1000, 0, FailedOutput(), error_output=io.StringIO(),
            start_handler=lambda *_args: lease, persistent_recovery=False,
        )
        pending = helper._PendingBrokerStart(START_ID, LEASE_ID)
        broker._pending[LEASE_ID] = pending
        broker._start_worker(START_ID, LEASE_ID, {"mode": "routes"}, pending)
        self.assertIs(broker._leases[LEASE_ID], lease)
        self.assertTrue(broker._cleanup_failed)
        self.assertNotIn(LEASE_ID, broker._pending)

    def test_failed_stop_response_keeps_completed_cleanup_and_reports_failure(self):
        class FailedOutput(io.StringIO):
            def write(self, _text):
                raise OSError("pipe closed")

        lease = helper.SessionBrokerLease({}, lambda: None)
        broker = helper.SessionBroker(
            1000, 1000, 0, FailedOutput(), error_output=io.StringIO(),
            stop_handler=lambda _id, _uid, value: value.stop(), persistent_recovery=False,
        )
        broker._leases[LEASE_ID] = lease
        broker._stopping.add(LEASE_ID)
        broker._stop_waiters[LEASE_ID] = [STOP_ID]
        broker._stop_worker(STOP_ID, LEASE_ID, lease)
        self.assertNotIn(LEASE_ID, broker._leases)
        self.assertTrue(broker._cleanup_failed)

    def test_explicit_yield_also_relinquishes_an_orphaned_lease(self):
        stop = mock.Mock()
        broker = helper.SessionBroker(
            1000, 1000, 0, io.StringIO(), error_output=io.StringIO(),
            stop_handler=stop, persistent_recovery=False,
        )
        with (
            mock.patch.object(helper, "relinquish_handoff") as relinquish,
            mock.patch.object(broker, "_manifest_stopped"),
        ):
            broker._stop_worker(STOP_ID, LEASE_ID, None, yield_to_other_vpn=True)
        relinquish.assert_called_once_with(LEASE_ID, 1000)
        stop.assert_called_once_with(LEASE_ID, 1000, None)

    def test_cancelled_start_retains_lease_until_stop_retry_succeeds(self):
        cleanup = mock.Mock(side_effect=[helper.HelperError("stop failed"), None])
        lease = helper.SessionBrokerLease({"ready": "READY"}, cleanup)
        pending = helper._PendingBrokerStart(START_ID, LEASE_ID)
        pending.cancel_event.set()
        pending.stop_request_ids.append(STOP_ID)
        stop = mock.Mock(side_effect=lambda _id, _uid, value: value.stop())
        broker = helper.SessionBroker(
            1000, 1000, 0, io.StringIO(), error_output=io.StringIO(),
            start_handler=lambda *_args: lease, stop_handler=stop, persistent_recovery=False,
        )
        broker._pending[LEASE_ID] = pending

        broker._start_worker(START_ID, LEASE_ID, {"mode": "routes"}, pending)

        self.assertIs(broker._leases[LEASE_ID], lease)
        self.assertNotIn(LEASE_ID, broker._pending)
        self.assertFalse(lease._stopped)
        responses = [json.loads(line) for line in broker.output.getvalue().splitlines()]
        self.assertEqual([(r["requestId"], r["ok"]) for r in responses], [(START_ID, False), (STOP_ID, False)])

        with mock.patch.object(broker, "_manifest_stopped") as manifest_stopped:
            broker._stop_worker(STOP_ID, LEASE_ID, broker._leases[LEASE_ID])

        self.assertNotIn(LEASE_ID, broker._leases)
        self.assertTrue(lease._stopped)
        self.assertEqual(cleanup.call_count, 2)
        self.assertEqual(stop.call_args_list, [mock.call(LEASE_ID, 1000, lease)] * 2)
        manifest_stopped.assert_called_once_with(LEASE_ID)
        response = json.loads(broker.output.getvalue().splitlines()[-1])
        self.assertEqual((response["requestId"], response["ok"]), (STOP_ID, True))
