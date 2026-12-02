import importlib.util
import ipaddress
import json
from io import BytesIO
from pathlib import Path
import subprocess
import unittest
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
    def test_isolated_bridge_peer_subnet_does_not_overlap_singbox_bridge_port_pool(self):
        peer_network = ipaddress.ip_network(f"{SMOKE.HOST_IPV4}/24", strict=False)
        self.assertIn(ipaddress.ip_address(SMOKE.PEER_IPV4), peer_network)
        self.assertNotIn(ipaddress.ip_address(SMOKE.HOST_IPV4), ipaddress.ip_network("192.0.2.0/24"))
        self.assertNotIn(ipaddress.ip_address(SMOKE.PEER_IPV4), ipaddress.ip_network("192.0.2.0/24"))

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
        self.assertEqual(config["route"]["rules"][1]["action"], "resolve")
        bridge_rule = config["route"]["rules"][2]
        self.assertEqual(bridge_rule["preferred_by"], ["bridge"])

    def test_windows_bridge_smoke_routes_fakeip_domain_in_prematch(self):
        config = WINDOWS_SMOKE.build_config("tun-test", "peer-test")
        rules = config["route"]["rules"]
        bridge_rule = next(rule for rule in rules if rule.get("outbound") == "bridge")

        self.assertEqual(rules[0]["action"], "hijack-dns")
        self.assertEqual(rules[1]["action"], "resolve")
        self.assertEqual(bridge_rule["preferred_by"], ["bridge"])
        self.assertEqual(config["route"]["final"], "block")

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

        project_property = "--project-prop 'kotlin.compiler.execution.strategy=in-process'"
        self.assertEqual(workflow.count(project_property), 2)
        self.assertNotIn("-Pkotlin.compiler.execution.strategy=in-process", workflow)


if __name__ == "__main__":
    unittest.main()
