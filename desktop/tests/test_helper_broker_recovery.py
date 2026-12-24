import unittest
from unittest import mock

from desktop.tests.helper_source_module import load_helper_with_sources


helper = load_helper_with_sources(module_name="helper_broker_recovery")
LEASE_ID = "12345678-1234-4234-8234-123456789abc"


class BrokerRecoveryTest(unittest.TestCase):
    def test_scans_ignore_unrelated_files_and_concurrently_removed_brokers(self):
        names = ["broker-12.json", LEASE_ID + ".json", "broker-13.json", "broker-0.json", "lock"]
        manifest = {"pid": 13}
        with mock.patch.object(helper, "ensure_state_directory"), \
                mock.patch.object(helper.os, "listdir", return_value=names), \
                mock.patch.object(helper, "read_broker_manifest", side_effect=[None, manifest]) as read:
            self.assertEqual(helper.lease_files(), [LEASE_ID])
            self.assertEqual(helper.read_broker_manifests(), [manifest])
            self.assertEqual(read.call_args_list, [mock.call(12), mock.call(13)])

    def test_invalid_broker_pid_cannot_identify_a_manifest(self):
        for pid in (True, 1, -1, "12"):
            with self.subTest(pid=pid), self.assertRaisesRegex(helper.HelperError, "identity is invalid"):
                helper.broker_manifest_path(pid)

    def test_live_broker_keeps_its_manifest_and_leases(self):
        manifest = {"pid": 13, "startTicks": 42, "uid": 1000, "leaseIds": [LEASE_ID]}
        with mock.patch.object(helper, "read_broker_manifests", return_value=[manifest]), \
                mock.patch.object(helper, "proc_start_ticks", return_value=42), \
                mock.patch.object(helper, "stop_owned_lease") as stop, \
                mock.patch.object(helper.os, "unlink") as unlink, mock.patch.object(helper, "fsync_state_directory"):
            helper.recover_orphaned_broker_manifests()
            stop.assert_not_called()
            unlink.assert_not_called()

    def test_retry_failed_start_only_as_owner(self):
        process = mock.Mock()
        failed = (1000, "hev", process, 42)
        with mock.patch.object(helper, "FAILED_START_CLEANUPS", {LEASE_ID: failed}), \
                mock.patch.object(helper, "cleanup_failed_managed_start") as retry, \
                mock.patch.object(helper, "stop_owned_lease") as stop:
            with self.assertRaisesRegex(helper.HelperError, "another user"):
                helper.stop_session_lease(LEASE_ID, 1001, None)
            retry.assert_not_called()
            helper.stop_session_lease(LEASE_ID, 1000, None)
            retry.assert_called_once_with(LEASE_ID, *failed)
            stop.assert_not_called()

    def test_late_exit_does_not_repeat_manual_cleanup(self):
        cleanup = mock.Mock()
        lease = helper.SessionBrokerLease({}, cleanup)
        lease.start_monitor(mock.Mock())
        self.assertIsNone(lease.monitor_thread)
        lease.stop()
        self.assertFalse(lease.cleanup_after_exit())
        cleanup.assert_called_once_with()

    def test_non_object_requests_are_rejected_before_start(self):
        for validate in (helper.validate_session_start_payload, helper.validate_tgwss_underlay_request):
            with self.subTest(validate=validate), self.assertRaises(helper.HelperError):
                validate([], 1000)

    def test_nested_failures_have_safe_structured_diagnostics(self):
        broker = helper.SessionBroker
        for error, code, params in (
            (helper.ResolverInspectionError("private"), "RESOLVER_UNAVAILABLE", {}),
            (helper.ResidualRoutingPolicyError("private"), "ROUTING_POLICY_UNVERIFIED", {}),
            (helper.ResidualRoutingPolicyError("private", 6, 9000),
             "ROUTING_POLICY_UNVERIFIED", {"family": 6, "priority": 9000}),
            (helper.ResidualRoutingPolicyError("private", 4, True), "ROUTING_POLICY_UNVERIFIED", {}),
            (helper.ResidualRoutingPolicyError("private", 5, 9000), "ROUTING_POLICY_UNVERIFIED", {}),
            (helper.ResidualRoutingPolicyError("private", 4, 0x100000000), "ROUTING_POLICY_UNVERIFIED", {}),
            (helper.TunUnavailableError("private"), "TUN_UNAVAILABLE", {}),
            (helper.UnsupportedHelperToolError("private"), "TOOL_UNSUPPORTED", {"tool": "iproute2"}),
            (helper.ByeDpiPortUnavailable("private"), "PORT_IN_USE", {"engine": "byedpi"}),
            (helper.MissingHelperDependency("resolvectl is unavailable"),
             "DEPENDENCY_MISSING", {"dependency": "systemd-resolved"}),
        ):
            with self.subTest(code=code):
                wrapped = helper.HelperError("private wrapper")
                wrapped.__cause__ = error
                message = broker._safe_failure_message(wrapped)
                self.assertNotIn("private", message)
                self.assertEqual(broker._safe_error_payload(message, wrapped), (code, params))

    def test_known_helper_failure_uses_safe_code_and_unknown_text_stays_private(self):
        broker = helper.SessionBroker
        known = helper.HelperError("The route lease state could not be written")
        unknown = helper.HelperError("private path /sensitive")
        self.assertEqual(broker._safe_error_payload(broker._safe_failure_message(known), known), ("STATE_UNAVAILABLE", {}))
        self.assertEqual(broker._safe_error_payload(broker._safe_failure_message(unknown), unknown), ("HELPER_FAILED", {}))
        self.assertNotIn("private", broker._safe_failure_message(unknown))

    def test_cycle_in_failure_chain_uses_outer_failure(self):
        error = helper.HelperError("private")
        error.__cause__ = ValueError()
        error.__cause__.__cause__ = error
        self.assertIs(helper.SessionBroker._root_cause(error), error)
        self.assertEqual(helper.SessionBroker._safe_failure_message(error), helper.SessionBroker.ERROR_MESSAGE)

    def test_stop_without_pending_cleanup_uses_owned_lease(self):
        with mock.patch.object(helper, "FAILED_START_CLEANUPS", {}), \
                mock.patch.object(helper, "stop_owned_lease") as stop:
            helper.stop_session_lease(LEASE_ID, 1000, None)
            stop.assert_called_once_with(LEASE_ID, 1000)


class ProcessIdentityTest(unittest.TestCase):
    def test_malformed_proc_stat_never_supplies_start_ticks(self):
        for data in ("12 (truncated", "12 (name) S", "12 (name) S " + "0 " * 18 + "invalid"):
            with self.subTest(data=data), mock.patch("builtins.open", mock.mock_open(read_data=data)):
                self.assertIsNone(helper.proc_start_ticks(12))

    def test_reused_pid_does_not_own_listener_or_pass_privilege_check(self):
        table = "0: 0100007F:0438 0 0A 0 0 0 0 0 42\n"
        with mock.patch("builtins.open", mock.mock_open(read_data=table)), \
                mock.patch.object(helper, "proc_start_ticks", return_value=43), \
                mock.patch.object(helper.os, "scandir") as scan, mock.patch.object(helper, "proc_status_fields") as status:
            self.assertEqual(helper.bydpi_listener_state(12, 42, 1080), "occupied")
            self.assertFalse(helper.verify_bydpi_process_privileges(12, 42, 1000, 1000))
            scan.assert_not_called()
            status.assert_not_called()

    def test_already_exited_process_is_not_signalled(self):
        process = mock.Mock()
        process.poll.return_value = 0
        helper.terminate_started_process(process)
        process.terminate.assert_not_called()
        process.kill.assert_not_called()
