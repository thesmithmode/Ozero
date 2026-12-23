import contextlib
import importlib.machinery
import importlib.util
import io
from pathlib import Path
import socket
import tempfile
import threading
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_broker_tunnel", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperBrokerReaderTest(unittest.TestCase):
    def broker(self):
        return helper.SessionBroker(1000, 1000, 23, io.StringIO(), error_output=io.StringIO())

    def dispatch(self, select_results, read_results, max_bytes=None, handle=True):
        broker = self.broker()
        if max_bytes is None:
            max_bytes = helper.MAX_PLAN_BYTES
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper, "MAX_PLAN_BYTES", max_bytes), \
                mock.patch.object(helper.select, "select", side_effect=select_results), \
                mock.patch.object(helper.os, "read", side_effect=read_results), \
                mock.patch.object(broker, "_handle_request", return_value=handle) as handle_request, \
                mock.patch.object(broker, "_emit_diagnostic") as diagnostic, \
                mock.patch.object(broker, "_log_cleanup_failure") as cleanup:
            broker._read_and_dispatch()
        return handle_request, diagnostic, cleanup

    def test_reader_retries_interrupted_wait_and_reads_then_dispatches_frames(self):
        frame = b'{"requestId":"a"}\n'
        handle, diagnostic, cleanup = self.dispatch(
            [InterruptedError(), ([], [], []), ([23], [], []), ([23], [], []), ([23], [], [])],
            [InterruptedError(), frame, b""],
        )
        handle.assert_called_once_with({"requestId": "a"})
        diagnostic.assert_not_called()
        cleanup.assert_not_called()

    def test_reader_cleans_partial_eof_oversized_data_bad_json_and_rejected_requests(self):
        cases = (
            ([( [23], [], []), ([23], [], [])], [b"partial", b""], helper.MAX_PLAN_BYTES, True, False, 1),
            ([( [23], [], [])], [b"123"], 2, True, False, 1),
            ([( [23], [], [])], [b"123\n"], 2, True, False, 1),
            ([( [23], [], [])], [b"not-json\n"], helper.MAX_PLAN_BYTES, True, True, 1),
            ([( [23], [], [])], [b'{"ok":true}\n'], helper.MAX_PLAN_BYTES, False, False, 1),
            ([( [23], [], [])], [OSError("closed")], helper.MAX_PLAN_BYTES, True, False, 0),
        )
        for select_values, read_values, limit, handle_result, has_diagnostic, cleanup_count in cases:
            with self.subTest(read=read_values, handle=handle_result):
                handle, diagnostic, cleanup = self.dispatch(
                    select_values, read_values, limit, handle_result,
                )
                self.assertEqual(has_diagnostic, diagnostic.called)
                self.assertEqual(cleanup_count, cleanup.call_count)
                if read_values == [b'{"ok":true}\n']:
                    handle.assert_called_once_with({"ok": True})

    def test_reader_stops_after_select_or_read_interruptions_and_invalid_frames(self):
        broker = self.broker()
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper.select, "select", side_effect=OSError("select failed")), \
                mock.patch.object(broker, "_log_cleanup_failure") as cleanup:
            with self.assertRaisesRegex(OSError, "select failed"):
                broker._read_and_dispatch()
        cleanup.assert_not_called()

        broker = self.broker()
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper.select, "select", side_effect=[([23], [], []), ([23], [], [])]), \
                mock.patch.object(helper.os, "read", side_effect=[InterruptedError(), b""]), \
                mock.patch.object(broker, "_log_cleanup_failure") as cleanup:
            broker._read_and_dispatch()
        cleanup.assert_not_called()


class HelperTunnelFdOwnerTest(unittest.TestCase):
    def test_tunnel_fd_device_identity_requires_tun_character_device(self):
        device = helper.os.makedev(10, 200)
        self.assertTrue(helper.tunnel_fd_is_device((1, 2, device, helper.stat.S_IFCHR)))
        self.assertFalse(helper.tunnel_fd_is_device((1, 2, device, helper.stat.S_IFREG)))
        self.assertFalse(helper.tunnel_fd_is_device((1, 2, 0, helper.stat.S_IFCHR)))

    def write_proc_file(self, root, pid, relative, text):
        path = Path(root) / str(pid) / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="ascii")

    def write_owner(self, root, pid, descriptor, interface, name="KaringService"):
        self.write_proc_file(root, pid, "fd/" + str(descriptor), "")
        self.write_proc_file(root, pid, "fdinfo/" + str(descriptor), "pos:\t0\niff:\t" + interface + "\n")
        self.write_proc_file(root, pid, "comm", name + "\n")
        self.write_proc_file(root, pid, "status", "Uid:\t1000\t1000\t1000\t1000\n")
        self.write_proc_file(root, pid, "stat", str(pid) + " (process) " + " ".join(["S"] + ["0"] * 18 + ["42"]))

    def test_tunnel_fd_scan_finds_high_descriptors_and_all_owners(self):
        self.assertEqual([], list(helper.tunnel_fd_owners("bad/name", "/missing")))
        with mock.patch.object(helper.os, "listdir", side_effect=OSError("proc unavailable")):
            with self.assertRaises(helper.HelperError):
                list(helper.tunnel_fd_owners("tun0", "/missing"))
        with mock.patch.object(helper.os, "listdir", return_value=[str(i) for i in range(4097)]), \
                mock.patch.object(helper, "proc_start_ticks") as ticks:
            with self.assertRaises(helper.HelperError):
                list(helper.tunnel_fd_owners("tun0", "/missing"))
        ticks.assert_not_called()

        with tempfile.TemporaryDirectory() as root:
            self.write_owner(root, 10, 3, "other0")
            for descriptor in range(128):
                self.write_proc_file(root, 11, "fd/" + str(descriptor), "")
            self.write_owner(root, 11, 512, "tun0")
            device_ids = {helper.tunnel_fd_identity(str(Path(root) / path)) for path in ("10/fd/3", "11/fd/512")}
            with mock.patch.object(helper, "tunnel_fd_is_device", side_effect=lambda identity: identity in device_ids):
                owners = list(helper.tunnel_fd_owners("tun0", root))
            self.assertEqual([(11, 1000, "KaringService", 42)], owners)
            self.write_owner(root, 12, 129, "tun0", "openvpn")
            device_ids.add(helper.tunnel_fd_identity(str(Path(root) / "12/fd/129")))
            with mock.patch.object(helper, "tunnel_fd_is_device", side_effect=lambda identity: identity in device_ids):
                self.assertEqual([(11, 1000, "KaringService", 42), (12, 1000, "openvpn", 42)],
                                 list(helper.tunnel_fd_owners("tun0", root)))
                with self.assertRaisesRegex(helper.HelperError, "ambiguous"):
                    helper.find_tunnel_fd_owner("tun0", root)

    def test_tunnel_fd_scan_refuses_incomplete_or_changed_identity(self):
        with tempfile.TemporaryDirectory() as root:
            self.write_owner(root, 11, 500, "tun0")
            with mock.patch.object(helper, "tunnel_fd_is_device", side_effect=PermissionError()):
                with self.assertRaises(helper.HelperError):
                    list(helper.tunnel_fd_owners("tun0", root))
            with mock.patch.object(helper, "tunnel_fd_is_device", return_value=True), \
                    mock.patch.object(helper, "proc_start_ticks", side_effect=[42, 43]):
                with self.assertRaises(helper.HelperError):
                    list(helper.tunnel_fd_owners("tun0", root))
            with mock.patch.object(helper.time, "monotonic", side_effect=[0, 6]):
                with self.assertRaisesRegex(helper.HelperError, "timed out"):
                    list(helper.tunnel_fd_owners("tun0", root))

    def test_tunnel_fd_scan_continues_after_a_closed_descriptor(self):
        with tempfile.TemporaryDirectory() as root:
            self.write_owner(root, 11, 3, "tun0")
            self.write_owner(root, 11, 4, "tun0")
            self.write_owner(root, 12, 5, "tun0", "openvpn")
            real_open = open

            def open_after_close(path, *args, **kwargs):
                if Path(path) == Path(root) / "11/fdinfo/3":
                    (Path(root) / "11/fd/3").unlink()
                    raise FileNotFoundError()
                return real_open(path, *args, **kwargs)

            with mock.patch.object(helper, "tunnel_fd_is_device", return_value=True), \
                    mock.patch("builtins.open", side_effect=open_after_close):
                self.assertEqual(
                    [(11, 1000, "KaringService", 42), (12, 1000, "openvpn", 42)],
                    list(helper.tunnel_fd_owners("tun0", root)),
                )

    def test_tunnel_fd_scan_refuses_missing_inaccessible_or_replaced_descriptor(self):
        for failure in ("missing", "permission", "replaced", "pid_changed"):
            with self.subTest(failure=failure), tempfile.TemporaryDirectory() as root:
                self.write_owner(root, 11, 3, "tun0")
                real_open = open

                def failing_open(path, *args, **kwargs):
                    if Path(path) != Path(root) / "11/fdinfo/3":
                        return real_open(path, *args, **kwargs)
                    descriptor = Path(root) / "11/fd/3"
                    if failure == "permission":
                        raise PermissionError()
                    if failure == "replaced":
                        replacement = Path(root) / "replacement"
                        replacement.write_text("", encoding="ascii")
                        replacement.replace(descriptor)
                    if failure == "pid_changed":
                        descriptor.unlink()
                        self.write_proc_file(root, 11, "stat", "11 (process) " + " ".join(
                            ["S"] + ["0"] * 18 + ["43"],
                        ))
                    raise FileNotFoundError()

                with mock.patch.object(helper, "tunnel_fd_is_device", return_value=True), \
                        mock.patch("builtins.open", side_effect=failing_open):
                    with self.assertRaises(helper.HelperError):
                        list(helper.tunnel_fd_owners("tun0", root))

    def test_tunnel_fd_scan_checks_remaining_descriptors_after_an_owner(self):
        with tempfile.TemporaryDirectory() as root:
            self.write_owner(root, 11, 3, "tun0")
            self.write_owner(root, 11, 4, "tun0")
            with mock.patch.object(helper, "tunnel_fd_is_device", return_value=True):
                self.assertEqual([(11, 1000, "KaringService", 42)], list(helper.tunnel_fd_owners("tun0", root)))
            (Path(root) / "11/fdinfo/4").unlink()
            with mock.patch.object(helper, "tunnel_fd_is_device", return_value=True):
                with self.assertRaises(helper.HelperError):
                    list(helper.tunnel_fd_owners("tun0", root))

    def test_tunnel_fd_scan_rechecks_interface_after_reading_owner(self):
        for change in ("interface", "closed", "malformed"):
            with self.subTest(change=change), tempfile.TemporaryDirectory() as root:
                self.write_owner(root, 11, 3, "tun0")
                info_path = Path(root) / "11/fdinfo/3"
                real_open = open
                reads = 0

                def changed_open(path, *args, **kwargs):
                    nonlocal reads
                    if Path(path) == info_path:
                        reads += 1
                        if reads == 2:
                            if change == "closed":
                                (Path(root) / "11/fd/3").unlink()
                                raise FileNotFoundError()
                            info_path.write_text(
                                "iff:\tother0\n" if change == "interface" else "iff:\ttun0\niff:\ttun0\n",
                                encoding="ascii",
                            )
                    return real_open(path, *args, **kwargs)

                with mock.patch.object(helper, "tunnel_fd_is_device", return_value=True), \
                        mock.patch("builtins.open", side_effect=changed_open):
                    if change == "closed":
                        self.assertEqual([], list(helper.tunnel_fd_owners("tun0", root)))
                    else:
                        with self.assertRaises(helper.HelperError):
                            list(helper.tunnel_fd_owners("tun0", root))


class HelperTgwssUnderlayTest(unittest.TestCase):
    def listener(self):
        listener = mock.Mock()
        listener.getsockname.return_value = ("127.0.0.1", 12345)
        return listener

    def test_underlay_handles_output_failure_eof_and_unexpected_control_data(self):
        listener = self.listener()
        output = mock.Mock()
        output.write.side_effect = OSError("pipe closed")
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper.socket, "socket", return_value=listener), \
                mock.patch.object(helper.sys, "stdout", output):
            self.assertEqual(1, helper.supervise_tgwss_underlay(7, control_fd=23))
        listener.close.assert_called_once_with()

        for chunk, expected in ((b"", 0), (b"unexpected", "error")):
            listener = self.listener()
            output = io.StringIO()
            with self.subTest(chunk=chunk), \
                    mock.patch.object(helper, "STOP_REQUESTED", False), \
                    mock.patch.object(helper.socket, "socket", return_value=listener), \
                    mock.patch.object(helper.sys, "stdout", output), \
                    mock.patch.object(helper.select, "select", return_value=([23], [], [])), \
                    mock.patch.object(helper.os, "read", return_value=chunk):
                if expected == "error":
                    with self.assertRaisesRegex(helper.HelperError, "unexpected data"):
                        helper.supervise_tgwss_underlay(7, control_fd=23)
                else:
                    self.assertEqual(expected, helper.supervise_tgwss_underlay(7, control_fd=23))
            listener.close.assert_called_once_with()

    def test_underlay_retries_socket_timeout_and_caps_active_workers(self):
        listener = self.listener()
        listener.accept.side_effect = [socket.timeout(), (mock.Mock(), None)]
        output = io.StringIO()
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper.socket, "socket", return_value=listener), \
                mock.patch.object(helper.sys, "stdout", output), \
                mock.patch.object(helper.select, "select", side_effect=[([], [], []), ([23], [], [])]), \
                mock.patch.object(helper.os, "read", return_value=b""):
            self.assertEqual(0, helper.supervise_tgwss_underlay(7, control_fd=23))
        listener.accept.assert_called_once_with()

        listener = self.listener()
        clients = [mock.Mock() for _ in range(33)]
        fake_threads = [mock.Mock() for _ in range(32)]
        select_calls = 0
        accept_results = iter((client, None) for client in clients)

        def select_until_full(*_args):
            nonlocal select_calls
            select_calls += 1
            return ([], [], [])

        def accept_and_stop_after_limit():
            accepted = next(accept_results)
            if accepted[0] is clients[-1]:
                helper.STOP_REQUESTED = True
            return accepted

        listener.accept.side_effect = accept_and_stop_after_limit
        output = io.StringIO()
        with mock.patch.object(helper, "STOP_REQUESTED", False), \
                mock.patch.object(helper.socket, "socket", return_value=listener), \
                mock.patch.object(helper.sys, "stdout", output), \
                mock.patch.object(helper.select, "select", side_effect=select_until_full), \
                mock.patch.object(helper.threading, "Thread", side_effect=fake_threads):
            self.assertEqual(0, helper.supervise_tgwss_underlay(7, control_fd=23))
        self.assertEqual(33, select_calls)
        clients[-1].close.assert_called_once_with()
        for worker in fake_threads:
            worker.start.assert_called_once_with()
            worker.join.assert_called_once_with(timeout=1)


if __name__ == "__main__":
    unittest.main()
