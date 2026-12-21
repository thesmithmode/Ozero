"""Non-privileged tests of the isolated Debian policy peer protocol."""

import io
from pathlib import Path
import runpy
import socket
import sys
import unittest
from unittest import mock
from types import SimpleNamespace


@unittest.skipUnless(sys.platform == "linux", "Linux installed package endpoint")
class LinuxPolicyPeerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.peer = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_policy.py"))))

    def test_resolver_uses_resolved_backend_fixture_before_binding(self):
        globals_ = self.peer.install_private_resolver.__globals__
        lab = mock.Mock()
        lab.deb.write_resolvectl_shim.return_value = ("calls", None, None, None, None, "state", Path("/run/shim"))
        with mock.patch.dict(globals_, lab=lab), mock.patch.object(Path, "write_text"), \
                mock.patch.object(Path, "resolve", return_value=Path("/run/systemd/resolve/stub-resolv.conf")), \
                mock.patch.object(Path, "touch"):
            self.assertEqual(self.peer.install_private_resolver(), ("calls", "state"))
        lab.prepare_resolver.assert_called_once_with(Path("/run"), Path("/etc"))
        self.assertEqual(lab.command.call_args_list[-1],
                         mock.call("/usr/bin/mount", "--bind", str(self.peer.LAB / "resolv.conf"),
                                   "/run/systemd/resolve/stub-resolv.conf"))

    def test_only_the_expected_connect_destination_and_port_are_permitted(self):
        for frame in (
            bytes.fromhex("05030001cb00710746a0"),  # UDP association
            bytes.fromhex("05010001cb0071070050"),  # unexpected port
            bytes.fromhex("0501000000"),            # unsupported address type
            bytes.fromhex("05010003056162"),        # incomplete domain
        ):
            with self.subTest(frame=frame), self.assertRaises((RuntimeError, EOFError)):
                self.peer.read_destination(io.BytesIO(frame))

    def test_peer_forwards_nothing_and_disables_listener_before_last_marker(self):
        destinations = (
            (b"\x01" + socket.inet_pton(socket.AF_INET, "203.0.113.7"), b"policy-ipv4"),
            (b"\x04" + socket.inet_pton(socket.AF_INET6, "2001:db8::7"), b"policy-ipv6"),
            (b"\x03\x0aozero.test", b"policy-domain"),
        )
        remaining = self.peer.EXPECTED.copy()
        with socket.socket(socket.AF_UNIX) as listener:
            for address, expected in destinations:
                with self.subTest(marker=expected):
                    requester, client = socket.socketpair()
                    with requester, client:
                        requester.settimeout(1)
                        requester.sendall(b"\x05\x01\x00\x05\x01\x00" + address + (18080).to_bytes(2, "big")
                                          + b"GET /ozero-vpn-smoke HTTP/1.1\r\nHost: ozero.test\r\n\r\n")
                        self.peer.serve_marker(listener, client, remaining)
                        client.shutdown(socket.SHUT_WR)
                        with requester.makefile("rb") as stream:
                            response = stream.read()
                        self.assertTrue(response.startswith(b"\x05\x00\x05\x00"))
                        self.assertTrue(response.endswith(b"\r\n\r\n" + expected))
                        self.assertEqual(listener.fileno() == -1, not remaining)
        self.assertEqual({}, remaining)
