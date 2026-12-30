import importlib.util
import ipaddress
import json
import socket
import struct
import subprocess
import tempfile
import unittest
from io import BytesIO
from pathlib import Path
from unittest import mock


SMOKE_PATH = Path(__file__).with_name("smoke_singbox_bridge_fakeip.py")
SPEC = importlib.util.spec_from_file_location("bridge_fakeip_smoke", SMOKE_PATH)
SMOKE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(SMOKE)
WINDOWS_SMOKE_PATH = SMOKE_PATH.with_name("smoke_singbox_bridge_windows.py")
WINDOWS_SPEC = importlib.util.spec_from_file_location("bridge_windows_smoke", WINDOWS_SMOKE_PATH)
WINDOWS_SMOKE = importlib.util.module_from_spec(WINDOWS_SPEC)
WINDOWS_SPEC.loader.exec_module(WINDOWS_SMOKE)


class BridgeSmokeDiagnosticsTest(unittest.TestCase):
    def test_linux_packet_trace_waits_for_capture_worker_readiness(self):
        process = mock.Mock()
        process.poll.return_value = None
        process.returncode = None

        def start_capture(command, **kwargs):
            ready_argument = command.index("--packet-capture-ready-file") + 1
            Path(command[ready_argument]).touch()
            return process

        with mock.patch.object(SMOKE.subprocess, "Popen", side_effect=start_capture):
            trace = SMOKE.start_packet_trace("ozero-peer-ns", "ozero-peer")

        self.assertTrue(trace["ready"])
        self.assertIs(trace["process"], process)
        readiness_file = Path(trace["readiness_file"])
        self.assertTrue(readiness_file.is_file())

        process.poll.return_value = 0
        process.returncode = 0
        SMOKE.close_packet_traces([trace])
        self.assertFalse(readiness_file.exists())
        self.assertTrue(trace["output"].closed)

    def test_linux_packet_trace_worker_signals_ready_only_after_binding(self):
        events = []
        capture = mock.MagicMock()
        capture.__enter__.return_value = capture
        capture.bind.side_effect = lambda address: events.append(("bind", address))
        capture.recvfrom.side_effect = KeyboardInterrupt

        with tempfile.TemporaryDirectory(prefix="ozero-packet-trace-test-") as directory:
            readiness_file = Path(directory) / "ready"
            touch_file = Path.touch

            def mark_ready(path):
                events.append(("ready", str(path)))
                return touch_file(path)

            with mock.patch.object(SMOKE.socket, "socket", return_value=capture):
                with mock.patch.object(
                    SMOKE.Path,
                    "touch",
                    new=mark_ready,
                ):
                    with self.assertRaises(KeyboardInterrupt):
                        SMOKE.packet_trace_worker("ozero-peer", str(readiness_file))

            self.assertEqual(
                [
                    ("bind", ("ozero-peer", SMOKE.socket.htons(0x0003))),
                    ("ready", str(readiness_file)),
                ],
                events,
            )
            self.assertTrue(readiness_file.is_file())

    def test_linux_packet_trace_cli_passes_readiness_file_to_worker(self):
        readiness_file = "/tmp/ozero-packet-trace-ready-test"
        with mock.patch.object(
            SMOKE.sys,
            "argv",
            [
                "smoke_singbox_bridge_fakeip.py",
                "--packet-capture-interface",
                "ozero-peer",
                "--packet-capture-ready-file",
                readiness_file,
            ],
        ):
            with mock.patch.object(SMOKE, "packet_trace_worker") as worker:
                SMOKE.main()

        worker.assert_called_once_with("ozero-peer", readiness_file)

    def test_linux_packet_trace_startup_timeout_is_reported_without_leaking_resources(self):
        process = mock.Mock()
        process.poll.return_value = None
        process.returncode = -15

        with mock.patch.object(SMOKE.subprocess, "Popen", return_value=process):
            with mock.patch.object(SMOKE.time, "monotonic", side_effect=[0, 0, 6]):
                with mock.patch.object(SMOKE.time, "sleep"):
                    trace = SMOKE.start_packet_trace(None, "ozero-host")

        self.assertFalse(trace["ready"])
        self.assertIn("did not become ready within 5s", trace["result"])
        process.terminate.assert_called_once()
        process.wait.assert_called_once_with(timeout=2)

        readiness_file = Path(trace["readiness_file"])
        SMOKE.close_packet_traces([trace])
        self.assertFalse(readiness_file.exists())
        self.assertTrue(trace["output"].closed)

    def test_linux_bridge_packet_trace_identifies_ipv4_and_ipv6_tcp_handshakes(self):
        def frame(source, destination, source_port, destination_port, flags):
            tcp = bytearray(20)
            struct.pack_into("!HH", tcp, 0, source_port, destination_port)
            tcp[12] = 5 << 4
            tcp[13] = flags
            if ":" in source:
                ethernet = b"\x00" * 12 + struct.pack("!H", 0x86DD)
                ip_header = bytearray(40)
                ip_header[0] = 0x60
                struct.pack_into("!H", ip_header, 4, len(tcp))
                ip_header[6] = socket.IPPROTO_TCP
                ip_header[7] = 64
                ip_header[8:24] = socket.inet_pton(socket.AF_INET6, source)
                ip_header[24:40] = socket.inet_pton(socket.AF_INET6, destination)
            else:
                ethernet = b"\x00" * 12 + struct.pack("!H", 0x0800)
                ip_header = bytearray(20)
                ip_header[0] = 0x45
                struct.pack_into("!H", ip_header, 2, len(ip_header) + len(tcp))
                ip_header[8] = 64
                ip_header[9] = socket.IPPROTO_TCP
                ip_header[12:16] = socket.inet_pton(socket.AF_INET, source)
                ip_header[16:20] = socket.inet_pton(socket.AF_INET, destination)
            return ethernet + ip_header + tcp

        ipv4 = SMOKE.summarize_tcp_frame(
            frame("172.20.0.1", "10.254.254.2", 40000, SMOKE.DESTINATION_PORT, 0x02),
            "ozero-host",
            getattr(socket, "PACKET_OUTGOING", 4),
        )
        ipv6 = SMOKE.summarize_tcp_frame(
            frame("fd42:4243::1", "fd42:4242::2", SMOKE.DESTINATION_PORT, 40000, 0x12),
            "ozero-peer",
            0,
        )

        self.assertEqual(
            {
                "interface": "ozero-host",
                "direction": "outgoing",
                "source": "172.20.0.1:40000",
                "destination": "10.254.254.2:18443",
                "flags": "SYN",
            },
            ipv4,
        )
        self.assertEqual("SYN+ACK", ipv6["flags"])
        self.assertEqual("incoming", ipv6["direction"])
        self.assertIsNone(
            SMOKE.summarize_tcp_frame(
                frame("172.20.0.1", "10.254.254.2", 40000, 443, 0x02),
                "ozero-host",
                getattr(socket, "PACKET_OUTGOING", 4),
            )
        )

    def test_linux_bridge_smoke_uses_singbox_generated_tun_interface_name(self):
        self.assertEqual("ozbb12340", SMOKE.bridge_tun_interface_name("ozbb1234"))

    def test_isolated_bridge_peer_subnet_does_not_overlap_singbox_bridge_port_pool(self):
        peer_network = ipaddress.ip_network(f"{SMOKE.HOST_IPV4}/24", strict=False)
        self.assertIn(ipaddress.ip_address(SMOKE.PEER_IPV4), peer_network)
        self.assertNotIn(ipaddress.ip_address(SMOKE.HOST_IPV4), ipaddress.ip_network("192.0.2.0/24"))
        self.assertNotIn(ipaddress.ip_address(SMOKE.PEER_IPV4), ipaddress.ip_network("192.0.2.0/24"))
        # sing-box v1.14.6 allocates bridgeInet6Base (::1) plus an index in [0, 253].
        bridge_ipv6_port_pool = ipaddress.ip_network("2001:db8::/120")
        self.assertNotIn(ipaddress.ip_address(SMOKE.HOST_IPV6), bridge_ipv6_port_pool)
        self.assertNotIn(ipaddress.ip_address(SMOKE.PEER_IPV6), bridge_ipv6_port_pool)

    def test_tun_link_readiness_requires_the_kernel_up_flag(self):
        down = subprocess.CompletedProcess(
            args=[], returncode=0, stdout='[{"ifname":"ozbt1234","flags":["POINTOPOINT"]}]', stderr=""
        )
        up = subprocess.CompletedProcess(
            args=[], returncode=0, stdout='[{"ifname":"ozbt1234","flags":["POINTOPOINT","UP"]}]', stderr=""
        )

        with mock.patch.object(SMOKE, "run", side_effect=[down, up]):
            self.assertFalse(SMOKE.interface_is_up("ozbt1234"))
            self.assertTrue(SMOKE.interface_is_up("ozbt1234"))

    def test_wait_for_tun_link_until_kernel_marks_it_up(self):
        process = mock.Mock()
        process.poll.return_value = None
        log_file = BytesIO()

        with mock.patch.object(SMOKE, "interface_is_up", side_effect=[False, True]):
            with mock.patch.object(SMOKE.time, "monotonic", side_effect=[0, 0, 1]):
                with mock.patch.object(SMOKE.time, "sleep"):
                    SMOKE.wait_for_interface_up("ozbt1234", process, log_file)

    def test_wait_for_tun_link_fails_with_runtime_log_when_singbox_exits(self):
        process = mock.Mock()
        process.poll.return_value = 1
        log_file = BytesIO(b"tun initialization failed\n")

        with self.assertRaises(RuntimeError) as failure:
            SMOKE.wait_for_interface_up("ozbt1234", process, log_file)

        self.assertIn("before its TUN interface became UP", str(failure.exception))
        self.assertIn("tun initialization failed", str(failure.exception))

    def test_bridge_smoke_captures_route_decisions_in_its_failure_log(self):
        config = SMOKE.build_config("tun-test", "bridge-test", "peer0", 20300, 18000)

        self.assertEqual(config["log"]["level"], "debug")
        self.assertEqual(config["route"]["final"], "block")
        self.assertEqual(config["route"]["rules"][0]["action"], "hijack-dns")
        self.assertEqual(config["route"]["rules"][0]["protocol"], ["dns"])
        self.assertEqual(config["route"]["rules"][1]["port"], [53])
        self.assertEqual(config["route"]["rules"][1]["action"], "hijack-dns")
        self.assertEqual(config["route"]["rules"][2]["action"], "resolve")
        bridge_rule = config["route"]["rules"][3]
        self.assertEqual(bridge_rule["preferred_by"], ["bridge"])

    def test_linux_smoke_bridge_priority_precedes_helper_tunnel_capture_rule(self):
        helper = SMOKE.NETWORK_HELPER
        config = SMOKE.build_config(
            "tun-test",
            "bridge-test",
            "peer0",
            helper.BRIDGE_TABLE_INDEX_BASE,
            helper.BRIDGE_RULE_INDEX_BASE,
        )

        self.assertEqual(helper.BRIDGE_RULE_INDEX_BASE, config["outbounds"][0]["iproute2_rule_index"])
        self.assertEqual(19_000, helper.TUNNEL_PRIORITY)
        self.assertLess(helper.BRIDGE_RULE_INDEX_BASE + 1, helper.TUNNEL_PRIORITY)

    def test_linux_fakeip_smoke_installs_tunnel_capture_guard_at_helper_priority(self):
        helper = SMOKE.NETWORK_HELPER
        owned = []
        with mock.patch.object(SMOKE, "run") as run:
            SMOKE.install_tunnel_capture_guard(owned, "tun-test")

        self.assertEqual(
            [
                ["ip", "-4", "route", "add", "unreachable", "default", "table", str(helper.ROUTE_TABLE), "metric", str(helper.ROUTE_GUARD_METRIC)],
                ["ip", "-4", "rule", "add", "iif", "tun-test", "lookup", str(helper.ROUTE_TABLE), "priority", str(helper.TUNNEL_PRIORITY)],
                ["ip", "-6", "route", "add", "unreachable", "default", "table", str(helper.ROUTE_TABLE), "metric", str(helper.ROUTE_GUARD_METRIC)],
                ["ip", "-6", "rule", "add", "iif", "tun-test", "lookup", str(helper.ROUTE_TABLE), "priority", str(helper.TUNNEL_PRIORITY)],
            ],
            [entry.args[0] for entry in run.call_args_list],
        )
        self.assertEqual([("-4", "route"), ("-4", "rule"), ("-6", "route"), ("-6", "rule")], owned)

    def test_bridge_route_lookup_uses_longest_prefix_and_requires_expected_egress(self):
        self.assertTrue(
            SMOKE.bridge_route_selects_egress(
                [
                    {"dst": "default", "dev": "fallback-peer"},
                    {"dst": "10.254.254.0/24", "dev": "ozero-peer"},
                ],
                "10.254.254.2",
                "ozero-peer",
            )
        )
        self.assertFalse(
            SMOKE.bridge_route_selects_egress(
                [
                    {"dst": "default", "dev": "ozero-peer"},
                    {"dst": "10.254.254.0/24", "dev": "wrong-peer"},
                ],
                "10.254.254.2",
                "ozero-peer",
            )
        )
        self.assertFalse(
            SMOKE.bridge_route_selects_egress(
                [{"dst": "default", "type": "blackhole"}],
                "10.254.254.2",
                "ozero-peer",
            )
        )
        self.assertFalse(
            SMOKE.bridge_route_selects_egress(
                [{"dst": "10.254.254.0/24", "dev": "ozero-peer", "type": "unreachable"}],
                "10.254.254.2",
                "ozero-peer",
            )
        )
        self.assertFalse(
            SMOKE.bridge_route_selects_egress(
                [{"dst": "10.254.253.0/24", "dev": "ozero-peer"}],
                "10.254.254.2",
                "ozero-peer",
            )
        )
        self.assertFalse(
            SMOKE.bridge_route_selects_egress(
                [
                    {"dst": "default", "dev": "ozero-peer"},
                    {"dst": "10.254.254.2/32", "dev": "wrong-peer", "metric": "invalid"},
                ],
                "10.254.254.2",
                "ozero-peer",
            )
        )
        self.assertFalse(
            SMOKE.bridge_route_selects_egress(
                [
                    {"dst": "10.254.254.2/32", "dev": "wrong-peer", "metric": 5},
                    {"dst": "10.254.254.2/32", "dev": "ozero-peer", "metric": 10},
                ],
                "10.254.254.2",
                "ozero-peer",
            )
        )

    def test_bridge_route_lookup_requires_all_nexthops_to_use_expected_egress(self):
        self.assertTrue(
            SMOKE.bridge_route_selects_egress(
                [{
                    "dst": "10.254.254.0/24",
                    "nexthops": [
                        {"dev": "ozero-peer"},
                        {"dev": "ozero-peer"},
                    ],
                }],
                "10.254.254.2",
                "ozero-peer",
            )
        )
        self.assertFalse(
            SMOKE.bridge_route_selects_egress(
                [{
                    "dst": "10.254.254.0/24",
                    "nexthops": [
                        {"dev": "ozero-peer"},
                        {"dev": "wrong-peer"},
                    ],
                }],
                "10.254.254.2",
                "ozero-peer",
            )
        )

    def test_bridge_route_readiness_matches_ipv6_peer_routes(self):
        self.assertTrue(
            SMOKE.bridge_route_selects_egress(
                [{"dst": "fd42:4242::/64", "dev": "ozero-peer"}],
                "fd42:4242::2",
                "ozero-peer",
            )
        )

    def test_linux_bridge_egress_verification_reads_destination_route_from_custom_table(self):
        routes = subprocess.CompletedProcess(
            [],
            0,
            json.dumps([
                {"dst": "default", "dev": "fallback-peer"},
                {"dst": "10.254.254.0/24", "dev": "ozero-peer", "protocol": "kernel"},
            ]),
            "",
        )
        with mock.patch.object(SMOKE, "run", return_value=routes) as run:
            SMOKE.verify_bridge_egress_route("10.254.254.2", "bridge-test", "ozero-peer", 20300, 4)

        run.assert_called_once_with(["ip", "-j", "-4", "route", "show", "table", "20300"], check=False)

    def test_linux_bridge_egress_verification_rejects_more_specific_blackhole_route(self):
        routes = subprocess.CompletedProcess(
            [],
            0,
            json.dumps([
                {"dst": "default", "dev": "ozero-peer"},
                {"dst": "10.254.254.0/24", "type": "blackhole"},
            ]),
            "",
        )
        rules = subprocess.CompletedProcess([], 0, "18000: iif bridge-test lookup 20300", "")
        bridge_link = subprocess.CompletedProcess([], 0, '[{"ifname":"bridge-test","flags":["UP"]}]', "")
        egress_link = subprocess.CompletedProcess([], 0, '[{"ifname":"ozero-peer","flags":["UP"]}]', "")
        log_file = BytesIO(b"bridge egress route sync failed\n")

        with mock.patch.object(
            SMOKE, "run", side_effect=[routes, rules, bridge_link, egress_link]
        ):
            with self.assertRaises(RuntimeError) as failure:
                SMOKE.verify_bridge_egress_route(
                    "10.254.254.2", "bridge-test", "ozero-peer", 20300, 4, log_file=log_file
                )

        message = str(failure.exception)
        self.assertIn("route table 20300", message)
        self.assertIn("ip -4 rule show", message)
        self.assertIn('"type": "blackhole"', message)
        self.assertIn("bridge egress route sync failed", message)

    def test_linux_fakeip_timeout_collects_bounded_host_and_peer_state(self):
        context = {
            "bridge_tun_name": "bridge-test0",
            "tun_name": "tun-test",
            "egress_interface": "ozero-host",
            "namespace": "ozero-peer-ns",
            "peer_interface": "ozero-peer",
            "table_index": 20300,
            "packet_traces": [{"interface": "ozero-peer"}],
        }
        diagnostic = subprocess.CompletedProcess([], 0, "state=" + ("x" * 4000), "")

        with mock.patch.object(SMOKE, "fetch", side_effect=TimeoutError("timed out")):
            with mock.patch.object(
                SMOKE,
                "collect_packet_trace_diagnostics",
                return_value='ozero-peer: {"destination":"10.254.254.2:18443","flags":"SYN"}',
            ) as packet_trace:
                with mock.patch.object(
                    SMOKE, "run_diagnostic_command", return_value=diagnostic
                ) as run:
                    with self.assertRaisesRegex(
                        RuntimeError,
                        "IPv4 FakeIP a.test failed.*TimeoutError: timed out",
                    ) as failure:
                        SMOKE.fetch_positive(
                            "198.18.0.2",
                            "a.test",
                            "IPv4 FakeIP a.test",
                            BytesIO(b"sing-box bridge log\n"),
                            diagnostics_context=context,
                        )

        message = str(failure.exception)
        self.assertIsInstance(failure.exception.__cause__, TimeoutError)
        self.assertIn("sing-box bridge log", message)
        self.assertIn("ip -j -4 rule show", message)
        self.assertIn("ip -j -4 route show table 20300", message)
        self.assertIn("ip -j -6 route show table 20300", message)
        self.assertIn("ip -s -j link show dev bridge-test0", message)
        self.assertIn("ip -s -j link show dev ozero-host", message)
        self.assertIn("nft -a list table inet sing-box-bridge-test0", message)
        self.assertIn("iptables -w 1 -t nat -L sing-box-bridge-test0 -v -n -x", message)
        self.assertIn("ip -n ozero-peer-ns -s -j link show dev ozero-peer", message)
        self.assertIn("ip -n ozero-peer-ns -j -4 route show table main", message)
        self.assertIn("Bridge TCP packet trace", message)
        self.assertIn('"flags":"SYN"', message)
        self.assertLessEqual(len(message), SMOKE.MAX_LINUX_DIAGNOSTIC_CHARS + 3000)
        self.assertIn("iptables -w 1 -t filter -S FORWARD", message)
        self.assertIn("ip6tables -w 1 -t filter -S FORWARD", message)
        self.assertEqual(run.call_count, 24)
        packet_trace.assert_called_once_with(context)


class BridgeSmokeFirewallAndPlatformDiagnosticsTest(unittest.TestCase):
    def test_forward_allowance_is_scoped_to_bridge_and_peer_link(self):
        commands = []

        def fake_run(command, *, check=True):
            commands.append((list(command), check))
            return subprocess.CompletedProcess(command, 0, "", "")

        owned = []
        with mock.patch.object(SMOKE.shutil, "which", return_value="/usr/sbin/iptables"):
            with mock.patch.object(SMOKE, "run", side_effect=fake_run):
                SMOKE.install_forward_allowance(owned, "ozbb12340", "ozbh1234")

        expected_rules = [
            ["-i", "ozbb12340", "-o", "ozbh1234", "-j", "ACCEPT"],
            ["-i", "ozbh1234", "-o", "ozbb12340", "-j", "ACCEPT"],
        ]
        self.assertEqual(
            commands,
            [
                ([binary, "-w", "5", "-I", "FORWARD", "1", *rule], True)
                for binary in ("iptables", "ip6tables")
                for rule in expected_rules
            ],
        )
        self.assertEqual(
            owned,
            [(binary, rule) for binary in ("iptables", "ip6tables") for rule in expected_rules],
        )

    def test_forward_allowance_skips_missing_firewall_tools(self):
        owned = []
        with mock.patch.object(SMOKE.shutil, "which", return_value=None):
            with mock.patch.object(SMOKE, "run") as run:
                SMOKE.install_forward_allowance(owned, "ozbb12340", "ozbh1234")
        run.assert_not_called()
        self.assertEqual(owned, [])

    def test_forward_allowance_cleanup_removes_and_verifies_every_rule(self):
        rule = ["-i", "ozbb12340", "-o", "ozbh1234", "-j", "ACCEPT"]
        owned = [("iptables", rule), ("ip6tables", rule)]
        commands = []

        def fake_run(command, *, check=True):
            commands.append(list(command))
            return subprocess.CompletedProcess(command, 1 if "-C" in command else 0, "", "")

        with mock.patch.object(SMOKE, "run", side_effect=fake_run):
            SMOKE.remove_forward_allowance(owned)

        self.assertEqual(owned, [])
        self.assertEqual(
            commands,
            [
                ["ip6tables", "-w", "5", "-D", "FORWARD", *rule],
                ["ip6tables", "-w", "5", "-C", "FORWARD", *rule],
                ["iptables", "-w", "5", "-D", "FORWARD", *rule],
                ["iptables", "-w", "5", "-C", "FORWARD", *rule],
            ],
        )

    def test_forward_allowance_cleanup_reports_leftover_rules(self):
        rule = ["-i", "ozbb12340", "-o", "ozbh1234", "-j", "ACCEPT"]
        owned = [("iptables", rule)]
        with mock.patch.object(
            SMOKE, "run", return_value=subprocess.CompletedProcess([], 0, "", "")
        ):
            with self.assertRaisesRegex(RuntimeError, "FORWARD rules remain after cleanup"):
                SMOKE.remove_forward_allowance(owned)
        self.assertEqual(owned, [])

    def test_linux_fakeip_timeout_diagnostic_failures_do_not_mask_probe_error(self):
        with mock.patch.object(SMOKE, "fetch", side_effect=TimeoutError("timed out")):
            with mock.patch.object(
                SMOKE, "run_diagnostic_command", side_effect=FileNotFoundError("ip missing")
            ):
                with self.assertRaisesRegex(
                    RuntimeError,
                    "IPv4 FakeIP a.test failed.*TimeoutError: timed out",
                ) as failure:
                    SMOKE.fetch_positive(
                        "198.18.0.2",
                        "a.test",
                        "IPv4 FakeIP a.test",
                        BytesIO(b"sing-box bridge log\n"),
                        diagnostics_context={
                            "bridge_tun_name": "bridge-test0",
                            "tun_name": "tun-test",
                            "egress_interface": "ozero-host",
                            "namespace": "ozero-peer-ns",
                            "peer_interface": "ozero-peer",
                            "table_index": 20300,
                        },
                    )

        self.assertIsInstance(failure.exception.__cause__, TimeoutError)
        self.assertIn("diagnostic failed: FileNotFoundError: ip missing", str(failure.exception))

    def test_linux_fakeip_smoke_removes_capture_guard_in_reverse_and_verifies_cleanup(self):
        owned = [("-4", "route"), ("-4", "rule"), ("-6", "route"), ("-6", "rule")]
        commands = []

        def fake_run(command, check=True):
            commands.append(command)
            stdout = "[]" if "-j" in command else ""
            return subprocess.CompletedProcess(command, 0, stdout, "")

        with mock.patch.object(SMOKE, "run", side_effect=fake_run):
            SMOKE.remove_tunnel_capture_guard(owned, "tun-test")

        self.assertEqual([], owned)
        self.assertEqual(
            [
                ["ip", "-6", "rule", "del", "iif", "tun-test", "lookup", "20280", "priority", "19000"],
                ["ip", "-6", "route", "del", "unreachable", "default", "table", "20280", "metric", "32767"],
                ["ip", "-4", "rule", "del", "iif", "tun-test", "lookup", "20280", "priority", "19000"],
                ["ip", "-4", "route", "del", "unreachable", "default", "table", "20280", "metric", "32767"],
            ],
            commands[:4],
        )

    def test_linux_fakeip_smoke_cleanup_rejects_a_leaked_capture_rule(self):
        leaked_rule = subprocess.CompletedProcess(
            [],
            0,
            json.dumps([{"priority": 19000, "iif": "tun-test", "table": 20280}]),
            "",
        )
        with mock.patch.object(
            SMOKE,
            "run",
            side_effect=[leaked_rule, subprocess.CompletedProcess([], 0, "", "")],
        ):
            with self.assertRaisesRegex(RuntimeError, "ipv4 tunnel-guard policy rule remains"):
                SMOKE.verify_tunnel_capture_guard_clean("tun-test")

    def test_linux_fakeip_smoke_accepts_only_exact_missing_tunnel_table_response(self):
        missing_v4 = subprocess.CompletedProcess(
            [],
            2,
            "",
            "Error: ipv4: FIB table does not exist.\nDump terminated\n",
        )
        empty_v6 = subprocess.CompletedProcess([], 0, "", "")
        with mock.patch.object(
            SMOKE,
            "run",
            side_effect=[
                subprocess.CompletedProcess([], 0, "[]", ""),
                missing_v4,
                subprocess.CompletedProcess([], 0, "[]", ""),
                empty_v6,
            ],
        ):
            SMOKE.verify_tunnel_capture_guard_clean("tun-test")

    def test_linux_fakeip_smoke_rejects_unexpected_missing_table_error(self):
        unexpected = subprocess.CompletedProcess([], 2, "", "iproute2 failed\n")
        with mock.patch.object(
            SMOKE,
            "run",
            side_effect=[subprocess.CompletedProcess([], 0, "[]", ""), unexpected],
        ):
            with self.assertRaisesRegex(RuntimeError, "ipv4 tunnel-guard route table remains"):
                SMOKE.verify_tunnel_capture_guard_clean("tun-test")

    def test_linux_fakeip_preflight_checks_ipv4_and_ipv6_rule_priorities(self):
        commands = []

        def fake_run(command, check=True):
            commands.append(command)
            return subprocess.CompletedProcess(command, 0, "[]" if "-j" in command else "", "")

        with mock.patch.object(SMOKE, "run", side_effect=fake_run):
            SMOKE.assert_bridge_slots_unused(20300, 18000)

        self.assertIn(["ip", "-j", "-4", "rule", "show"], commands)
        self.assertIn(["ip", "-j", "-6", "rule", "show"], commands)

    def test_linux_fakeip_preflight_rejects_conflicting_ipv6_tunnel_priority(self):
        def fake_run(command, check=True):
            if command == ["ip", "-j", "-6", "rule", "show"]:
                return subprocess.CompletedProcess(
                    command,
                    0,
                    json.dumps([{"priority": 19000, "iif": "foreign0", "table": "main"}]),
                    "",
                )
            return subprocess.CompletedProcess(command, 0, "[]" if "-j" in command else "", "")

        with mock.patch.object(SMOKE, "run", side_effect=fake_run):
            with self.assertRaisesRegex(RuntimeError, "ipv6.*priority is already in use"):
                SMOKE.assert_bridge_slots_unused(20300, 18000)

    def test_linux_fakeip_route_query_accepts_observed_iproute2_bridge_host_rules(self):
        ipv4_rules = json.dumps([
            {"priority": 18000, "iif": "bridge-test", "table": 20300},
            {"dst": "192.0.2.1", "priority": 18001, "table": "main"},
        ])
        ipv6_rules = json.dumps([
            {"priority": 18000, "iif": "bridge-test", "table": 20300},
            {"dst": "2001:db8::1", "priority": 18001, "table": "main"},
        ])
        empty = subprocess.CompletedProcess([], 0, "[]", "")
        routes = subprocess.CompletedProcess([], 0, '[{"dst":"default","dev":"ozero-peer"}]', "")
        results = [
            empty,
            empty,
            empty,
            empty,
            subprocess.CompletedProcess([], 0, ipv4_rules, ""),
            routes,
            subprocess.CompletedProcess([], 0, ipv6_rules, ""),
            routes,
        ]
        process = mock.Mock()
        process.poll.return_value = None
        with (
            mock.patch.object(SMOKE, "run", side_effect=results) as run,
            mock.patch.object(SMOKE.time, "monotonic", side_effect=[0, 0, 0, 1]),
            mock.patch.object(SMOKE.time, "sleep"),
        ):
            SMOKE.wait_for_bridge_rules_and_tables(
                "bridge-test", "ozero-peer", 20300, 18000, process, BytesIO(), timeout=10
            )

        self.assertEqual(8, run.call_count)

    def test_linux_fakeip_host_rule_matches_exact_ipv4_and_ipv6_bridge_destinations(self):
        self.assertTrue(
            SMOKE.is_host_rule_destination({"dst": SMOKE.BRIDGE_HOST_IPV4}, SMOKE.BRIDGE_HOST_IPV4, 4)
        )
        self.assertTrue(
            SMOKE.is_host_rule_destination(
                {"dst": f"{SMOKE.BRIDGE_HOST_IPV4}/32"}, SMOKE.BRIDGE_HOST_IPV4, 4
            )
        )
        self.assertTrue(
            SMOKE.is_host_rule_destination({"dst": SMOKE.BRIDGE_HOST_IPV6}, SMOKE.BRIDGE_HOST_IPV6, 6)
        )
        self.assertTrue(
            SMOKE.is_host_rule_destination(
                {"dst": f"{SMOKE.BRIDGE_HOST_IPV6}/128"}, SMOKE.BRIDGE_HOST_IPV6, 6
            )
        )

    def test_linux_fakeip_host_rule_rejects_wrong_address_family_or_prefix(self):
        self.assertFalse(SMOKE.is_host_rule_destination({"dst": SMOKE.PEER_IPV4}, SMOKE.BRIDGE_HOST_IPV4, 4))
        self.assertFalse(
            SMOKE.is_host_rule_destination(
                {"dst": f"{SMOKE.BRIDGE_HOST_IPV4}/24"}, SMOKE.BRIDGE_HOST_IPV4, 4
            )
        )
        self.assertFalse(SMOKE.is_host_rule_destination({"dst": SMOKE.BRIDGE_HOST_IPV6}, SMOKE.BRIDGE_HOST_IPV4, 4))
        self.assertFalse(
            SMOKE.is_host_rule_destination(
                {"dst": SMOKE.BRIDGE_HOST_IPV4, "dstlen": 24}, SMOKE.BRIDGE_HOST_IPV4, 4
            )
        )

    def test_linux_fakeip_route_query_rejects_rules_attached_to_inbound_tun(self):
        inbound_rules = json.dumps([
            {"priority": 18000, "iif": "tun-test", "table": 20300},
            {"priority": 18001, "dst": "10.254.254.2", "table": "main"},
        ])
        empty = subprocess.CompletedProcess([], 0, "[]", "")
        routes = subprocess.CompletedProcess([], 0, '[{"dst":"default","dev":"ozero-peer"}]', "")
        process = mock.Mock()
        process.poll.return_value = None
        with (
            mock.patch.object(
                SMOKE,
                "run",
                side_effect=[
                    empty,
                    empty,
                    empty,
                    empty,
                    subprocess.CompletedProcess([], 0, inbound_rules, ""),
                    routes,
                    subprocess.CompletedProcess([], 0, inbound_rules, ""),
                    routes,
                ],
            ),
            mock.patch.object(SMOKE.time, "monotonic", side_effect=[0, 0, 2]),
            mock.patch.object(SMOKE.time, "sleep"),
        ):
            with self.assertRaisesRegex(RuntimeError, "did not become ready"):
                SMOKE.wait_for_bridge_rules_and_tables(
                    "bridge-test", "ozero-peer", 20300, 18000, process, BytesIO(), timeout=1
                )

    def test_linux_fakeip_route_query_rejects_a_main_rule_for_the_wrong_peer(self):
        wrong_peer_rules = json.dumps([
            {"priority": 18000, "iif": "bridge-test", "table": 20300},
            {"priority": 18001, "dst": "10.254.254.3", "table": "main"},
        ])
        routes = subprocess.CompletedProcess([], 0, '[{"dst":"default","dev":"ozero-peer"}]', "")
        process = mock.Mock()
        process.poll.return_value = None
        with (
            mock.patch.object(
                SMOKE,
                "run",
                side_effect=[
                    subprocess.CompletedProcess([], 0, wrong_peer_rules, ""),
                    routes,
                    subprocess.CompletedProcess([], 0, wrong_peer_rules, ""),
                    routes,
                ],
            ),
            mock.patch.object(SMOKE.time, "monotonic", side_effect=[0, 0, 2]),
            mock.patch.object(SMOKE.time, "sleep"),
        ):
            with self.assertRaisesRegex(RuntimeError, '"hostRule": false'):
                SMOKE.wait_for_bridge_rules_and_tables(
                    "bridge-test", "ozero-peer", 20300, 18000, process, BytesIO(), timeout=1
                )

    def test_linux_fakeip_route_query_timeout_includes_singbox_diagnostics(self):
        process = mock.Mock()
        process.poll.return_value = None
        log_file = BytesIO(b"Bridge rule install failed\n")
        with (
            mock.patch.object(SMOKE, "run", return_value=subprocess.CompletedProcess([], 0, "[]", "")),
            mock.patch.object(SMOKE.time, "monotonic", side_effect=[0, 0, 2]),
            mock.patch.object(SMOKE.time, "sleep"),
        ):
            with self.assertRaisesRegex(RuntimeError, "Bridge rule install failed") as failure:
                SMOKE.wait_for_bridge_rules_and_tables(
                    "tun-test", "ozero-peer", 20300, 18000, process, log_file, timeout=1
                )

        self.assertIn('"routeTable": []', str(failure.exception))
        self.assertIn('"hostRule": false', str(failure.exception))

    def test_windows_bridge_smoke_routes_fakeip_domain_in_prematch(self):
        config = WINDOWS_SMOKE.build_config("tun-test", "peer-test")
        rules = config["route"]["rules"]
        bridge_rule = next(rule for rule in rules if rule.get("outbound") == "bridge")

        self.assertEqual(rules[0]["action"], "hijack-dns")
        self.assertEqual(rules[1]["action"], "resolve")
        self.assertEqual(bridge_rule["preferred_by"], ["bridge"])
        self.assertEqual(config["route"]["final"], "block")

    def test_windows_bridge_isolation_preserves_guards_and_reports_exact_conflict(self):
        checks = [
            ("Get-NetAdapter -Name", "ozbt1234", "adapter"),
            ("Get-NetAdapter -Name", "ozbp1234", "adapter"),
            ("Get-NetRoute -DestinationPrefix", WINDOWS_SMOKE.FAKE_IPV4_RANGE, "route"),
            ("Get-NetRoute -DestinationPrefix", f"{WINDOWS_SMOKE.DNS_IPV4}/32", "route"),
            ("Get-NetRoute -DestinationPrefix", "192.0.2.0/30", "route"),
            ("Get-NetRoute -DestinationPrefix", WINDOWS_SMOKE.TUN_IPV4_PREFIX, "route"),
            ("Get-NetIPAddress -IPAddress", WINDOWS_SMOKE.PEER_IPV4, "address"),
            ("Get-NetIPAddress -IPAddress", WINDOWS_SMOKE.EGRESS_IPV4, "address"),
            ("Get-NetIPAddress -IPAddress", WINDOWS_SMOKE.TUN_IPV4, "address"),
        ]
        for code, (query, value, kind) in enumerate(checks, start=11):
            with self.subTest(value=value), mock.patch.object(
                WINDOWS_SMOKE, "powershell", return_value=subprocess.CompletedProcess([], code, "", "")
            ) as shell:
                with self.assertRaises(RuntimeError) as error:
                    WINDOWS_SMOKE.assert_names_unused("ozbt1234", "ozbp1234")
                self.assertIn(f"{kind} {value} is already in use", str(error.exception))
                script = shell.call_args.args[0]
                self.assertIn(f"if ({query} '{value}' -ErrorAction SilentlyContinue) {{ exit {code} }};", script)
                self.assertTrue(script.endswith("exit 0"))

    def test_windows_bridge_isolation_distinguishes_clear_state_and_query_failure(self):
        with mock.patch.object(WINDOWS_SMOKE, "powershell", side_effect=[
            subprocess.CompletedProcess([], 0, "", ""), subprocess.CompletedProcess([], 1, "", "")
        ]):
            WINDOWS_SMOKE.assert_names_unused("ozbt1234", "ozbp1234")
            with self.assertRaisesRegex(RuntimeError, "isolation query failed"):
                WINDOWS_SMOKE.assert_names_unused("ozbt1234", "ozbp1234")

    def test_windows_fakeip_preflight_accepts_the_exact_dns_route_on_expected_tun(self):
        state = {
            "expectedInterfaceIndex": 17,
            "selectedInterfaceIndex": 17,
            "routes": [{"interfaceIndex": 17, "nextHop": "0.0.0.0", "routeMetric": 1}],
        }

        with mock.patch.object(
            WINDOWS_SMOKE,
            "powershell",
            return_value=subprocess.CompletedProcess([], 0, json.dumps(state), ""),
        ) as powershell:
            WINDOWS_SMOKE.verify_dns_route("ozbt1234", WINDOWS_SMOKE.DNS_IPV4)
        script = powershell.call_args.args[0]
        self.assertIn("Get-NetRoute -DestinationPrefix '192.0.2.53/32'", script)
        self.assertIn("Find-NetRoute -RemoteIPAddress '192.0.2.53'", script)

    def test_windows_fakeip_preflight_reports_when_effective_route_uses_another_interface(self):
        state = {
            "expectedInterfaceIndex": 17,
            "selectedInterfaceIndex": 3,
            "routes": [{"interfaceIndex": 17, "nextHop": "0.0.0.0", "routeMetric": 1}],
        }

        with mock.patch.object(
            WINDOWS_SMOKE,
            "powershell",
            return_value=subprocess.CompletedProcess([], 0, json.dumps(state), ""),
        ):
            with self.assertRaisesRegex(RuntimeError, "selected interface 3 instead of expected 17"):
                WINDOWS_SMOKE.verify_dns_route("ozbt1234", WINDOWS_SMOKE.DNS_IPV4)

    def test_windows_fakeip_preflight_rejects_a_route_with_the_wrong_next_hop(self):
        state = {
            "expectedInterfaceIndex": 17,
            "selectedInterfaceIndex": 17,
            "routes": [{"interfaceIndex": 17, "nextHop": "192.0.2.1", "routeMetric": 1}],
        }

        with mock.patch.object(
            WINDOWS_SMOKE,
            "powershell",
            return_value=subprocess.CompletedProcess([], 2, json.dumps(state), ""),
        ):
            with self.assertRaisesRegex(RuntimeError, "exact DNS route is not owned by the expected tunnel"):
                WINDOWS_SMOKE.verify_dns_route("ozbt1234", WINDOWS_SMOKE.DNS_IPV4)

    def test_windows_fakeip_preflight_rejects_untrusted_adapter_names(self):
        with self.assertRaisesRegex(ValueError, "Invalid Windows Bridge smoke TUN adapter name"):
            WINDOWS_SMOKE.verify_dns_route("ozbt1234'; exit 0; '", WINDOWS_SMOKE.DNS_IPV4)

    def test_positive_probe_failure_includes_probe_and_singbox_output(self):
        log_file = BytesIO(b"listener ready\nbridge route rejected connection\n")

        with mock.patch.object(
            SMOKE,
            "fetch",
            side_effect=ConnectionResetError("Connection reset by peer"),
        ):
            with self.assertRaises(RuntimeError) as failure:
                SMOKE.fetch_positive(
                    "198.18.0.4",
                    "a.test",
                    "IPv4 FakeIP a.test",
                    log_file,
                )

        self.assertIn("IPv4 FakeIP a.test", str(failure.exception))
        self.assertIn("ConnectionResetError", str(failure.exception))
        self.assertIn("bridge route rejected connection", str(failure.exception))
        self.assertIsInstance(failure.exception.__cause__, ConnectionResetError)

    def test_positive_probe_failure_without_logs_reports_empty_log_safely(self):
        with mock.patch.object(SMOKE, "fetch", side_effect=TimeoutError("timed out")):
            with self.assertRaisesRegex(RuntimeError, "sing-box log tail: <empty>"):
                SMOKE.fetch_positive("2001:db8::1", "a.test", "IPv6 FakeIP a.test", BytesIO())

    def test_windows_gradle_commands_pass_compiler_strategy_as_property(self):
        workflow = (SMOKE_PATH.parents[2] / ".github" / "workflows" / "desktop.yml").read_text(
            encoding="utf-8"
        )

        strategy = "kotlin.compiler.execution.strategy=in-process"
        expected = {
            "windows-test-compile": ("compileTestKotlin compileTestJava", f"--project-prop {strategy}"),
            "windows-tests": ("'gradlew.bat', '-p', 'desktop', 'test'", f"'--project-prop', '{strategy}'"),
            "windows-package": ("packageDistributionForCurrentOS", f"--project-prop '{strategy}'"),
        }
        for job, (command, option) in expected.items():
            with self.subTest(job=job):
                block = workflow.split(f"\n  {job}:\n", 1)[1].split("\n  windows-", 1)[0]
                step = next(part for part in block.split("\n      - name: ") if command in part)
                self.assertIn(option, step)
                self.assertIn("gradle-retry.sh", step)
        self.assertNotIn("-Pkotlin.compiler.execution.strategy=in-process", workflow)


if __name__ == "__main__":
    unittest.main()
