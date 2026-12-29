import errno
from pathlib import Path
import runpy
from types import SimpleNamespace
import unittest
from unittest import mock

lab = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_warp_https.py"))))


class WarpHttpsTest(unittest.TestCase):
    def test_only_global_ipv4_destinations_are_allowed(self):
        self.assertEqual(lab.public_ipv4("140.82.112.4"), "140.82.112.4")
        for target in ("127.0.0.1", "10.1.0.1", "169.254.169.254", "192.0.2.1",
                       "224.0.0.1", "2606:4700:4700::1111", "github.com"):
            with self.subTest(target=target), self.assertRaises((RuntimeError, ValueError)):
                lab.public_ipv4(target)

    def test_only_missing_route_proves_isolation(self):
        with mock.patch.object(lab.socket, "socket") as factory:
            sock = factory.return_value.__enter__.return_value
            for result in (0, errno.ECONNREFUSED, errno.ETIMEDOUT, errno.EHOSTUNREACH):
                sock.connect_ex.return_value = result
                with self.subTest(result=result), self.assertRaisesRegex(RuntimeError, "route"):
                    lab.check_offline("140.82.112.4")
            sock.connect_ex.return_value = errno.ENETUNREACH
            lab.check_offline("140.82.112.4")
            sock.connect_ex.assert_called_with(("140.82.112.4", 443))

    def test_https_verifies_hostname_and_rejects_redirects_without_fallback(self):
        with mock.patch.object(lab.socket, "create_connection") as connect, \
                mock.patch.object(lab.ssl, "create_default_context") as context, \
                mock.patch.object(lab.http.client, "HTTPResponse") as response:
            stream = context.return_value.wrap_socket.return_value.__enter__.return_value
            response.return_value.status = 302
            with self.assertRaisesRegex(RuntimeError, "HTTP"):
                lab.check_https("140.82.112.4")
            connect.assert_called_once_with(("140.82.112.4", 443), timeout=10)
            context.return_value.wrap_socket.assert_called_once_with(
                connect.return_value.__enter__.return_value, server_hostname="github.com")
            stream.sendall.assert_called_once_with(b"HEAD / HTTP/1.1\r\nHost: github.com\r\nUser-Agent: Ozero-Desktop-Smoke/1.0\r\nConnection: close\r\n\r\n")

    def test_https_progress_distinguishes_request_send_from_response_timeout(self):
        progress = []
        with mock.patch.object(lab.socket, "create_connection"), \
                mock.patch.object(lab.ssl, "create_default_context") as context, \
                mock.patch.object(lab.http.client, "HTTPResponse") as response:
            stream = context.return_value.wrap_socket.return_value.__enter__.return_value
            response.return_value.begin.side_effect = TimeoutError("private")
            with self.assertRaises(TimeoutError):
                lab.check_https("140.82.112.4", progress.append)
            stream.sendall.assert_called_once()
            response.return_value.close.assert_called_once()
            self.assertEqual(["connect", "tls", "http", "http_sent"], progress)

            progress.clear()
            response.return_value.begin.side_effect = None
            response.return_value.status = 200
            lab.check_https("140.82.112.4", progress.append)
            self.assertEqual(["connect", "tls", "http", "http_sent", "http_response"], progress)

            progress.clear()
            stream.sendall.side_effect = TimeoutError("private")
            with self.assertRaises(TimeoutError):
                lab.check_https("140.82.112.4", progress.append)
            self.assertEqual(["connect", "tls", "http"], progress)

    def test_runner_refuses_privileged_egress_before_resolution(self):
        with mock.patch.object(lab.os, "geteuid", return_value=0), \
                mock.patch.object(lab.socket, "getaddrinfo") as resolve:
            with self.assertRaisesRegex(RuntimeError, "unprivileged"):
                lab.egress("5")
            resolve.assert_not_called()

    def test_runner_opens_only_the_pinned_destination_once_per_peer_signal(self):
        with mock.patch.object(lab.os, "geteuid", return_value=1000), \
                mock.patch.object(lab.socket, "getaddrinfo",
                                  return_value=[(0, 0, 0, "", ("140.82.112.4", 443))]) as resolve, \
                mock.patch.object(lab.socket, "socket") as factory, \
                mock.patch.object(lab.socket, "create_connection") as connect, \
                mock.patch.dict(lab.egress.__globals__, bridge=mock.Mock()):
            channel = factory.return_value.__enter__.return_value
            channel.recv.side_effect = [b"H", b"H", b"x"]
            with self.assertRaisesRegex(RuntimeError, "Missing peer"):
                lab.egress("4", "5", "6")
            resolve.assert_called_once_with("github.com", 443, lab.socket.AF_INET, lab.socket.SOCK_STREAM)
            self.assertEqual([mock.call(("140.82.112.4", 443), timeout=10)] * 2, connect.call_args_list)

    def test_relay_bounds_bytes_and_time(self):
        left, right = mock.Mock(), mock.Mock()
        left.recv.return_value = b"x" * 16384
        with mock.patch.object(lab.select, "select", return_value=([left], [], [])) as ready:
            with self.assertRaisesRegex(RuntimeError, "transfer limit"):
                lab.bridge(left, right)
            self.assertEqual(16, right.sendall.call_count)
            ready.return_value = ([], [], [])
            with self.assertRaisesRegex(RuntimeError, "timed out"):
                lab.bridge(left, right)

    def test_egress_drops_privileges_and_is_terminated_if_isolation_fails(self):
        channel = mock.MagicMock()
        channel.__enter__.return_value = channel
        channel.fileno.return_value = 7
        with mock.patch.object(lab.warp, "owner_uid", return_value=1000), \
                mock.patch.object(lab.pwd, "getpwuid", return_value=SimpleNamespace(pw_gid=2000)), \
                mock.patch.object(lab.socket, "socketpair", return_value=(channel, channel)), \
                mock.patch.object(lab.subprocess, "Popen") as start, \
                mock.patch.object(lab.warp, "launch_isolated", side_effect=RuntimeError("isolation")):
            start.return_value.poll.return_value = None
            with self.assertRaisesRegex(RuntimeError, "isolation"):
                lab.main()
            options = start.call_args.kwargs
            self.assertEqual((1000, 2000, []), (options["user"], options["group"], options["extra_groups"]))
            self.assertEqual({"PATH", "LC_ALL", "HOME"}, set(options["env"]))
            start.return_value.terminate.assert_called_once()

    def test_lifecycle_requires_offline_checks_before_and_after_each_lease(self):
        events = []
        channels = [mock.MagicMock(), mock.MagicMock()]
        channels[0].makefile.return_value.__enter__.return_value.read.return_value = lab.socket.inet_aton("140.82.112.4")
        broker = mock.Mock()

        def start(*args, **kwargs):
            events.append("start")
            return {"ok": True, "result": {"ready": "READY"}}

        broker.request.side_effect = start
        with mock.patch("builtins.print"), mock.patch.object(Path, "mkdir"), \
                mock.patch.multiple(lab.deb, network_policy_state=mock.Mock(), run_ip=mock.Mock(),
                                    write_resolvectl_shim=mock.Mock(return_value=[None] * 7),
                                    start_broker=mock.Mock(return_value=broker), register_broker_cleanup=mock.Mock(),
                                    stop_lease_twice=lambda *args: events.append("stop")), \
                mock.patch.multiple(lab.warp, create_pair=lambda: ("client", "peer"),
                                    keypair=lambda path: ("private", "public"), start_peer=mock.Mock(),
                                    request=mock.Mock(), handshake=mock.Mock(return_value=1),
                                    assert_clean=lambda *args: events.append("clean"),
                                    command=lambda *args: events.append(args[-2])), \
                mock.patch.dict(lab.exercise.__globals__, probe=lambda *args: events.append("https")):
            lab.exercise(1000, mock.Mock(), channels)
        self.assertEqual(["check_offline"] + ["start", "https", "stop", "clean", "check_offline"] * 2, events)
        self.assertNotEqual(broker.request.call_args_list[0].args[1], broker.request.call_args_list[1].args[1])

    def test_relay_forwards_response_after_plain_tcp_half_close(self):
        left, right = mock.Mock(), mock.Mock()
        left.recv.side_effect = [b"request", b""]
        right.recv.side_effect = [b"response", b""]
        with mock.patch.object(lab.select, "select", side_effect=[([left], [], []), ([left], [], []),
                                                                   ([right], [], []), ([right], [], [])]):
            lab.bridge(left, right)
        right.sendall.assert_called_once_with(b"request")
        right.shutdown.assert_called_once_with(lab.socket.SHUT_WR)
        left.sendall.assert_called_once_with(b"response")
        left.shutdown.assert_called_once_with(lab.socket.SHUT_WR)

    def test_relay_ends_on_eof_or_reset_but_does_not_swallow_other_failures(self):
        left, right = mock.Mock(), mock.Mock()
        right.recv.return_value = b""
        with mock.patch.object(lab.select, "select", side_effect=[([left], [], []), ([left], [], []),
                                                                   ([right], [], []), ([left], [], []),
                                                                   ([left], [], []), ([left], [], [])]):
            left.recv.side_effect = [b"first", b"", b"second", ConnectionResetError(), TimeoutError()]
            lab.bridge(left, right)
            lab.bridge(left, right)
            self.assertEqual([mock.call(b"first"), mock.call(b"second")], right.sendall.call_args_list)
            with self.assertRaises(TimeoutError):
                lab.bridge(left, right)

    def test_relay_propagates_unexpected_send_and_shutdown_errors(self):
        left, right = mock.Mock(), mock.Mock()
        with mock.patch.object(lab.select, "select", return_value=([left], [], [])):
            left.recv.return_value = b"data"
            right.sendall.side_effect = OSError(errno.EACCES, "denied")
            with self.assertRaises(OSError) as send_failure:
                lab.bridge(left, right)
            self.assertEqual(errno.EACCES, send_failure.exception.errno)

            left.recv.return_value = b""
            right.shutdown.side_effect = OSError(errno.EACCES, "denied")
            with self.assertRaises(OSError) as shutdown_failure:
                lab.bridge(left, right)
            self.assertEqual(errno.EACCES, shutdown_failure.exception.errno)

    def test_peer_receives_only_its_own_channel_via_netns_exec(self):
        channel = mock.Mock()
        channel.fileno.return_value = 12
        with mock.patch.object(lab.deb, "run_ip", return_value='[{"dev":"ozero-lab"}]'), \
                mock.patch.object(lab.subprocess, "Popen") as start, \
                mock.patch.object(lab.select, "select", return_value=([], [], [])):
            with self.assertRaisesRegex(RuntimeError, "did not start"):
                lab.probe("client", "peer", "140.82.112.4", channel)
            self.assertEqual((12,), start.call_args.kwargs["pass_fds"])
            self.assertEqual([lab.deb.IP, "netns", "exec", "peer"], start.call_args.args[0][:4])
            channel.close.assert_called_once()

    def test_unshare_passes_both_channels_and_namespace_identity_descriptors(self):
        with mock.patch.object(lab.os, "open", side_effect=[3, 4, 5]), \
                mock.patch.object(lab.os, "close"), mock.patch.object(lab.subprocess, "run") as run:
            lab.warp.launch_isolated(1000, lab.SCRIPT, [6, 7])
            self.assertEqual([3, 4, 5, 6, 7], run.call_args.kwargs["pass_fds"])
            self.assertEqual(["3", "4", "5", "6", "7"], run.call_args.args[0][-5:])
            self.assertEqual("/usr/bin/unshare", run.call_args.args[0][0])

    def test_inherited_fd_must_be_a_connected_unix_stream(self):
        with mock.patch.object(lab.socket, "socket") as factory:
            channel = factory.return_value
            for family, kind in [(lab.socket.AF_INET, lab.socket.SOCK_STREAM),
                                 (lab.socket.AF_UNIX, lab.socket.SOCK_DGRAM)]:
                channel.family, channel.type = family, kind
                with self.assertRaisesRegex(RuntimeError, "channel"):
                    lab.inherited_channel(6)
            channel.family, channel.type = lab.socket.AF_UNIX, lab.socket.SOCK_STREAM
            channel.getpeername.side_effect = OSError(errno.ENOTCONN, "disconnected")
            with self.assertRaises(OSError):
                lab.inherited_channel(6)
            self.assertEqual(3, channel.close.call_count)
