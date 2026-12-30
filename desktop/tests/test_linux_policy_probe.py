import errno
import hashlib
import io
import json
import os
import pathlib
import runpy
import socket
import ssl
import struct
import subprocess
import sys
import unittest
from contextlib import redirect_stdout
from unittest.mock import call, patch


PROBE = pathlib.Path(__file__).resolve().parents[1] / "src/main/resources/linux_policy_probe.py"
TUN = "ozero-sbox"
SOURCE = "10.89.0.1"
ALIAS = "Ozero sing-box 76f8388f-317b-447c-9a9c-145e14858478"
PREFIX = "Link 15 (ozero-sbox): "
DNS = "1.1.1.1"
FAKE = "198.18.0.9"
HOSTS = ["ipapi.co", "ifconfig.co"]
ALL_HOSTS = [*HOSTS, "www.cloudflare.com", "api.ipify.org"]


def response(payload, status=200):
    body = payload if isinstance(payload, bytes) else json.dumps(payload).encode()
    return io.BytesIO(f"HTTP/1.1 {status} Result\r\nContent-Length: {len(body)}\r\n\r\n".encode() + body)


class LinuxPolicyProbeFixture(unittest.TestCase):
    def setUp(self):
        self.alias = ALIAS
        self.resolv = "nameserver 127.0.0.53\n"
        self.nss = "hosts: files dns\n"
        self.hosts_file = "127.0.0.1 localhost\n"
        self.static_proof = None
        self.domains = f"Global:\nLink 2 (eth0): lan\n{PREFIX}~."
        self.dns = PREFIX + DNS
        self.routes = {DNS: TUN, FAKE: TUN}
        self.prefsrc = SOURCE
        self.hosts = HOSTS
        self.ip_path = next((
            candidate for candidate in ("/usr/sbin/ip", "/sbin/ip", "/bin/ip", "/usr/bin/ip")
            if pathlib.Path(candidate).is_file() and os.access(candidate, os.X_OK)
        ), "/usr/sbin/ip")
        self.index = self.mock("socket.if_nametoindex", return_value=15)
        self.lookup = self.mock("socket.getaddrinfo", return_value=[(2, 1, 6, "", (FAKE, 443))])
        self.socket = self.mock("socket.socket")
        self.raw = self.socket.return_value.__enter__.return_value
        self.context = self.mock("ssl.create_default_context").return_value
        self.context.cert_store_stats.return_value = {"x509_ca": 12}
        self.stream = self.context.wrap_socket.return_value.__enter__.return_value
        self.stream.makefile.return_value = response({
            "ip": "8.8.8.8", "country_code": "gb", "country_name": "UK", "city": "London", "ignored": "private",
        })
        self.commands = self.mock("subprocess.check_output", side_effect=self.query)
        self.mock("pathlib.Path.read_text", autospec=True, side_effect=self.read)

    def mock(self, name, **options):
        manager = patch(name, **options)
        self.addCleanup(manager.stop)
        return manager.start()

    def read(self, path, **_kwargs):
        return {"/sys/class/net/ozero-sbox/ifalias": self.alias, "/etc/resolv.conf": self.resolv,
                "/etc/nsswitch.conf": self.nss, "/etc/hosts": self.hosts_file}[str(path)]

    def query(self, command, **options):
        self.assertEqual(options, {"timeout": 1, "stderr": subprocess.DEVNULL, "text": True})
        if command == ("/usr/bin/resolvectl", "domain"):
            return self.domains
        if command == ("/usr/bin/resolvectl", "dns", TUN):
            return self.dns
        self.assertEqual(command[:-1], (self.ip_path, "-j", "-4", "route", "get"))
        return json.dumps([{"dev": self.routes[command[-1]], "prefsrc": self.prefsrc}])

    def probe(self, status):
        output = io.StringIO()
        argv = [str(PROBE), TUN, SOURCE, "198.18.0.0/15", DNS,
                *([self.static_proof] if self.static_proof else []), *self.hosts]
        with patch.object(sys, "argv", argv), redirect_stdout(output), self.assertRaises(SystemExit) as exited:
            runpy.run_path(str(PROBE), run_name="__main__")
        self.assertEqual(exited.exception.code, 0)
        data = json.loads(output.getvalue())
        self.assertEqual(data.pop("status"), status)
        self.reason = data.pop("reason", None)
        if status not in ("ok", "nft-ok"):
            self.assertIn(self.reason, (None, "dns", "tls", "http", "network", "timeout", "mixed", "checker", "checker_ca"))
            self.assertEqual(data, {})
        return data


class LinuxPolicyProbeTest(LinuxPolicyProbeFixture):
    def test_failure_categories_are_bounded_and_do_not_change_probe_status(self):
        self.lookup.side_effect = socket.gaierror(socket.EAI_AGAIN, "private.example")
        self.probe("unavailable")
        self.assertEqual(self.reason, "dns")
        self.lookup.side_effect = None
        self.context.wrap_socket.side_effect = ssl.SSLCertVerificationError("private certificate")
        self.probe("unavailable")
        self.assertEqual(self.reason, "tls")
        self.context.wrap_socket.side_effect = None
        self.stream.makefile.return_value = response(b"private response", status=503)
        self.probe("unavailable")
        self.assertEqual(self.reason, "http")
        self.raw.connect.side_effect = TimeoutError("private destination")
        self.probe("endpoints")
        self.assertEqual(self.reason, "timeout")
        self.raw.connect.side_effect = None
        self.context.cert_store_stats.return_value = {"x509_ca": 0}
        self.probe("unavailable")
        self.assertEqual(self.reason, "checker_ca")

    def test_https_is_bound_before_connect_and_uses_only_validated_metadata(self):
        self.resolv = "nameserver 127.0.0.54\n"
        self.assertEqual(self.probe("ok"), {
            "ip": "8.8.8.8", "country": "UK", "countryCode": "GB", "city": "London",
        })
        self.lookup.assert_called_once_with("ipapi.co.", 443, socket.AF_INET, socket.SOCK_STREAM)
        self.assertEqual(self.raw.method_calls, [
            call.settimeout(3),
            call.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, b"ozero-sbox\0"),
            call.bind((SOURCE, 0)),
            call.connect((FAKE, 443)),
        ])
        self.context.wrap_socket.assert_called_once_with(self.raw, server_hostname=HOSTS[0])
        self.assertIn(b"GET /json/ HTTP/1.1\r\nHost: ipapi.co\r\n", self.stream.sendall.call_args.args[0])

    def test_system_dns_is_rechecked_after_https_without_a_second_dns_query(self):
        for change, status in (
            (lambda: setattr(self, "resolv", "nameserver 192.168.1.1\n"), "egress"),
            (lambda: setattr(self, "resolv", "nameserver 127.0.0.54\n"), "egress"),
            (lambda: setattr(self, "dns", PREFIX + "9.9.9.9"), "dns"),
            (lambda: setattr(self, "domains", PREFIX + "~.\nLink 7 (foreign): ~co"), "unavailable"),
            (lambda: setattr(self, "alias", "Ozero sing-box 00000000-0000-4000-8000-000000000001"), "route"),
        ):
            with self.subTest(status=status):
                self.resolv = "nameserver 127.0.0.53\n"
                self.dns = PREFIX + DNS
                self.domains = f"Global:\nLink 2 (eth0): lan\n{PREFIX}~."
                self.alias = ALIAS
                self.lookup.reset_mock()
                def received_response(*_args, **_kwargs):
                    change()
                    return response({"ip": "8.8.8.8"})
                self.stream.makefile.side_effect = received_response
                self.probe(status)
                self.lookup.assert_called_once_with("ipapi.co.", 443, socket.AF_INET, socket.SOCK_STREAM)

    def test_ip_lookup_uses_a_fixed_non_usrmerge_candidate_when_usr_sbin_is_missing(self):
        self.ip_path = "/bin/ip"
        with patch("pathlib.Path.is_file", autospec=True, side_effect=lambda path: str(path) == "/bin/ip"), \
                patch("os.access", return_value=True):
            self.assertEqual(self.probe("ok")["ip"], "8.8.8.8")
        self.assertTrue(any(call.args[0][0] == "/bin/ip" for call in self.commands.call_args_list))

    def test_redirect_is_not_followed_and_second_service_is_pinned(self):
        self.stream.makefile.side_effect = [
            io.BytesIO(b"HTTP/1.1 302 Found\r\nLocation: https://untrusted.invalid/\r\n\r\n"),
            response({"ip": "2606:4700:4700::1111", "country": "US", "city": "bad\nline"}),
        ]
        self.assertEqual(self.probe("ok"), {
            "ip": "2606:4700:4700::1111", "country": "US", "countryCode": "", "city": "",
        })
        self.assertEqual([args.args[0] for args in self.lookup.call_args_list], [host + "." for host in HOSTS])
        self.assertIn(b"GET /json HTTP/1.1\r\nHost: ifconfig.co\r\n", self.stream.sendall.call_args.args[0])

    def test_missing_tool_ca_or_untrusted_endpoint_does_not_issue_dns(self):
        self.hosts = ["unexpected.invalid"]
        self.probe("unavailable")
        self.hosts = HOSTS
        self.commands.side_effect = FileNotFoundError()
        self.probe("unavailable")
        self.context.cert_store_stats.return_value = {"x509_ca": 0}
        self.probe("unavailable")
        self.lookup.assert_not_called()

    def test_foreign_or_missing_tunnel_never_uses_default_route(self):
        self.alias = "other tunnel"
        self.probe("route")
        self.index.side_effect = OSError()
        self.probe("route")
        self.lookup.assert_not_called()

    def test_ambiguous_resolver_or_foreign_domains_do_not_leak_dns(self):
        self.resolv = "nameserver 127.0.0.53\nnameserver 192.0.2.1"
        self.probe("unavailable")
        self.resolv = "nameserver 127.0.0.53"
        for other in ("~.", "~co", "ipapi.co"):
            self.domains = f"{PREFIX}~.\nLink 7 (foreign): {other}"
            self.probe("unavailable")
        self.lookup.assert_not_called()


class LinuxPolicyStaticDnsAndServiceTest(LinuxPolicyProbeFixture):
    def static_dns_reply(self, _size):
        packet = self.raw.send.call_args.args[0]
        transaction = struct.unpack_from("!H", packet)[0]
        return (struct.pack("!6H", transaction, 0x8180, 1, 1, 0, 0) + packet[12:]
                + b"\xc0\x0c" + struct.pack("!HHIH", 1, 1, 30, 4) + socket.inet_aton(FAKE))

    def test_static_guard_proof_uses_each_system_server_and_preserves_bound_sockets(self):
        self.resolv = "nameserver 192.168.1.1\nnameserver 8.8.8.8\n"
        files = [item.splitlines() for item in (self.resolv, self.nss, self.hosts_file)]
        digest = hashlib.sha256(json.dumps(files, separators=(",", ":"), sort_keys=True).encode()).hexdigest()
        self.static_proof = "--static-proof=" + ALIAS.removeprefix("Ozero sing-box ") + ":15:" + digest
        self.raw.recv.side_effect = self.static_dns_reply
        self.probe("nft-ok")
        self.lookup.assert_not_called()
        self.assertEqual([call(("192.168.1.1", 53)), call(("8.8.8.8", 53)), call((FAKE, 443))],
                         self.raw.connect.call_args_list)
        self.assertEqual([call(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, b"ozero-sbox\0")] * 3,
                         self.raw.setsockopt.call_args_list)

    def test_changed_static_configuration_never_claims_verified_dns(self):
        self.resolv = "nameserver 192.168.1.1\n"
        self.static_proof = "--static-proof=" + ALIAS.removeprefix("Ozero sing-box ") + ":15:" + "0" * 64
        self.raw.recv.side_effect = self.static_dns_reply
        self.probe("egress")
        self.assertEqual([call((DNS, 53)), call((FAKE, 443))], self.raw.connect.call_args_list)
        self.lookup.assert_not_called()

    def test_static_configuration_changed_during_https_downgrades_to_unverified(self):
        self.resolv = "nameserver 192.168.1.1\n"
        files = [item.splitlines() for item in (self.resolv, self.nss, self.hosts_file)]
        digest = hashlib.sha256(json.dumps(files, separators=(",", ":"), sort_keys=True).encode()).hexdigest()
        self.static_proof = "--static-proof=" + ALIAS.removeprefix("Ozero sing-box ") + ":15:" + digest
        self.raw.recv.side_effect = self.static_dns_reply
        self.stream.sendall.side_effect = lambda _: setattr(self, "hosts_file", "127.0.0.1 ipapi.co\n")
        self.probe("egress")
        self.lookup.assert_not_called()

    def test_static_dns_proves_bound_transport_without_claiming_system_dns_is_verified(self):
        self.dns = PREFIX
        self.resolv = "nameserver 192.0.2.53\n"
        self.raw.recv.side_effect = self.static_dns_reply
        self.probe("egress")
        self.lookup.assert_not_called()
        self.assertEqual([call((DNS, 53)), call((FAKE, 443))], self.raw.connect.call_args_list)
        self.assertEqual([call((SOURCE, 0)), call((SOURCE, 0))], self.raw.bind.call_args_list)
        self.assertEqual([call(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, b"ozero-sbox\0")] * 2,
                         self.raw.setsockopt.call_args_list)
        self.assertIn(b"\x05ipapi\x02co\x00", self.raw.send.call_args.args[0])

    def test_static_dns_never_uses_unbound_resolution_or_accepts_invalid_reply(self):
        for resolv in ("nameserver", ""):
            self.resolv = resolv
            self.probe("unavailable")
        self.resolv = "nameserver 127.0.0.1"
        self.raw.recv.side_effect = lambda size: self.static_dns_reply(size)[:-1]
        self.probe("unavailable")
        self.lookup.assert_not_called()
        self.assertTrue(all(args.args == ((DNS, 53),) for args in self.raw.connect.call_args_list))

    def test_static_dns_rejects_mismatched_headers_and_malformed_names_before_any_https(self):
        self.resolv = "nameserver 192.0.2.53"
        self.hosts = HOSTS[:1]
        def malformed_reply(kind):
            request = self.raw.send.call_args.args[0]
            transaction = struct.unpack_from("!H", request)[0]
            header = struct.pack("!6H", transaction, 0x8180, 1, 1, 0, 0)
            question = request[12:]
            answer = struct.pack("!HHIH", 1, 1, 30, 4) + socket.inet_aton(FAKE)
            cases = {
                "short-header": b"short",
                "wrong-transaction": struct.pack("!H", transaction ^ 1) + header[2:] + question + b"\xc0\x0c" + answer,
                "truncated-header": header + question + b"\xc0\x0c" + answer[:7],
                "missing-name": header + question,
                "out-of-bounds-pointer": header + question + b"\xc0\xff" + answer,
                "invalid-label": header + question + b"\x40" + answer,
                "too-many-labels": header + question + b"\x01a" * 128 + b"\x00" + answer,
                "oversized-datagram": b"x" * 4097,
            }
            return cases[kind]
        for kind in ("short-header", "wrong-transaction", "truncated-header", "missing-name",
                     "out-of-bounds-pointer", "invalid-label", "too-many-labels", "oversized-datagram"):
            with self.subTest(kind=kind):
                self.raw.reset_mock()
                self.raw.recv.side_effect = lambda _, kind=kind: malformed_reply(kind)
                self.probe("unavailable")
                self.raw.connect.assert_called_once_with((DNS, 53))
        self.lookup.assert_not_called()
        self.context.wrap_socket.assert_not_called()

    def test_static_dns_accepts_uncompressed_names_and_ignores_unrelated_record_types(self):
        self.resolv = "nameserver 192.0.2.53"
        self.hosts = HOSTS[:1]
        def reply(_):
            request = self.raw.send.call_args.args[0]
            transaction = struct.unpack_from("!H", request)[0]
            question = request[12:]
            header = struct.pack("!6H", transaction, 0x8180, 1, 2, 0, 0)
            name = question[:-4]
            unrelated = name + struct.pack("!HHIH", 16, 1, 30, 1) + b"\x00"
            answer = name + struct.pack("!HHIH", 1, 1, 30, 4) + socket.inet_aton(FAKE)
            return header + question + unrelated + answer
        self.raw.recv.side_effect = reply
        self.probe("egress")
        self.assertEqual([call((DNS, 53)), call((FAKE, 443))], self.raw.connect.call_args_list)

    def test_static_dns_bind_denial_and_nonconnect_errors_do_not_claim_failed_tunnel(self):
        self.resolv = "nameserver 192.0.2.53"
        self.raw.setsockopt.side_effect = PermissionError()
        self.probe("unavailable")
        self.raw.send.assert_not_called()
        self.lookup.assert_not_called()
        self.resolv = "nameserver 127.0.0.53"
        self.raw.setsockopt.side_effect = None
        self.raw.connect.side_effect = OSError(errno.ENETUNREACH, "bound route unreachable")
        self.probe("endpoints")
        self.raw.connect.side_effect = OSError(errno.EIO, "local I/O")
        self.probe("unavailable")

    def test_static_invalid_resolver_route_does_not_send_dns(self):
        self.resolv = "nameserver 192.0.2.53"
        self.routes[DNS] = "eth0"
        self.probe("route")
        self.lookup.assert_not_called()
        self.raw.send.assert_not_called()

    def test_wrong_resolver_or_missing_catchall_fails_before_dns(self):
        self.dns = PREFIX + "192.0.2.1"
        self.probe("dns")
        self.dns = PREFIX + DNS
        self.domains = PREFIX + "lan"
        self.probe("dns")
        self.lookup.assert_not_called()

    def test_wrong_resolver_route_and_wrong_source_fail_before_dns(self):
        self.routes[DNS] = "eth0"
        self.probe("route")
        self.routes[DNS] = TUN
        self.prefsrc = "10.0.0.9"
        self.probe("route")
        self.lookup.assert_not_called()

    def test_real_dns_address_or_repeated_resolution_failure_never_connects(self):
        self.lookup.return_value = [(2, 1, 6, "", ("8.8.8.8", 443))]
        self.probe("unavailable")
        self.lookup.side_effect = socket.gaierror(socket.EAI_AGAIN, "temporary failure")
        self.probe("unavailable")
        self.socket.assert_not_called()

    def test_split_or_negative_dns_results_do_not_break_local_tunnels(self):
        self.lookup.side_effect = socket.gaierror(socket.EAI_NONAME, "not found")
        self.probe("unavailable")
        self.hosts = HOSTS[1:]
        self.lookup.side_effect = socket.gaierror(socket.EAI_AGAIN, "temporary failure")
        self.probe("unavailable")
        self.socket.assert_not_called()

    def test_stale_pre_tunnel_answer_is_skipped_before_trying_another_service(self):
        self.lookup.side_effect = [
            [(2, 1, 6, "", ("8.8.8.8", 443))],
            [(2, 1, 6, "", (FAKE, 443))],
        ]
        self.probe("ok")
        self.raw.connect.assert_called_once_with((FAKE, 443))
        self.context.wrap_socket.assert_called_once_with(self.raw, server_hostname=HOSTS[1])

    def test_foreign_https_route_and_replaced_lease_block_connect(self):
        self.routes[FAKE] = "eth0"
        self.probe("route")
        self.routes[FAKE] = TUN
        self.index.side_effect = [15, 16]
        self.probe("route")
        self.socket.assert_not_called()

    def test_replaced_tunnel_after_https_cannot_pass_verification(self):
        self.index.side_effect = [15, 15, 16]
        self.probe("route")

    def test_missing_bind_permission_never_retries_unbound(self):
        self.raw.setsockopt.side_effect = PermissionError()
        self.probe("unavailable")
        self.socket.assert_called_once()
        self.raw.connect.assert_not_called()

    def test_tls_failure_and_nonpublic_or_oversized_responses_are_inconclusive(self):
        self.hosts = HOSTS[:1]
        for body in ({"ip": "10.1.1.1"}, {"ip": 10}, {"ip": "224.1.1.1"}, b"not-json", b"a" * 16385):
            self.stream.makefile.return_value = response(body)
            self.probe("unavailable")
        self.context.wrap_socket.side_effect = ssl.SSLCertVerificationError()
        self.probe("unavailable")

    def test_failed_geo_services_fall_back_to_cloudflare_trace_without_breaking_the_tunnel(self):
        self.hosts = ALL_HOSTS
        self.stream.makefile.side_effect = [
            response({"error": "rate limited"}, status=429),
            response(b"busy", status=503),
            response(b"fl=1\nh=www.cloudflare.com\nip=8.8.4.4\nloc=nl\nwarp=off\n"),
        ]
        self.assertEqual(self.probe("ok"), {"ip": "8.8.4.4", "country": "", "countryCode": "NL", "city": ""})
        self.assertIn(
            b"GET /cdn-cgi/trace HTTP/1.1\r\nHost: www.cloudflare.com\r\n",
            self.stream.sendall.call_args.args[0],
        )

    def test_ipify_is_the_last_plain_address_fallback(self):
        self.hosts = ALL_HOSTS
        self.stream.makefile.side_effect = [
            response(b"no", status=429),
            response(b"no", status=429),
            response(b"ip=10.0.0.1\nloc=XX\n"),
            response({"ip": "1.0.0.1"}),
        ]
        self.assertEqual(self.probe("ok"), {"ip": "1.0.0.1", "country": "", "countryCode": "", "city": ""})
        self.assertIn(b"GET /?format=json HTTP/1.1\r\nHost: api.ipify.org\r\n", self.stream.sendall.call_args.args[0])

    def test_one_failed_dns_lookup_among_several_services_is_not_a_dns_failure(self):
        self.hosts = ALL_HOSTS
        self.lookup.side_effect = [
            socket.gaierror(socket.EAI_AGAIN, "temporary failure"),
            socket.gaierror(socket.EAI_AGAIN, "temporary failure"),
            socket.gaierror(socket.EAI_AGAIN, "temporary failure"),
            [(2, 1, 6, "", (FAKE, 443))],
        ]
        self.probe("ok")
        self.context.wrap_socket.assert_called_once_with(self.raw, server_hostname="api.ipify.org")

    def test_failed_service_lookups_are_inconclusive(self):
        self.hosts = ALL_HOSTS
        self.lookup.side_effect = socket.gaierror(socket.EAI_AGAIN, "temporary failure")
        self.probe("unavailable")
        self.assertEqual(self.lookup.call_count, len(ALL_HOSTS))
        self.socket.assert_not_called()

    def test_multiple_proven_route_https_connection_failures_are_distinct_from_http_outages(self):
        self.hosts = HOSTS
        self.raw.connect.side_effect = ConnectionRefusedError()
        self.probe("endpoints")
        self.hosts = HOSTS[:1]
        self.probe("unavailable")
        self.hosts = HOSTS
        self.raw.connect.side_effect = None
        self.context.wrap_socket.side_effect = ssl.SSLCertVerificationError()
        self.probe("unavailable")

    def test_unknown_endpoint_is_rejected_before_any_known_endpoint_is_contacted(self):
        self.hosts = [HOSTS[0], "unsupported.example"]
        self.probe("unavailable")
        self.assertEqual(self.reason, "checker")
        self.lookup.assert_not_called()
        self.socket.assert_not_called()

    def test_network_failures_with_dns_skip_or_duplicate_host_are_inconclusive(self):
        self.hosts = ALL_HOSTS
        self.lookup.side_effect = [
            socket.gaierror(socket.EAI_AGAIN, "temporary failure"),
            *[[(2, 1, 6, "", (FAKE, 443))]] * (len(ALL_HOSTS) - 1),
        ]
        self.raw.connect.side_effect = ConnectionRefusedError()
        self.probe("unavailable")
        self.assertEqual(self.raw.connect.call_count, len(ALL_HOSTS) - 1)

        self.lookup.side_effect = None
        self.hosts = [HOSTS[0], HOSTS[0]]
        self.probe("unavailable")

    def test_all_services_unreachable_is_inconclusive_not_a_teardown(self):
        self.hosts = ALL_HOSTS
        self.stream.makefile.side_effect = [response(b"no", status=429)] * len(ALL_HOSTS)
        self.probe("unavailable")

    def test_malformed_trace_is_inconclusive(self):
        self.hosts = ["www.cloudflare.com"]
        for body in (b"loc=NL\n", b"\xff\xfe"):
            self.stream.makefile.side_effect = None
            self.stream.makefile.return_value = response(body)
            self.probe("unavailable")
