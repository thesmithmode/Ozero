import base64
import io
from types import SimpleNamespace
import unittest
from unittest import mock

from desktop.tests.helper_source_module import load_helper_with_sources
from desktop.tests.helper_source_module import pin_systemd_resolved_dns_backend


helper = load_helper_with_sources(module_name="helper_startup_boundaries")
LEASE_ID = "12345678-1234-4234-8234-123456789abc"


class TunnelStartupTest(unittest.TestCase):
    def setUp(self):
        pin_systemd_resolved_dns_backend(self, helper)

    def test_vanished_lease_does_not_hide_an_active_tunnel(self):
        for start in (helper.start_warp_lease, helper.start_fptn_tun, helper.start_urnetwork_tun):
            with self.subTest(start=start), mock.patch.object(helper.os.path, "lexists", return_value=False), \
                    mock.patch.object(helper, "lease_files", return_value=["gone", "active"]), \
                    mock.patch.object(helper, "read_state", side_effect=[None, {"uid": 1000}]) as read, \
                    mock.patch.object(helper, "write_state") as write:
                with self.assertRaisesRegex(helper.HelperError, "already active"):
                    start(LEASE_ID, 1000, 1000, {})
                self.assertEqual(read.call_args_list, [mock.call("gone"), mock.call("active")])
                write.assert_not_called()

    def test_policy_tun_collision_does_not_change_existing_state(self):
        for checks, message in (([True], "already exists"), ([False, True], "already in use")):
            with self.subTest(checks=checks), mock.patch.object(helper.os.path, "lexists", side_effect=checks), \
                    mock.patch.object(helper, "validate_singbox_parent_lease"), \
                    mock.patch.object(helper, "write_state") as write, mock.patch.object(helper, "run_ip") as run:
                with self.assertRaisesRegex(helper.HelperError, message):
                    helper.start_singbox_tun(LEASE_ID, 1000, 1000, {})
                write.assert_not_called()
                run.assert_not_called()

    def test_early_handshake_failure_does_not_query_peers(self):
        for cancelled, exit_code, message in ((True, None, "interrupted"), (False, 1, "exited")):
            process, cancel = mock.Mock(), mock.Mock()
            process.poll.return_value = exit_code
            cancel.is_set.return_value = cancelled
            with self.subTest(message=message), mock.patch.object(helper, "has_warp_peer_handshake") as query:
                with self.assertRaisesRegex(helper.HelperError, message):
                    helper.verify_warp_handshake("tun0", process, cancel)
                query.assert_not_called()

    def test_handshake_requires_successful_command_and_valid_peer_line(self):
        peer = base64.b64encode(bytes(32)) + b" 123\n"
        for code, output, expected in ((1, peer, False), (0, b"missing\n", False), (0, b"missing\n" + peer, True)):
            result = mock.Mock(returncode=code, stdout=output, stderr=b"")
            with self.subTest(code=code, output=output), mock.patch.object(helper.subprocess, "run", return_value=result):
                self.assertEqual(helper.has_warp_peer_handshake("tun0"), expected)

    def test_route_cancellation_does_not_journal_unattempted_operations(self):
        state = {"applied": []}
        with mock.patch.object(helper, "STOP_REQUESTED", True), \
                mock.patch.object(helper, "planned_route_operations", return_value=[{}]), \
                mock.patch.object(helper, "write_state") as write, mock.patch.object(helper, "add_route_operation") as add:
            with self.assertRaisesRegex(helper.HelperError, "interrupted"):
                helper.apply_warp_routes(state, {})
            self.assertEqual(state["applied"], [])
            write.assert_not_called()
            add.assert_not_called()

    def test_cleanup_reverts_only_applied_dns_on_surviving_interfaces(self):
        for applied, present in ((False, True), (True, False), (True, True)):
            state = {"interfaceName": "tun0", "uuid": LEASE_ID, "dnsApplied": applied}
            with self.subTest(applied=applied, present=present), mock.patch.multiple(
                helper, write_state=mock.DEFAULT, terminate_owned_process=mock.DEFAULT,
                rollback_warp_routes=mock.DEFAULT, revert_warp_dns=mock.DEFAULT, remove_awg_socket=mock.DEFAULT,
                restore_managed_vpns=mock.DEFAULT, remove_state=mock.DEFAULT,
            ) as calls, mock.patch.object(helper.os.path, "exists", return_value=present):
                helper.cleanup_warp_state(state)
                self.assertFalse(state["dnsApplied"])
                self.assertEqual(calls["revert_warp_dns"].call_args_list,
                                 [mock.call("tun0", None, None, LEASE_ID)] if applied else [])
                calls["remove_state"].assert_called_once_with(LEASE_ID)


class TunnelDiagnosticsTest(unittest.TestCase):
    def test_exit_without_status_or_diagnostics_has_no_empty_suffix(self):
        for capture in (None, mock.Mock()):
            if capture:
                capture.diagnostic.return_value = ""
            process = SimpleNamespace(poll=lambda: None, _ozero_stderr_capture=capture)
            with self.subTest(capture=capture):
                self.assertEqual(str(helper.tunnel_process_exit_error(process)),
                                 "The tunnel process exited before becoming ready")

    def test_empty_redaction_values_do_not_corrupt_diagnostics(self):
        process = SimpleNamespace(stderr=io.BytesIO(b"failure sample"))
        capture = helper.BoundedProcessStderr(process)
        self.assertEqual(capture.diagnostic(["", "sample"]), "failure [redacted]")

    def test_log_budget_resets_at_minute_boundary_and_retains_suppressed_line(self):
        process = SimpleNamespace(stderr=io.BytesIO(b"WARN first\nERROR skipped\nWARNING next\n"))
        with mock.patch.object(helper, "MAX_ENGINE_LOGS_PER_MINUTE", 1), \
                mock.patch.object(helper, "time") as clock, mock.patch.object(helper, "emit_singbox_log_frame") as emit:
            clock.monotonic.side_effect = [0, 1, 59, 60]
            capture = helper.BoundedSingboxLog(process)
            self.assertEqual(capture.diagnostic(), "WARN first ERROR skipped WARNING next")
            self.assertEqual(emit.call_args_list, [mock.call("WARN", "WARN first"), mock.call("WARN", "WARNING next")])
