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
                redirect_stdout(StringIO()) as output:
            scenarios = live.run_scenarios(1000)
        second.assert_called_once()
        self.assertEqual([s["status"] for s in scenarios], ["failed", "passed"])
        self.assertEqual(scenarios[1]["cycles"], 2)
        self.assertNotIn("private", output.getvalue())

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


if __name__ == "__main__":
    unittest.main()
