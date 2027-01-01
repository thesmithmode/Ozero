"""Non-privileged tests of the isolated Debian policy peer protocol."""

import io
import os
import stat
from pathlib import Path
import runpy
import socket
import subprocess
import sys
import tempfile
import unittest
import uuid
from unittest import mock
from types import SimpleNamespace


@unittest.skipUnless(sys.platform == "linux", "Linux installed package endpoint")
class LinuxPolicyPeerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.peer = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_policy.py"))))

    def test_gfvpn_identity_is_fresh_private_and_never_reuses_a_prior_lab_file(self):
        globals_ = self.peer.create_gf_fixture_identity.__globals__
        owner = SimpleNamespace(pw_uid=os.getuid(), pw_gid=os.getgid())
        with tempfile.TemporaryDirectory() as temporary:
            first, second = Path(temporary) / "first", Path(temporary) / "second"
            first.mkdir()
            second.mkdir()
            with mock.patch.dict(globals_, LAB=first):
                identity = self.peer.create_gf_fixture_identity(owner)
                file = first / "gfvpn-fixture-id"
                self.assertEqual(uuid.UUID(identity).version, 4)
                self.assertTrue(file.read_text(encoding="ascii") == identity)
                self.assertEqual(stat.S_IMODE(file.stat().st_mode), 0o600)
                self.assertEqual(file.stat().st_uid, owner.pw_uid)
                with self.assertRaises(FileExistsError):
                    self.peer.create_gf_fixture_identity(owner)
                self.assertTrue(file.read_text(encoding="ascii") == identity)
            with mock.patch.dict(globals_, LAB=second):
                replacement = self.peer.create_gf_fixture_identity(owner)
                self.assertTrue(replacement != identity)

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

    def test_guarded_dns_handoff_records_readback_between_exact_install_and_revert(self):
        globals_ = self.peer.verify_cleanup.__globals__
        with tempfile.TemporaryDirectory() as directory:
            calls, _, _, _, _, state, shim = self.peer.lab.deb.write_resolvectl_shim(Path(directory))
            index = str(socket.if_nametoindex("lo"))
            for operation, value in (("dns", "1.1.1.1"), ("domain", "~."), ("default-route", "yes")):
                subprocess.run([str(shim), operation, index, value], check=True)
            for operation, value in (("dns", "1.1.1.1"), ("domain", "~."), ("default-route", "yes")):
                output = subprocess.check_output([str(shim), operation, index], text=True)
                self.assertEqual(output.strip(), f"Link {index} (lo): {value}")
            subprocess.run([str(shim), "revert", index], check=True)
            self.assertFalse(state.exists())
            self.assertFalse(state.with_suffix(".metadata").exists())
            lab = mock.Mock()
            lab.deb.read_dns_calls.side_effect = self.peer.lab.deb.read_dns_calls
            lab.deb.STATE_DIRECTORY = Path(directory)
            lab.deb.assert_interface_absent = mock.Mock()
            lab.deb.assert_network_state = mock.Mock()
            with mock.patch.dict(globals_, lab=lab, TUN="lo"):
                self.peer.verify_cleanup("client", calls, state, guarded=True)
                lab.deb.assert_interface_absent.assert_called_once_with("client", "lo")
                lab.deb.assert_network_state.assert_called_once_with("client", clean=True)
                journal = lab.deb.read_dns_calls(calls)
                self.assertEqual(journal, [
                    ["dns", "lo", "1.1.1.1"], ["domain", "lo", "~."], ["default-route", "lo", "yes"],
                    ["dns", "lo"], ["domain", "lo"], ["default-route", "lo"], ["revert", "lo"],
                ])
                for invalid in (
                    journal[:3] + journal[4:],  # omitted handoff proof
                    journal[:3] + [["dns", "lo", "8.8.8.8"]] + journal[3:],  # extra mutation
                    journal[:3] + [journal[4], journal[3], journal[5], journal[6]],  # wrong order
                    journal + [journal[-1]],  # repeated revert
                ):
                    with self.subTest(invalid=invalid), mock.patch.object(
                        lab.deb, "read_dns_calls", return_value=invalid,
                    ), self.assertRaisesRegex(RuntimeError, "Policy DNS settings"):
                        self.peer.verify_cleanup("client", calls, state, guarded=True)
                with self.assertRaisesRegex(RuntimeError, "Policy DNS settings"):
                    self.peer.verify_cleanup("client", calls, state)

                with mock.patch.object(lab.deb, "read_dns_calls", return_value=(journal[:3] + journal[-1:]) * 2):
                    self.peer.verify_cleanup("client", calls, state, cycles=2)
                state.with_suffix(".metadata").write_text("{}")
                with self.assertRaisesRegex(RuntimeError, "Policy DNS settings"):
                    self.peer.verify_cleanup("client", calls, state, guarded=True)

    def test_only_the_expected_connect_destination_and_port_are_permitted(self):
        for frame in (
            bytes.fromhex("05030001cb00710746a0"),  # UDP association
            bytes.fromhex("05010001cb0071070050"),  # unexpected port
            bytes.fromhex("0501000000"),            # unsupported address type
            bytes.fromhex("05010003056162"),        # incomplete domain
        ):
            with self.subTest(frame=frame), self.assertRaises((RuntimeError, EOFError)):
                self.peer.read_destination(io.BytesIO(frame))

    def test_https_fixture_allows_only_its_exact_numeric_destination_and_port(self):
        def frame(address, port):
            return bytes.fromhex("05010001") + socket.inet_aton(address) + port.to_bytes(2, "big")

        target = self.peer.GF_DEST
        valid = frame(target, 443)
        with self.assertRaisesRegex(RuntimeError, "Unexpected destination port"):
            self.peer.read_destination(io.BytesIO(valid))
        self.assertEqual((target, 443), self.peer.read_destination(io.BytesIO(valid), https_target=target))
        for invalid in (frame("203.0.113.15", 443), frame(target, 444)):
            with self.subTest(frame=invalid), self.assertRaisesRegex(RuntimeError, "Unexpected destination port"):
                self.peer.read_destination(io.BytesIO(invalid), https_target=target)
        marker = frame("203.0.113.7", 18080)
        self.assertEqual("203.0.113.7", self.peer.read_destination(io.BytesIO(marker), https_target=target))

    def test_dns_relay_accepts_only_unfragmented_queries_to_the_policy_resolver(self):
        header = bytes.fromhex("00000001010101010035")
        query = bytes.fromhex("123401000001000000000000") + b"\x05ozero\x04test\x00\x00\x01\x00\x01"
        answer = self.peer.dns_datagram(header + query)
        self.assertEqual(answer, header + bytes.fromhex("123481800001000100000000") + query[12:]
                         + bytes.fromhex("c00c00010001000000000004cb00710a"))
        for packet in (
            bytes.fromhex("00000101010101010035") + query,  # fragmented
            bytes.fromhex("00000001080808080035") + query,  # another resolver
            bytes.fromhex("00000001010101010050") + query,  # another port
            header + bytes.fromhex("123481800001000000000000") + query[12:],  # response
            header + query[:-1],  # incomplete question
        ):
            with self.subTest(packet=packet), self.assertRaises((RuntimeError, EOFError)):
                self.peer.dns_datagram(packet)

    def test_policy_dns_resolves_only_lab_names_and_never_fabricates_ipv6(self):
        prefix = bytes.fromhex("123401000001000000000000")
        name = b"\x05ozero\x04test\x00"
        question = name + bytes.fromhex("001c0001")
        self.assertEqual(self.peer.policy_dns_answer(prefix + question),
                         bytes.fromhex("123481800001000000000000") + question)
        unknown = b"\x07unknown\x04test\x00\x00\x01\x00\x01"
        self.assertEqual(self.peer.policy_dns_answer(prefix + unknown),
                         bytes.fromhex("123481830001000000000000") + unknown)
        for malformed in (prefix + b"\xc0\x0c\x00\x01\x00\x01",
                          prefix + name + b"\x00", prefix + b"\x3fshort"):
            with self.subTest(malformed=malformed), self.assertRaises(RuntimeError):
                self.peer.policy_dns_answer(malformed)

    def test_domain_answers_are_distinct_and_direct_names_never_resolve_here(self):
        prefix = bytes.fromhex("123401000001000000000000")
        resolved = set()
        for name, address in self.peer.POLICY_DOMAIN_IPS.items():
            question = b"".join(bytes([len(label)]) + label for label in name.split(b".")) + b"\x00\x00\x01\x00\x01"
            answer = self.peer.policy_dns_answer(prefix + question, resolved)
            self.assertTrue(answer.endswith(socket.inet_aton(address)))
        self.assertEqual(len(resolved), len(self.peer.POLICY_DOMAIN_IPS))
        direct = b"\x06direct\x05ozero\x04test\x00\x00\x01\x00\x01"
        self.assertEqual(self.peer.policy_dns_answer(prefix + direct, resolved)[3], 0x83)
        self.assertNotIn(self.peer.DIRECT_IP, resolved)

    def test_udp_associate_is_dispatched_separately_from_connect(self):
        requester, client = socket.socketpair()
        globals_ = self.peer.serve_marker.__globals__
        with requester, client, mock.patch.dict(globals_, serve_dns_association=mock.Mock()) as _:
            requester.sendall(bytes.fromhex("05010005030001010101010035"))
            self.assertFalse(self.peer.serve_marker(None, client, {}))
            association = globals_["serve_dns_association"]
            association.assert_called_once()
            self.assertEqual(association.call_args.args[2], 1)
            self.assertEqual(requester.recv(2), b"\x05\x00")

    def test_udp_association_addresses_are_limited_to_dns_or_unspecified(self):
        for address in (("1.1.1.1", 53), ("0.0.0.0", 0), ("::", 0)):
            with self.subTest(address=address):
                self.peer.require_dns_association_address(*address)
        for address in (("8.8.8.8", 53), ("0.0.0.0", 53), ("::", 53), ("1.1.1.1", 443)):
            with self.subTest(address=address), self.assertRaises(RuntimeError):
                self.peer.require_dns_association_address(*address)

    def test_peer_forwards_nothing_and_disables_listener_before_last_marker(self):
        destinations = (
            (b"\x01" + socket.inet_pton(socket.AF_INET, "203.0.113.7"), b"policy-ipv4"),
            (b"\x04" + socket.inet_pton(socket.AF_INET6, "2001:db8::7"), b"policy-ipv6"),
            (b"\x03\x0aozero.test", b"policy-domain"),
        )
        remaining = self.peer.EXPECTED.copy()
        with socket.socket(socket.AF_INET) as listener:
            listener.bind(("127.0.0.1", 0))
            listener.listen()
            endpoint = listener.getsockname()
            for address, expected in destinations:
                requester, client = socket.socketpair()
                with self.subTest(marker=expected), requester, client:
                    requester.settimeout(1)
                    requester.sendall(b"\x05\x01\x00\x05\x01\x00" + address + (18080).to_bytes(2, "big")
                                      + b"GET /ozero-vpn-smoke HTTP/1.1\r\nHost: ozero.test\r\n\r\n")
                    self.peer.serve_marker(listener, client, remaining, resolved={"203.0.113.10"})
                    client.shutdown(socket.SHUT_WR)
                    with requester.makefile("rb") as stream:
                        response = stream.read()
                    self.assertTrue(response.startswith(b"\x05\x00\x05\x00"))
                    self.assertTrue(response.endswith(b"\r\n\r\n" + expected))
                    self.assertEqual(listener.fileno() == -1, not remaining)
        self.assertEqual({}, remaining)
        with socket.socket() as probe:
            with self.assertRaises(ConnectionRefusedError):
                probe.connect(endpoint)

    def test_numeric_domain_connect_requires_its_matching_lab_dns_answer(self):
        for address in ("203.0.113.10", "203.0.113.11", "203.0.113.200"):
            if address == "ozero.test":
                encoded = b"\x03\x0aozero.test"
            else:
                encoded = b"\x01" + socket.inet_aton(address)
            requester, client = socket.socketpair()
            with self.subTest(address=address), requester, client, socket.socket(socket.AF_UNIX) as listener:
                requester.sendall(b"\x05\x01\x00\x05\x01\x00" + encoded + (18080).to_bytes(2, "big")
                                  + b"GET /ozero-vpn-smoke HTTP/1.1\r\nHost: ozero.test\r\n\r\n")
                with self.assertRaises(RuntimeError):
                    self.peer.serve_marker(listener, client, self.peer.EXPECTED.copy(), resolved=set())

    def test_fakeip_domain_connect_needs_no_upstream_dns_query(self):
        requester, client = socket.socketpair()
        with requester, client, socket.socket(socket.AF_UNIX) as listener:
            requester.sendall(b"\x05\x01\x00\x05\x01\x00\x03\x0aozero.test" + (18080).to_bytes(2, "big")
                              + b"GET /ozero-vpn-smoke HTTP/1.1\r\nHost: ozero.test\r\n\r\n")
            remaining = self.peer.EXPECTED.copy()
            self.assertFalse(self.peer.serve_marker(listener, client, remaining, resolved=set()))
            self.assertNotIn("ozero.test", remaining)

    def test_numeric_domain_cannot_borrow_another_names_dns_answer(self):
        resolved = {"203.0.113.10"}
        self.assertEqual(self.peer.policy_destination("203.0.113.10", resolved), "ozero.test")
        with self.assertRaises(RuntimeError):
            self.peer.policy_destination("203.0.113.11", resolved)
        self.assertEqual(self.peer.policy_destination("203.0.113.200", resolved), "203.0.113.200")
