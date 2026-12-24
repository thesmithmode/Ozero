import contextlib
import importlib.machinery
import importlib.util
from pathlib import Path
import threading
import types
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_start_session", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


LEASE_ID = "12345678-1234-4234-8234-123456789abc"


def relay():
    return types.SimpleNamespace(port=1099, token="ephemeral", close=mock.Mock(), monitor=mock.Mock())


class HelperStartSessionLeaseTest(unittest.TestCase):
    def setUp(self):
        # The original session-mode dispatch cases run with an idle root
        # journal; guarded admission has its own ownership regression suite.
        for patcher in (mock.patch.object(helper, "lease_files", return_value=[]),
                        mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext())):
            patcher.start()
            self.addCleanup(patcher.stop)

    def test_route_cancelled_while_waiting_for_lock_does_not_start_preflight(self):
        cancelled = threading.Event()

        @contextlib.contextmanager
        def delayed_lock():
            cancelled.set()
            yield

        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper, "lease_lock", side_effect=delayed_lock), \
                mock.patch.object(helper, "ensure_no_route_lease") as preflight, \
                self.assertRaisesRegex(helper.HelperError, "interrupted"):
            helper.start_session_lease(LEASE_ID, 1000, 1000, {"mode": "routes"}, cancelled, None)
        preflight.assert_not_called()

    def start(self, mode, request=None):
        return helper.start_session_lease(
            LEASE_ID, 1000, 1000, request or {"mode": mode}, threading.Event(), mock.Mock(),
        )

    def test_route_family_modes_start_under_the_lease_lock(self):
        starts = (
            ("routes", "start_routes"),
            ("fptn-tun", "start_fptn_tun"),
            ("urnetwork-tun", "start_urnetwork_tun"),
            ("singbox-tun", "start_singbox_tun"),
        )
        for mode, function_name in starts:
            with self.subTest(mode=mode), \
                    mock.patch.object(helper, "STOP_REQUESTED", False), \
                    mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                    mock.patch.object(helper, function_name) as start:
                lease = self.start(mode)
            self.assertEqual({}, lease.result)
            start.assert_called_once()

    def test_singbox_run_delegates_to_its_runtime_lease(self):
        expected = object()
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper, "start_singbox_run_lease", return_value=expected) as start:
            self.assertIs(expected, self.start("singbox-run"))
        self.assertEqual(LEASE_ID, start.call_args.args[0])

    def test_tgwss_underlay_returns_ephemeral_relay_and_warp_handover_cleans_both_resources(self):
        tunnel_relay = relay()
        request = {"mode": "tgwss-underlay", "socketMark": helper.FWMARK}
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper, "TgwssRelaySession", return_value=tunnel_relay):
            lease = self.start("tgwss-underlay", request)
        self.assertEqual({"ready": "READY", "port": 1099, "token": "ephemeral"}, lease.result)
        lease._cleanup()
        tunnel_relay.close.assert_called_once_with()

        tunnel_relay = relay()
        request = {
            "mode": "tgwss-warp-egress",
            "socketMark": helper.TGWSS_FWMARK,
            "parentLeaseId": LEASE_ID,
            "interfaceName": "ozero-awg0",
        }
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                mock.patch.object(helper, "start_tgwss_underlay_routes", return_value={"interfaceName": "ozero-awg0", "linkIndex": 42}) as start_routes, \
                mock.patch.object(helper, "TgwssRelaySession", return_value=tunnel_relay), \
                mock.patch.object(helper, "stop_owned_lease") as stop_routes:
            lease = self.start("tgwss-warp-egress", request)
            lease._cleanup()
        start_routes.assert_called_once_with(LEASE_ID, 1000, LEASE_ID, "ozero-awg0")
        tunnel_relay.close.assert_called_once_with()
        stop_routes.assert_called_once_with(LEASE_ID, 1000)

    def test_tgwss_warp_cleanup_attempts_route_stop_after_relay_close_failure(self):
        tunnel_relay = relay()
        tunnel_relay.close.side_effect = helper.HelperError("relay close failed")
        request = {
            "mode": "tgwss-warp-egress",
            "socketMark": helper.TGWSS_FWMARK,
            "parentLeaseId": LEASE_ID,
            "interfaceName": "ozero-awg0",
        }
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                mock.patch.object(helper, "start_tgwss_underlay_routes", return_value={"interfaceName": "ozero-awg0", "linkIndex": 42}), \
                mock.patch.object(helper, "TgwssRelaySession", return_value=tunnel_relay), \
                mock.patch.object(helper, "stop_owned_lease", side_effect=helper.HelperError("route stop failed")) as stop:
            lease = self.start("tgwss-warp-egress", request)
            with self.assertRaisesRegex(helper.HelperError, "relay close failed") as raised:
                lease._cleanup()
        tunnel_relay.close.assert_called_once_with()
        stop.assert_called_once_with(LEASE_ID, 1000)
        self.assertTrue(getattr(raised.exception, "__notes__", []))
        self.assertIsInstance(raised.exception.__context__, helper.HelperError)

    def test_tgwss_start_rollback_preserves_start_error_when_route_cleanup_fails(self):
        request = {
            "mode": "tgwss-warp-egress",
            "socketMark": helper.TGWSS_FWMARK,
            "parentLeaseId": LEASE_ID,
            "interfaceName": "ozero-awg0",
        }
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                mock.patch.object(helper, "start_tgwss_underlay_routes", return_value={"interfaceName": "ozero-awg0", "linkIndex": 42}), \
                mock.patch.object(helper, "TgwssRelaySession", side_effect=helper.HelperError("relay start failed")), \
                mock.patch.object(helper, "stop_owned_lease", side_effect=helper.HelperError("route cleanup failed")) as stop, \
                self.assertRaisesRegex(helper.HelperError, "relay start failed") as raised:
            self.start("tgwss-warp-egress", request)
        stop.assert_called_once_with(LEASE_ID, 1000)
        self.assertTrue(getattr(raised.exception, "__notes__", []))

    def test_warp_start_validates_runtime_and_registers_process_monitor(self):
        process = mock.Mock(pid=42)
        request = {"mode": "warp"}
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper, "validate_installation") as installation, \
                mock.patch.object(helper, "validate_warp_runtime") as runtime, \
                mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                mock.patch.object(helper, "start_warp_lease", return_value=(process, 12)) as start, \
                mock.patch.object(helper, "monitor_managed_process", return_value=mock.sentinel.monitor):
            lease = self.start("warp", request)
        self.assertEqual({"ready": "READY"}, lease.result)
        installation.assert_called_once_with(require_warp=True)
        runtime.assert_called_once_with()
        self.assertEqual(request, start.call_args.args[3])

    def test_bydpi_and_hev_start_paths_wait_for_ready_state(self):
        process = mock.Mock(pid=42)
        request = {"mode": "byedpi", "listenPort": 1080}
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper, "validate_installation") as installation, \
                mock.patch.object(helper, "validate_bydpi_binary") as binary, \
                mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                mock.patch.object(helper, "create_bydpi_lease", return_value=(process, 12)), \
                mock.patch.object(helper, "wait_for_managed_process_ready", return_value="READY 42") as wait, \
                mock.patch.object(helper, "monitor_managed_process", return_value=mock.sentinel.monitor):
            lease = self.start("byedpi", request)
        self.assertEqual({"ready": "READY 42", "pid": 42}, lease.result)
        installation.assert_called_once_with(require_bydpi=True)
        binary.assert_called_once_with()
        self.assertEqual(1080, wait.call_args.args[6])

        request = {"mode": "hev", "runtimeSha256": "a" * 64, "interfaceName": "ozero0"}
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper, "validate_installation") as installation, \
                mock.patch.object(helper, "validate_hev_binary") as binary, \
                mock.patch.object(helper, "validate_hev_signal_stack_preflight") as preflight, \
                mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                mock.patch.object(helper, "create_hev_lease", return_value=(process, 12)), \
                mock.patch.object(helper, "wait_for_managed_process_ready", return_value="READY") as wait, \
                mock.patch.object(helper, "monitor_managed_process", return_value=mock.sentinel.monitor):
            lease = self.start("hev", request)
        self.assertEqual({"ready": "READY"}, lease.result)
        installation.assert_called_once_with(require_hev=True)
        binary.assert_called_once_with("a" * 64)
        preflight.assert_called_once_with()
        self.assertEqual("ozero0", wait.call_args.args[6])

    def test_start_cancellation_unsupported_mode_and_failed_ready_check_are_reported(self):
        cancelled = threading.Event()
        cancelled.set()
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                self.assertRaisesRegex(helper.HelperError, "Start cancelled"):
            helper.start_session_lease(LEASE_ID, 1000, 1000, {"mode": "routes"}, cancelled, mock.Mock())
        with mock.patch.object(helper, "STOP_REQUESTED", True), \
                self.assertRaisesRegex(helper.HelperError, "Start cancelled"):
            self.start("routes")
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                self.assertRaisesRegex(helper.HelperError, "Request mode is unsupported"):
            self.start("unsupported")

        process = mock.Mock(pid=42)
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper, "validate_installation"), \
                mock.patch.object(helper, "validate_bydpi_binary"), \
                mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()), \
                mock.patch.object(helper, "create_bydpi_lease", return_value=(process, 12)), \
                mock.patch.object(helper, "wait_for_managed_process_ready", side_effect=helper.HelperError("not ready")), \
                mock.patch.object(helper, "cleanup_failed_managed_start") as cleanup, \
                self.assertRaisesRegex(helper.HelperError, "not ready"):
            self.start("byedpi", {"mode": "byedpi", "listenPort": 1080})
        cleanup.assert_called_once_with(LEASE_ID, 1000, "byedpi", process, 12)


if __name__ == "__main__":
    unittest.main()
