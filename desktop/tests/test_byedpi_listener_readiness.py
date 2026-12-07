import importlib.machinery
import importlib.util
import os
import socket
from pathlib import Path
import tempfile
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_byedpi_listener", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class ByeDpiListenerReadinessTest(unittest.TestCase):
    def test_listener_only_counts_when_owned_by_the_verified_child(self):
        with tempfile.TemporaryDirectory() as tmp:
            proc = Path(tmp)
            descriptors = proc / "42/fd"
            descriptors.mkdir(parents=True)
            network = proc / "net"
            network.mkdir()
            (network / "tcp").write_text(
                " sl  local_address remote_address st tx_queue tr retrnsmt uid timeout inode\n"
                "  0: 0100007F:0438 00000000:0000 0A 0:0 00:0 0 1000 0 1234\n",
            )
            (descriptors / "3").symlink_to("socket:[5678]")
            with mock.patch.object(helper, "proc_start_ticks", return_value=123):
                self.assertEqual("occupied", helper.bydpi_listener_state(42, 123, 1080, tmp))
                (descriptors / "3").unlink()
                (descriptors / "3").symlink_to("socket:[1234]")
                self.assertEqual("owned", helper.bydpi_listener_state(42, 123, 1080, tmp))
                self.assertEqual("absent", helper.bydpi_listener_state(42, 123, 1081, tmp))

            with mock.patch.object(helper, "proc_start_ticks", side_effect=[123, 124]):
                self.assertEqual("occupied", helper.bydpi_listener_state(42, 123, 1080, tmp))

    def test_linux_loopback_listener_is_reported_only_for_its_owner(self):
        pid = os.getpid()
        start_ticks = helper.proc_start_ticks(pid)
        self.assertIsNotNone(start_ticks)
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
            listener.bind(("127.0.0.1", 0))
            listener.listen()
            port = listener.getsockname()[1]

            self.assertEqual("owned", helper.bydpi_listener_state(pid, start_ticks, port))
            self.assertEqual("occupied", helper.bydpi_listener_state(pid, start_ticks + 1, port))

    def test_port_conflict_fails_before_journalling_ready(self):
        process = mock.Mock(pid=42)
        process.poll.return_value = None
        cancel = mock.Mock()
        cancel.is_set.return_value = False
        with (
            mock.patch.object(helper, "STOP_REQUESTED", False),
            mock.patch.object(helper, "bydpi_listener_state", return_value="occupied"),
            mock.patch.object(helper, "verify_bydpi_process_privileges", return_value=True),
            mock.patch.object(helper, "write_state") as write_state,
        ):
            with self.assertRaisesRegex(helper.HelperError, "SOCKS port is already in use") as raised:
                helper.wait_for_managed_process_ready(
                    "12345678-1234-4234-8234-123456789abc", 1000, 1000, process, 123, "byedpi", 1080, cancel,
                )

        write_state.assert_not_called()
        self.assertEqual(
            "The ByeDPI SOCKS port is already in use",
            helper.SessionBroker._safe_failure_message(raised.exception),
        )
