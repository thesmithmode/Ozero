from contextlib import redirect_stdout
from io import StringIO
import unittest
from unittest.mock import Mock, patch

from desktop.tests import smoke_linux_deb_live as live
from desktop.tests.smoke_linux_deb_live import ready_pid


class LiveReadyContractTest(unittest.TestCase):
    def test_requires_matching_helper_pid(self):
        self.assertEqual(123, ready_pid({"ok": True, "result": {"ready": "READY 123", "pid": 123}}))

    def test_rejects_incomplete_or_mismatched_results(self):
        for result in (
            {"ok": False},
            {"ok": True, "result": {"ready": "READY", "pid": 123}},
            {"ok": True, "result": {"ready": "READY 124", "pid": 123}},
            {"ok": True, "result": {"ready": "READY 1", "pid": 1}},
            {"ok": True, "result": {"ready": "READY True", "pid": True}},
        ):
            with self.subTest(result=result), self.assertRaises(RuntimeError):
                ready_pid(result)

    def test_native_profile_only_listens_on_loopback(self):
        profile = live.singbox_profile(12345)
        self.assertEqual(profile["inbounds"], [
            {"type": "socks", "tag": "smoke-in", "listen": "127.0.0.1", "listen_port": 12345}])
        self.assertEqual(profile["outbounds"], [{"type": "direct", "tag": "direct"}])
        self.assertEqual(profile["route"], {"final": "direct"})
        self.assertNotIn("dns", profile)

    def test_engine_failure_does_not_skip_other_engine_or_print_exception(self):
        def singbox(uid, progress):
            progress["cycles"] = 2

        with patch.object(live, "exercise_byedpi", side_effect=ValueError("private")), \
                patch.object(live, "exercise_singbox", side_effect=singbox) as second, \
                patch.object(live, "exercise_gfvpn") as third, \
                redirect_stdout(StringIO()) as output:
            scenarios = live.run_scenarios(1000, "/installed/Ozero")
        second.assert_called_once()
        third.assert_called_once()
        self.assertEqual([s["status"] for s in scenarios], ["failed", "passed", "passed"])
        self.assertEqual(scenarios[1]["cycles"], 2)
        self.assertNotIn("private", output.getvalue())

    def test_gfvpn_failure_does_not_claim_public_or_completed_traffic(self):
        with patch.object(live, "exercise_byedpi"), \
                patch.object(live, "exercise_singbox"), \
                patch.object(live, "exercise_gfvpn", side_effect=live.SmokeFailure("gfvpn-smoke")), \
                redirect_stdout(StringIO()) as output:
            scenarios = live.run_scenarios(1000, "/installed/Ozero")
        self.assertEqual(scenarios[2], {
            "engine": "gfvpn", "level": "installed-vless-tcp-peer", "status": "failed", "cycles": 0,
        })
        self.assertIn("controlled VLESS/TCP peer: failed stage=gfvpn-smoke", output.getvalue())

    def test_native_stop_requires_graceful_exit_and_no_listener(self):
        process = Mock(pid=123, returncode=0)
        process.poll.side_effect = [None, 0]
        helper = {"proc_start_ticks": Mock(return_value=None),
                  "bydpi_listener_state": Mock(return_value="absent")}
        live.stop_singbox(helper, process, 42, 12345)
        process.terminate.assert_called_once()
        process.wait.assert_called_once_with(timeout=5)
        process.poll.side_effect = [None, 0]
        helper["bydpi_listener_state"].return_value = "occupied"
        with self.assertRaises(RuntimeError):
            live.stop_singbox(helper, process, 42, 12345)

    def test_native_stop_kills_on_timeout_but_fails_evidence(self):
        process = Mock(pid=123, returncode=0)
        process.poll.side_effect = [None, 0]
        process.wait.side_effect = [live.subprocess.TimeoutExpired("native", 5), 0]
        helper = {"proc_start_ticks": Mock(return_value=None),
                  "bydpi_listener_state": Mock(return_value="absent")}
        with self.assertRaises(RuntimeError):
            live.stop_singbox(helper, process, 42, 12345)
        process.kill.assert_called_once()

    def test_broker_cleanup_waits_even_when_input_is_already_closed(self):
        process = Mock()
        process.stdin.closed = True
        process.wait.return_value = 1
        with self.assertRaises(live.SmokeFailure) as failure:
            live.close_broker(Mock(process=process))
        self.assertEqual("broker-cleanup", failure.exception.stage)
        process.wait.assert_called_once_with(timeout=live.deb.BROKER_CLEANUP_TIMEOUT_SECONDS)
        process.stdin.close.assert_not_called()
        process.stdout.close.assert_called_once()
        process.kill.assert_not_called()

    def test_broker_cleanup_timeout_does_not_kill_privileged_helper(self):
        process = Mock()
        process.stdin.closed = False
        process.wait.side_effect = live.subprocess.TimeoutExpired("helper", 120)
        with self.assertRaises(live.SmokeFailure) as failure:
            live.close_broker(Mock(process=process))
        self.assertEqual("broker-cleanup", failure.exception.stage)
        process.stdin.close.assert_called_once()
        process.kill.assert_not_called()
        process.stdout.close.assert_not_called()

    def test_broker_cleanup_waits_after_broken_input_and_reports_failure(self):
        process = Mock()
        process.stdin.closed = False
        process.stdin.close.side_effect = BrokenPipeError()
        process.wait.return_value = 0
        with self.assertRaises(live.SmokeFailure) as failure:
            live.close_broker(Mock(process=process))
        self.assertEqual("broker-cleanup", failure.exception.stage)
        process.wait.assert_called_once()
        process.stdout.close.assert_called_once()
        process.kill.assert_not_called()

    def test_failed_stop_checks_process_listener_and_lease_after_broker_cleanup(self):
        broker = Mock()
        broker.request.return_value = {"ok": False}
        helper = {"proc_start_ticks": Mock(return_value=None),
                  "bydpi_listener_state": Mock(return_value="absent"),
                  "read_state": Mock(return_value=None)}
        with patch.object(live, "close_broker") as close, self.assertRaises(live.SmokeFailure) as failure:
            live.stop_byedpi(broker, helper, "private-lease", 123, 42, 12345)
        self.assertEqual("stop-request", failure.exception.stage)
        close.assert_called_once_with(broker)
        helper["proc_start_ticks"].assert_called_once_with(123)
        helper["bydpi_listener_state"].assert_called_once_with(123, 42, 12345)
        helper["read_state"].assert_called_once_with("private-lease")

    def test_stop_success_cannot_hide_a_surviving_process(self):
        broker = Mock()
        broker.request.return_value = {"ok": True}
        helper = {"proc_start_ticks": Mock(return_value=42),
                  "bydpi_listener_state": Mock(return_value="occupied"),
                  "read_state": Mock(return_value={})}
        with redirect_stdout(StringIO()) as output, self.assertRaises(live.SmokeFailure) as failure:
            live.stop_byedpi(broker, helper, "private-lease", 123, 42, 12345)
        self.assertEqual("stop-process", failure.exception.stage)
        self.assertIn("stop-listener", output.getvalue())
        self.assertIn("stop-lease", output.getvalue())
        self.assertNotIn("private-lease", output.getvalue())

    def test_cleanup_failure_does_not_replace_primary_failure(self):
        with patch.object(live, "close_broker", side_effect=live.SmokeFailure("broker-cleanup")), \
                redirect_stdout(StringIO()) as output:
            self.assertFalse(live.close_broker_on_exit(Mock(), ValueError))
        self.assertIn("broker-cleanup", output.getvalue())
        with patch.object(live, "close_broker", side_effect=live.SmokeFailure("broker-cleanup")), \
                self.assertRaises(live.SmokeFailure):
            live.close_broker_on_exit(Mock(), None)

    def test_broker_cleanup_is_not_waited_twice_after_failed_stop(self):
        process = Mock()
        process.stdin.closed = False
        process.wait.side_effect = live.subprocess.TimeoutExpired("helper", 120)
        broker = live.deb.BrokerProcess(process)
        with self.assertRaises(live.SmokeFailure):
            live.close_broker(broker)
        with patch.object(live, "close_broker") as close:
            self.assertFalse(live.close_broker_on_exit(broker, ValueError))
        close.assert_not_called()
        process.wait.assert_called_once()
        process.kill.assert_not_called()


if __name__ == "__main__":
    unittest.main()
