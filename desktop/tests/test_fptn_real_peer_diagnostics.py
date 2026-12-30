"""Safe failure classification for the real upstream FPTN smoke test."""
import importlib.util
from pathlib import Path
import unittest
from unittest.mock import Mock

SOURCE = Path(__file__).with_name("native") / "fptn/real_peer_smoke.py"
SPEC = importlib.util.spec_from_file_location("fptn_real_peer_lab", SOURCE)
lab = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(lab)


class FptnRealPeerDiagnosticsTest(unittest.TestCase):
    def test_terminal_failure_reports_elapsed_time_without_event_contents(self):
        event = {"event": "ERROR", "code": 7, "message": "secret-endpoint-key"}
        self.assertEqual(
            lab.handshake_failure(event, Mock(poll=Mock(return_value=None)), elapsed=2.8),
            "FPTN handshake failed (code 7; upstream running; elapsed 2s)",
        )

    def test_terminal_failure_distinguishes_live_and_exited_upstream(self):
        event = {"event": "ERROR", "code": 7}
        self.assertEqual(lab.handshake_failure(event, Mock(poll=Mock(return_value=None))),
                         "FPTN handshake failed (code 7; upstream running)")
        self.assertEqual(lab.handshake_failure(event, Mock(poll=Mock(return_value=1))),
                         "FPTN handshake failed (code 7; upstream exited)")

    def test_untrusted_event_fields_are_never_included(self):
        event = {"event": "secret-event", "code": "secret-code", "message": "secret-endpoint-key"}
        message = lab.handshake_failure(event, Mock(poll=Mock(return_value=None)))
        self.assertEqual(message, "FPTN handshake failed (code unknown; upstream running)")
        self.assertNotIn("secret", message)

    def test_known_termination_stages_and_untrusted_messages(self):
        server = Mock(poll=Mock(return_value=None))
        for detail, stage in (
            ("FPTN authentication was not accepted", "authentication not accepted"),
            ("FPTN stopped before the connection became ready", "stopped before ready"),
        ):
            with self.subTest(detail=detail):
                self.assertEqual(
                    lab.handshake_failure({"event": "ERROR", "code": 7, "message": detail}, server),
                    f"FPTN handshake failed (code 7; upstream running; {stage})",
                )
        for detail in ("secret-endpoint-key", ["FPTN stopped before the connection became ready"]):
            with self.subTest(detail=detail):
                self.assertEqual(
                    lab.handshake_failure({"event": "ERROR", "code": 7, "message": detail}, server),
                    "FPTN handshake failed (code 7; upstream running)",
                )
        self.assertEqual(
            lab.handshake_failure({"event": "ERROR", "code": 3,
                                   "message": "FPTN stopped before the connection became ready"}, server),
            "FPTN handshake failed (code 3; upstream running)",
        )
