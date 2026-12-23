import subprocess
import unittest
from pathlib import Path
from unittest.mock import Mock, call, patch

from isolated_linux_resolver import PrivateResolver, stop_process


class PrivateResolverTest(unittest.TestCase):
    def test_launcher_keeps_system_bus_environment_outside_resolvectl(self):
        process = Mock(pid=42)
        with patch.object(PrivateResolver, "snapshot", return_value=(b"stub", {})):
            resolver = PrivateResolver(Path("/private"), "unix:path=/private/bus", process)
        command = ["sudo", "-n", "/usr/sbin/ip", "netns", "exec", "test", "runuser", "-u", "runner"]
        mounted = resolver.launcher_command(command)
        self.assertEqual(mounted[:6], command[:6])
        self.assertEqual(mounted[-6:], [
            "/private/runtime", "/private/resolvectl-wrapper", "/private/real-resolvectl",
            "runuser", "-u", "runner",
        ])
        self.assertEqual(resolver.pid, 42)

    def test_state_check_detects_changed_stub_or_link_state(self):
        with patch.object(PrivateResolver, "snapshot", return_value=(b"stub", {})):
            resolver = PrivateResolver(Path("/private"), "unix:path=/private/bus", Mock(pid=42))
        for state in ((b"changed", {}), (b"stub", {"3": b"link"})):
            with patch.object(resolver, "snapshot", return_value=state):
                with self.assertRaisesRegex(RuntimeError, "Private resolver state was not restored"):
                    resolver.verify_state()

    def test_stop_escalates_only_after_timeout(self):
        process = Mock()
        process.poll.return_value = None
        process.wait.side_effect = [subprocess.TimeoutExpired("resolved", 5), 0]
        stop_process(process)
        self.assertEqual(process.method_calls, [
            call.poll(), call.terminate(), call.wait(timeout=5), call.kill(), call.wait(timeout=5),
        ])

    def test_stop_leaves_exited_process_alone(self):
        process = Mock()
        process.poll.return_value = 1
        stop_process(process)
        self.assertEqual(process.method_calls, [call.poll()])


if __name__ == "__main__":
    unittest.main()
