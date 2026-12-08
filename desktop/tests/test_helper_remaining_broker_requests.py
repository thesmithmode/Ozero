import importlib.machinery
import importlib.util
import io
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_broker_requests", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)
REQUEST_ID = "12345678-1234-4234-8234-123456789abc"
LEASE_ID = "01234567-89ab-cdef-0123-456789abcdef"


class HelperBrokerRequestValidationTest(unittest.TestCase):
    def broker(self):
        return helper.SessionBroker(1000, 1000, 0, io.StringIO(), error_output=io.StringIO(),
                                    persistent_recovery=False)

    def request(self, **overrides):
        value = {"requestId": REQUEST_ID, "operation": "start", "leaseId": LEASE_ID,
                 "payload": {"mode": "routes"}}
        value.update(overrides)
        return value

    def test_non_object_or_invalid_request_ids_are_ignored_without_response(self):
        broker = self.broker()
        self.assertFalse(broker._handle_request(None))
        self.assertFalse(broker._handle_request(self.request(requestId="bad")))
        self.assertEqual("", broker.output.getvalue())

    def test_invalid_schema_operations_and_stop_payloads_return_bounded_failures(self):
        broker = self.broker()
        invalid = (
            self.request(extra=True),
            self.request(operation="exec"),
            self.request(operation="stop", payload={"unexpected": True}),
            self.request(payload="not-an-object"),
        )
        for request in invalid:
            with self.subTest(request=request):
                self.assertTrue(broker._handle_request(request))
        self.assertEqual(4, broker.output.getvalue().count('"ok":false'))

    def test_start_validation_and_stop_dispatch_use_the_broker_handlers(self):
        broker = self.broker()
        with mock.patch.object(broker, "start_validator", side_effect=helper.HelperError("invalid payload")), \
                mock.patch.object(broker, "_handle_start") as start:
            self.assertTrue(broker._handle_request(self.request()))
        start.assert_not_called()

        stop = self.request(operation="stop", payload=None)
        with mock.patch.object(broker, "_handle_stop") as handle_stop:
            self.assertTrue(broker._handle_request(stop))
        handle_stop.assert_called_once_with(REQUEST_ID, LEASE_ID)


if __name__ == "__main__":
    unittest.main()
