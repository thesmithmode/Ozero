import contextlib
import copy
import importlib.machinery
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import threading
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_start_warp", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperStartWarpLeaseTest(unittest.TestCase):
    lease_id = "12345678-1234-1234-1234-123456789abc"

    def test_starts_process_configures_routes_and_journals_active_state(self):
        request = warp_request(consent_handover=True)
        process = mock.Mock(pid=4242)
        process.poll.return_value = None
        with self.prepared_start(request, process) as (writes, listeners):
            with mock.patch.object(
                helper,
                "validate_route_network_state",
                side_effect=self.record_handoff,
            ), mock.patch.object(
                helper,
                "apply_warp_routes",
                side_effect=lambda state, _plan: state.update(applied=[]),
            ) as apply_routes, mock.patch.object(helper, "apply_warp_dns") as apply_dns:
                started = helper.start_warp_lease(self.lease_id, 1000, 1000, request)

        self.assertEqual((process, 25), started)
        self.assertEqual("active", writes[-1]["phase"])
        self.assertEqual(4242, writes[-1]["pid"])
        self.assertEqual(25, writes[-1]["startTicks"])
        self.assertTrue(writes[-1]["dnsApplied"])
        self.assertEqual("tun0", writes[-1]["handoffConnections"][0]["device"])
        apply_routes.assert_called_once()
        apply_dns.assert_called_once_with("ozero123456789", ["1.1.1.1"])
        self.assertTrue(listeners[0].closed)

    def test_cancellation_before_tun_creation_cleans_the_starting_lease(self):
        request = warp_request()
        cancelled = threading.Event()
        cancelled.set()
        cleanup = mock.Mock()
        with self.prepared_start(request, mock.Mock(), cleanup=cleanup) as (writes, _):
            with self.assertRaisesRegex(helper.HelperError, "startup was cancelled"):
                helper.start_warp_lease(self.lease_id, 1000, 1000, request, cancelled)

        self.assertTrue(writes[0]["phase"] == "starting")
        cleanup.assert_called_once()

    def test_startup_failure_is_cleaned_and_incomplete_cleanup_is_reported(self):
        request = warp_request()
        cleanup = mock.Mock(side_effect=helper.HelperError("cleanup failed"))
        with self.prepared_start(request, mock.Mock(pid=4242), cleanup=cleanup):
            with mock.patch.object(helper, "configure_awg", side_effect=helper.HelperError("configuration failed")):
                with self.assertRaisesRegex(helper.WarpStartupCleanupError, "cleanup is incomplete") as raised:
                    helper.start_warp_lease(self.lease_id, 1000, 1000, request)
        cleanup.assert_called_once()

        broker = object.__new__(helper.SessionBroker)
        broker.error_output = io.StringIO()
        broker._error_lock = threading.Lock()
        broker._emit_diagnostic("start", raised.exception, mode="warp")
        frames = [json.loads(line) for line in broker.error_output.getvalue().splitlines()]
        self.assertEqual(["start", "stop"], [frame["operation"] for frame in frames])
        self.assertEqual(["configuration failed", "cleanup failed"], [frame["message"] for frame in frames])

    def test_egress_only_start_does_not_apply_system_dns(self):
        request = warp_request(egress_only=True)
        process = mock.Mock(pid=4242)
        process.poll.return_value = None
        with self.prepared_start(request, process) as (writes, _):
            with mock.patch.object(helper, "apply_warp_routes"), \
                    mock.patch.object(helper, "apply_warp_dns") as apply_dns, \
                    mock.patch.object(helper, "validate_route_network_state"), \
                    mock.patch.object(helper, "verify_warp_handshake"):
                helper.start_warp_lease(self.lease_id, 1000, 1000, request)
        apply_dns.assert_not_called()
        self.assertFalse(writes[-1]["dnsApplied"])
        self.assertEqual("active", writes[-1]["phase"])

    def test_rejects_an_existing_warp_interface_before_journaling(self):
        request = warp_request()
        with mock.patch.object(helper.os.path, "lexists", side_effect=(False, True)), \
                mock.patch.object(helper, "lease_files", return_value=[]), \
                mock.patch.object(helper, "write_state") as write_state:
            with self.assertRaisesRegex(helper.HelperError, "interface already exists"):
                helper.start_warp_lease(self.lease_id, 1000, 1000, request)
        write_state.assert_not_called()

    def prepared_start(self, request, process, cleanup=None):
        stack = contextlib.ExitStack()
        writes = []
        listeners = []

        class Listener:
            closed = False

            def bind(self, _path):
                return None

            def listen(self, _backlog):
                return None

            def close(self):
                self.closed = True

        def create_listener(*_arguments):
            listener = Listener()
            listeners.append(listener)
            return listener

        stack.enter_context(mock.patch.object(helper.os.path, "lexists", return_value=False))
        stack.enter_context(mock.patch.object(helper, "lease_files", return_value=[]))
        stack.enter_context(mock.patch.object(helper, "read_state", return_value=None))
        stack.enter_context(mock.patch.object(helper, "ensure_awg_uapi_directory"))
        stack.enter_context(mock.patch.object(helper, "ensure_no_route_lease"))
        stack.enter_context(mock.patch.object(helper, "write_state", side_effect=lambda state, create=False: writes.append(copy.deepcopy(state))))
        stack.enter_context(mock.patch.object(helper, "create_warp_tun", return_value=19))
        stack.enter_context(mock.patch.object(helper.socket, "socket", side_effect=create_listener))
        stack.enter_context(mock.patch.object(helper.os, "chmod"))
        stack.enter_context(mock.patch.object(helper.os, "set_inheritable"))
        stack.enter_context(mock.patch.object(helper.os, "close"))
        stack.enter_context(mock.patch.object(helper, "start_warp_process", return_value=(process, 25)))
        stack.enter_context(mock.patch.object(helper, "wait_for_warp_process_privileges", return_value=True))
        stack.enter_context(mock.patch.object(helper, "configure_awg"))
        stack.enter_context(mock.patch.object(helper, "run_ip"))
        stack.enter_context(mock.patch.object(helper, "active_interface", return_value=True))
        stack.enter_context(mock.patch.object(helper, "apply_warp_routes"))
        stack.enter_context(mock.patch.object(helper, "apply_warp_dns"))
        stack.enter_context(mock.patch.object(helper, "verify_warp_handshake"))
        stack.enter_context(mock.patch.object(helper, "cleanup_warp_state", side_effect=cleanup))
        stack.request = request
        stack.writes = writes
        stack.listeners = listeners
        return _PreparedStart(stack, writes, listeners)

    @staticmethod
    def record_handoff(_interface_name, allow_managed_vpn_handover, on_handoff):
        if allow_managed_vpn_handover:
            on_handoff({"uuid": "87654321-4321-4321-4321-cba987654321", "type": "vpn", "device": "tun0"})


class _PreparedStart:
    def __init__(self, stack, writes, listeners):
        self.stack = stack
        self.writes = writes
        self.listeners = listeners

    def __enter__(self):
        self.stack.__enter__()
        return self.writes, self.listeners

    def __exit__(self, *exception):
        return self.stack.__exit__(*exception)


def warp_request(egress_only=False, consent_handover=False):
    return {
        "interfaceName": "ozero123456789",
        "plan": {
            "mtu": 1280,
            "addresses": ["10.64.0.2/32"],
            "egressOnly": egress_only,
        },
        "dnsServers": ["1.1.1.1"],
        "consentHandover": consent_handover,
        "profile": "[Interface]\nPrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=\n",
    }


if __name__ == "__main__":
    unittest.main()
