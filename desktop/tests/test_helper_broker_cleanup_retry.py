import io
import json
import unittest
from unittest import mock

from desktop.tests.helper_source_module import load_helper_with_sources


helper = load_helper_with_sources(module_name="helper_broker_cleanup_retry")
LEASE_ID = "01234567-89ab-cdef-0123-456789abcdef"
START_ID = "12345678-1234-4234-8234-123456789abc"
STOP_ID = "87654321-1234-4234-8234-123456789abc"


class BrokerCleanupRetryTest(unittest.TestCase):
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
