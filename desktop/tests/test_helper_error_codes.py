import importlib.machinery
import importlib.util
import subprocess
import sys
import time
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_error_codes", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperFailureCodeTest(unittest.TestCase):
    def payload(self, failure):
        broker = helper.SessionBroker
        return broker._safe_error_payload(broker._safe_failure_message(failure), failure)

    def test_common_failures_get_specific_codes(self):
        cases = {
            "Another Ozero tunnel session is already active": ("SESSION_ACTIVE", {}),
            "The network helper session is at capacity": ("SESSION_ACTIVE", {}),
            "The requested WARP interface already exists": ("STALE_SESSION", {}),
            "The requested AmneziaWG UAPI socket already exists": ("STALE_SESSION", {}),
            "The tunnel process did not stop": ("STALE_SESSION", {}),
            "A required system component is not trusted": ("SYSTEM_COMPONENT_UNTRUSTED", {}),
            "A required system directory is unavailable": ("SYSTEM_DIRECTORY_UNAVAILABLE", {}),
            "The installed helper path is invalid": ("INSTALLATION_INVALID", {}),
            "The pinned HEV runtime checksum does not match": ("INSTALLATION_INVALID", {}),
            "The packaged ByeDPI runtime is not trusted": ("INSTALLATION_INVALID", {}),
            "The WARP peer did not complete a handshake": ("WARP_HANDSHAKE_TIMEOUT", {}),
            "The pinned AmneziaWG runtime could not be started": ("ENGINE_START_FAILED", {"engine": "warp"}),
            "The AmneziaWG process exited during startup: ERROR: bind failed": ("ENGINE_START_FAILED", {"engine": "warp"}),
            "The packaged sing-box runtime could not be started": ("ENGINE_START_FAILED", {"engine": "sing-box"}),
            "sing-box exited before its identity could be verified: FATAL x": ("ENGINE_START_FAILED", {"engine": "sing-box"}),
            "The pinned HEV runtime could not be started": ("ENGINE_START_FAILED", {"engine": "hev"}),
            "The ByeDPI listener could not be verified": ("ENGINE_START_FAILED", {"engine": "byedpi"}),
            "The tunnel process did not become ready": ("ENGINE_START_FAILED", {"engine": "tunnel"}),
            "The recognized NetworkManager VPN could not be disconnected": ("VPN_HANDOVER_FAILED", {}),
            "The systemd WireGuard VPN could not be restored": ("VPN_HANDOVER_FAILED", {}),
            "A network operation failed": ("ROUTE_SETUP_FAILED", {}),
            "Something nobody classified": ("HELPER_FAILED", {}),
            "An active Ozero HEV tunnel is required before routes can be installed": ("TUN_UNAVAILABLE", {}),
            "The tunnel interface is unavailable": ("TUN_UNAVAILABLE", {}),
            "Network rules could not be inspected": ("ROUTES_UNAVAILABLE", {}),
            "The route lease state could not be removed": ("STATE_UNAVAILABLE", {}),
            "The HEV runtime configuration could not be created": ("STATE_UNAVAILABLE", {}),
            "System DNS does not use the VPN resolver": ("DNS_SETUP_FAILED", {}),
        }
        for message, expected in cases.items():
            with self.subTest(message=message):
                self.assertEqual(expected, self.payload(helper.HelperError(message)))

    def test_raw_failure_text_never_reaches_the_response_message(self):
        failure = helper.HelperError("The AmneziaWG process exited during startup: secret-ish detail")
        self.assertEqual(helper.SessionBroker.ERROR_MESSAGE, helper.SessionBroker._safe_failure_message(failure))

    def test_dns_redirect_failure_has_its_own_code(self):
        self.assertEqual(("DNS_REDIRECT_FAILED", {}), self.payload(helper.DnsRedirectError("nft exited")))

    def test_missing_nft_during_legacy_inspection_has_dependency_code(self):
        failure = helper.MissingHelperDependency("nft is unavailable; legacy DNS redirect cannot be inspected")
        self.assertEqual(("DEPENDENCY_MISSING", {"dependency": "nftables"}), self.payload(failure))

    def test_non_helper_failures_stay_generic(self):
        self.assertEqual(("HELPER_FAILED", {}), self.payload(ValueError("A network operation failed")))


class EngineLogCaptureTest(unittest.TestCase):
    def test_real_runtime_output_is_forwarded_with_its_component_and_kept_for_diagnostics(self):
        process = subprocess.Popen(
            [sys.executable, "-c", "import sys; print('listening on 127.0.0.1:1080'); print('ERROR: bind failed', file=sys.stderr); print('FATAL: gone', file=sys.stderr); print(); print('WARNING: slow')"],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        )
        with mock.patch.object(helper, "emit_singbox_log_frame") as emit:
            capture = helper.attach_engine_log(process, "byedpi")
            process.wait(timeout=10)
            detail = helper.engine_log_detail(process)
        self.assertIs(capture, process._ozero_log_capture)
        self.assertIn("listening on 127.0.0.1:1080", detail)
        self.assertIn("ERROR: bind failed", detail)
        self.assertIn(mock.call("WARN", "listening on 127.0.0.1:1080", "byedpi"), emit.call_args_list)
        self.assertIn(mock.call("ERROR", "ERROR: bind failed", "byedpi"), emit.call_args_list)
        self.assertIn(mock.call("ERROR", "FATAL: gone", "byedpi"), emit.call_args_list)
        self.assertIn(mock.call("WARN", "WARNING: slow", "byedpi"), emit.call_args_list)
        self.assertEqual(4, emit.call_count)

    def test_launch_doubles_without_os_streams_are_not_drained(self):
        process = SimpleNamespace(stdout=mock.MagicMock())
        self.assertIsNone(helper.attach_engine_log(process, "amneziawg"))
        self.assertEqual("", helper.engine_log_detail(process))
        self.assertIsNone(helper.attach_engine_log(SimpleNamespace(), "amneziawg"))

    def test_component_reaches_the_engine_log_frame(self):
        with mock.patch.object(helper.sys, "stderr") as stderr:
            helper.emit_singbox_log_frame("WARN", "hello", "amneziawg")
        written = stderr.write.call_args.args[0]
        self.assertIn('"component":"amneziawg"', written)


class AwgSetconfDiagnosticTest(unittest.TestCase):
    def test_setconf_error_text_is_kept_when_the_uapi_never_becomes_ready(self):
        running = SimpleNamespace(poll=lambda: None)
        result = SimpleNamespace(returncode=1, stderr=b"Unable to modify interface: Protocol not supported\n")
        clock = iter([0.0, 0.0, 999.0])
        with (
            mock.patch.object(helper.subprocess, "run", return_value=result),
            mock.patch.object(helper.time, "monotonic", side_effect=lambda: next(clock)),
            mock.patch.object(helper.time, "sleep"),
        ):
            with self.assertRaises(helper.HelperError) as raised:
                helper.configure_awg("awg0", "profile", running)
        self.assertIn("awg setconf: Unable to modify interface: Protocol not supported", str(raised.exception))

    def test_exit_during_startup_includes_runtime_output(self):
        exited = SimpleNamespace(poll=lambda: 1)
        with mock.patch.object(helper, "engine_log_detail", return_value="ERROR: TUN busy"):
            with self.assertRaisesRegex(helper.HelperError, "exited during startup: ERROR: TUN busy"):
                helper.configure_awg("awg0", "profile", exited)


if __name__ == "__main__":
    unittest.main()
