"""Non-privileged checks for the WARP lab's isolation and broker input."""

import base64
import ipaddress
from pathlib import Path
import runpy
import secrets
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock

smoke = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_warp.py"))))
helper = SimpleNamespace(**runpy.run_path(str(Path(__file__).resolve().parents[1] / "linux/ozero-net-helper")))


class WarpLabTest(unittest.TestCase):
    def test_bridge_pair_preserves_isolation_and_avoids_all_helper_return_addresses(self):
        run_ip = mock.Mock()
        with mock.patch.dict(smoke.create_bridge_pair.__globals__, create_pair=mock.Mock(return_value=("c", "p"))), \
                mock.patch.object(smoke.deb, "run_ip", run_ip):
            self.assertEqual(("c", "p"), smoke.create_bridge_pair())
        self.assertEqual(run_ip.call_args_list, [
            mock.call("c", "address", "del", "192.0.2.1/30", "dev", "lab0"),
            mock.call("c", "address", "add", smoke.BRIDGE_CLIENT + "/30", "dev", "lab0"),
            mock.call("p", "address", "del", smoke.ENDPOINT + "/30", "dev", "lab1"),
            mock.call("p", "address", "add", smoke.BRIDGE_ENDPOINT + "/30", "dev", "lab1"),
        ])
        physical = ipaddress.ip_network(smoke.BRIDGE_CLIENT + "/30", strict=False)
        self.assertIn(ipaddress.ip_address(smoke.BRIDGE_ENDPOINT), physical)
        guards = helper.planned_bridge_return_guards({"bridgeRouteTables": [20300, 20301, 20302]})
        for operation in guards:
            address = ipaddress.ip_interface(operation["value"]).ip
            if address.version == 4:
                self.assertNotIn(address, physical)

    def test_client_peer_routes_reject_missing_changed_and_additional_prefixes_without_logging_keys(self):
        command = mock.Mock(return_value="peer-key\t0.0.0.0/0")
        with mock.patch.dict(smoke.require_client_peer_routes.__globals__, command=command):
            smoke.require_client_peer_routes("lab", "awg", "peer-key")
            command.assert_called_once_with(*smoke.netns("lab"), "awg", "show", smoke.CLIENT, "allowed-ips")
            for invalid in ("", "peer-key\t(none)", "other-key\t0.0.0.0/0", "peer-key\t0.0.0.0/1",
                            "peer-key\t0.0.0.0/0 ::/0", "peer-key\t0.0.0.0/0\nother-key\t(none)"):
                command.return_value = invalid
                with self.assertRaisesRegex(RuntimeError, "peer routes") as failure:
                    smoke.require_client_peer_routes("lab", "awg", "peer-key")
                self.assertNotIn("-key", str(failure.exception))

    def test_request_is_accepted_by_the_shipped_validator_and_owns_only_local_endpoint_bypass(self):
        private, public = [base64.b64encode(secrets.token_bytes(32)).decode("ascii") for _ in range(2)]
        payload = smoke.request(helper, private, public)
        validated = helper.validate_session_start_payload(payload, 1000)
        plan = validated["plan"]
        self.assertEqual(["192.0.2.2/32"], plan["bypassRoutes"])
        self.assertEqual(["0.0.0.0/1", "128.0.0.0/1"], plan["tunnelRoutes"])
        self.assertEqual(["10.64.0.1"], validated["dnsServers"])
        self.assertTrue("Endpoint = 192.0.2.2:2408" in validated["profile"])
        self.assertTrue(private not in str(plan))

    def test_refuses_missing_or_reused_namespaces_before_any_command(self):
        for pid, inodes in ((42, []), (1, []), (1, [1, 0, 0]), (1, [0, 1, 0]), (1, [0, 0, 1])):
            with self.subTest(pid=pid, inodes=inodes), \
                    mock.patch.object(smoke.os, "getpid", return_value=pid), \
                    mock.patch.object(smoke.os, "close"), \
                    mock.patch.object(smoke.os, "fstat", side_effect=[SimpleNamespace(st_ino=i) for i in inodes]), \
                    mock.patch.object(smoke.os, "stat", return_value=SimpleNamespace(st_ino=1)), \
                    mock.patch.object(smoke.subprocess, "run") as run:
                with self.assertRaisesRegex(RuntimeError, "namespace"):
                    smoke.isolated(1000, list(range(len(inodes))))
                run.assert_not_called()

    def test_refuses_external_interfaces_or_shared_mounts_before_mounting_runtime(self):
        for links, expected in (([(1, "lo"), (2, "eth0")], "Network namespace"),
                                ([(1, "lo")], "Mount propagation")):
            with self.subTest(links=links), mock.patch.object(smoke.os, "getpid", return_value=1), \
                    mock.patch.object(smoke.os, "close"), \
                    mock.patch.object(smoke.os, "fstat", return_value=SimpleNamespace(st_ino=2)), \
                    mock.patch.object(smoke.os, "stat", return_value=SimpleNamespace(st_ino=1)), \
                    mock.patch.object(smoke.socket, "if_nameindex", return_value=links), \
                    mock.patch.object(Path, "read_text", return_value="1 2 0:1 / / rw shared:1 - ext4 /dev/x rw"), \
                    mock.patch.object(smoke.subprocess, "run") as run:
                with self.assertRaisesRegex(RuntimeError, expected):
                    smoke.isolated(1000, [10, 11, 12])
                run.assert_not_called()

    def test_static_resolver_uses_private_stub_without_editing_host(self):
        with tempfile.TemporaryDirectory() as root:
            runtime = Path(root) / "run"
            runtime.mkdir()
            etc = Path(root) / "etc"
            etc.mkdir()
            config = etc / "resolv.conf"
            config.write_text("nameserver 192.0.2.1\n")
            with mock.patch.dict(smoke.prepare_resolver.__globals__, command=mock.Mock()) as env:
                smoke.prepare_resolver(runtime, etc)
                layer = runtime / "resolver-etc"
                env["command"].assert_called_once_with(
                    "/usr/bin/mount", "-n", "-t", "overlay", "-o", f"ro,lowerdir={layer}:{etc}", "overlay", str(etc))
                self.assertEqual("nameserver 192.0.2.1\n", config.read_text())
                stub = runtime / "systemd/resolve/stub-resolv.conf"
                self.assertTrue((layer / "resolv.conf").samefile(stub))
                with mock.patch.dict(helper.warp_dns_backend.__globals__,
                                     RESOLV_CONF=str(layer / "resolv.conf"), RESOLVECTL_PATH=str(config),
                                     SYSTEMD_RESOLVED_RUNTIME_FILES=(str(stub),)):
                    self.assertEqual("resolved", helper.warp_dns_backend())

    def test_existing_resolved_stub_link_needs_no_overlay(self):
        with tempfile.TemporaryDirectory() as root:
            runtime = Path(root) / "run"
            runtime.mkdir()
            etc = Path(root) / "etc"
            etc.mkdir()
            (etc / "resolv.conf").symlink_to(runtime / "systemd/resolve/stub-resolv.conf")
            with mock.patch.dict(smoke.prepare_resolver.__globals__, command=mock.Mock()) as env:
                smoke.prepare_resolver(runtime, etc)
                env["command"].assert_not_called()
            self.assertTrue((etc / "resolv.conf").is_file())

    def test_latest_handshake_requires_exactly_the_requested_peer(self):
        for output in ("", "other 100", "wanted 100\nother 200", "wanted"):
            with self.subTest(output=output), mock.patch.object(smoke.subprocess, "run",
                    return_value=SimpleNamespace(stdout=output)):
                with self.assertRaisesRegex(RuntimeError, "identity"):
                    smoke.handshake("lab", "awg", "tun", "wanted")

    def test_dns_requires_fresh_ordered_setup_for_the_active_tunnel(self):
        setup = [["dns", smoke.CLIENT, smoke.PEER_IP], ["domain", smoke.CLIENT, "~."],
                 ["default-route", smoke.CLIENT, "yes"]]
        self.assertEqual(smoke.PEER_IP, smoke.active_dns(setup, setup[0][1:]))
        for calls, state in (([], setup[0][1:]), (setup[::-1], setup[0][1:]),
                             (setup, ["other", smoke.PEER_IP]), (setup, [smoke.CLIENT, smoke.ENDPOINT]),
                             (setup + [["revert", smoke.CLIENT]], setup[0][1:]),
                             (setup + [["dns", smoke.CLIENT, smoke.ENDPOINT]], setup[0][1:])):
            with self.subTest(calls=calls, state=state), self.assertRaisesRegex(RuntimeError, "DNS"):
                smoke.active_dns(calls, state)

    def test_dns_response_requires_the_exact_fresh_a_question(self):
        name = "a1.test"
        query = bytes.fromhex("12340100000100000000000002613104746573740000010001")
        answer = smoke.dns_answer(query, name)
        self.assertEqual(bytes.fromhex("123481800001000100000000") + query[12:] +
                         bytes.fromhex("c00c00010001000000000004c6336432"), answer)
        for invalid in (query[:11], query[:-1], query.replace(b"a1", b"b2"),
                        query[:-4] + bytes.fromhex("001c0001"), answer,
                        query[:11] + b"\x01" + query[12:] + bytes.fromhex("00002904d0000000000000")):
            with self.subTest(invalid=invalid), self.assertRaisesRegex(RuntimeError, "DNS"):
                smoke.dns_answer(invalid, name)

    def test_traffic_probe_rejects_either_half_bypassing_warp_or_recursive_endpoint(self):
        for devices in (["lab0"], [smoke.CLIENT, "lab0"], [smoke.CLIENT] * 3):
            routes = ['[{"dev":"%s"}]' % device for device in devices]
            with self.subTest(devices=devices), mock.patch.object(smoke.deb, "run_ip", side_effect=routes), \
                    mock.patch.object(smoke.subprocess, "Popen") as start:
                with self.assertRaisesRegex(RuntimeError, "route"):
                    smoke.verify_traffic("client", "peer", None, smoke.PEER_IP)
                start.assert_not_called()

    def test_cleanup_rejects_unreserved_policy_changes(self):
        with mock.patch.object(smoke.deb, "assert_interface_absent"), \
                mock.patch.object(smoke.deb, "assert_network_state"), \
                mock.patch.object(smoke.deb, "assert_state_absent"), \
                mock.patch.object(smoke.deb, "network_policy_state", return_value={"-6": {"rules": []}}):
            with self.assertRaisesRegex(RuntimeError, "Routing policy"):
                smoke.assert_clean("client", "lease", helper, {"-6": {"rules": [{"priority": 32766}]}},
                                   None, None)

    def test_ready_reports_only_the_error_code(self):
        smoke.require_ready({"ok": True, "result": {"ready": "READY"}})
        for code, expected in (("DNS_FAILED", "DNS_FAILED"), ("secret value", "INVALID_RESPONSE"),
                               (None, "INVALID_RESPONSE")):
            with self.subTest(code=code), self.assertRaisesRegex(RuntimeError, expected):
                smoke.require_ready({"ok": False, "error_code": code})

    def test_client_rejects_unexpected_dns_result_before_connecting(self):
        with mock.patch.object(smoke.socket, "getaddrinfo", return_value=[(0, 0, 0, "", (smoke.ENDPOINT, 30432))]), \
                mock.patch.object(smoke.socket, "create_connection") as connect:
            with self.assertRaisesRegex(RuntimeError, "DNS answer"):
                smoke.send_probe("probe.test")
            smoke.socket.getaddrinfo.assert_called_once_with(
                "probe.test.", 30432, smoke.socket.AF_INET, smoke.socket.SOCK_STREAM)
            connect.assert_not_called()
