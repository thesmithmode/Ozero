import ast
import importlib.util
import io
import os
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest.mock import MagicMock, Mock, mock_open, patch


SMOKE_PATH = Path(__file__).with_name("smoke_singbox_routing_traffic.py")
SMOKE_SOURCE = SMOKE_PATH.read_text(encoding="utf-8")
SMOKE_TREE = ast.parse(SMOKE_SOURCE)
FUNCTIONS = {
    node.name: ast.get_source_segment(SMOKE_SOURCE, node)
    for node in SMOKE_TREE.body
    if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef))
}


class SingboxRoutingSmokeContractTest(unittest.TestCase):
    def windows_smoke(self, stdout, returncode=0, stderr=""):
        spec = importlib.util.spec_from_file_location("routing_smoke", SMOKE_PATH)
        smoke = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(smoke)
        smoke.os = SimpleNamespace(name="nt", SEEK_END=2)
        smoke.INTERFACE = "ozroute-123456"
        smoke.powershell = Mock(return_value=SimpleNamespace(stdout=stdout, stderr=stderr, returncode=returncode))
        return smoke

    def test_observation_returns_only_fixture_state_and_never_native_output(self):
        smoke = self.windows_smoke("")
        for candidate in (b"no-adapter", b"no-address", b"multiple", b"other-prefix", b"preferred",
                          b"tentative", b"duplicate", b"other-state", b"unrelated host text"):
            with self.subTest(candidate=candidate), patch.object(smoke.subprocess, "run") as run:
                run.return_value = SimpleNamespace(stdout=candidate + b"\r\n", returncode=0)
                state = smoke.windows_fixture_tun_state()
                self.assertEqual("unavailable" if candidate.startswith(b"unrelated") else candidate.decode(), state)
                script = run.call_args.args[0][-1]
                self.assertIn("Get-NetAdapter -Name $alias -IncludeHidden", script)
                self.assertIn("Get-NetIPAddress -InterfaceIndex $adapter[0].ifIndex -IPAddress $address", script)
                self.assertNotRegex(script, r"(?i)(Remove|Set|New)-Net")
                self.assertEqual(5, run.call_args.kwargs["timeout"])
                self.assertEqual(smoke.subprocess.DEVNULL, run.call_args.kwargs["stderr"])
        for error in (OSError(), smoke.subprocess.TimeoutExpired("powershell", 5)):
            with patch.object(smoke.subprocess, "run", side_effect=error):
                self.assertEqual("unavailable", smoke.windows_fixture_tun_state())
        with patch.object(smoke.subprocess, "run", return_value=SimpleNamespace(stdout=b"preferred", returncode=1)):
            self.assertEqual("unavailable", smoke.windows_fixture_tun_state())
        smoke.INTERFACE = "not-our-fixture"
        with patch.object(smoke.subprocess, "run") as run:
            self.assertEqual("unavailable", smoke.windows_fixture_tun_state())
            run.assert_not_called()

    def test_address_creation_waits_for_ipv4_and_confirms_active_store_before_success(self):
        smoke = self.windows_smoke("TUN_OWNED|42\nTUN_ADDRESS|created|42\n")
        owned = []
        smoke.ensure_windows_tun_address(owned)
        self.assertEqual([("172.19.0.1", 30, 42)], owned)
        script = smoke.powershell.call_args.args[0]
        self.assertLess(script.index("Get-NetIPInterface"), script.index("New-NetIPAddress"))
        self.assertIn("Get-NetIPAddress -AddressFamily IPv4 -PolicyStore ActiveStore", script)
        self.assertLess(script.index("New-NetIPAddress"), script.rindex("if (Read-ExactAddress)"))
        self.assertIn("$_.InterfaceAlias -eq $alias", script)
        self.assertIn("$rows.Count -ne 1 -or $exact.Count -ne 1", script)
        self.assertIn("Start-Sleep -Milliseconds 200", script)

    def test_postcondition_failure_keeps_cleanup_metadata_without_logging_native_text(self):
        smoke = self.windows_smoke(
            "TUN_OWNED|42\nTUN_FAILURE|verify|7|-2146233087|1168\nsecret\n",
            returncode=1,
            stderr="sensitive host and script",
        )
        owned = []
        with self.assertRaises(RuntimeError) as raised:
            smoke.ensure_windows_tun_address(owned)
        self.assertEqual([("172.19.0.1", 30, 42)], owned)
        self.assertEqual(
            "Windows smoke TUN IPv4 failed exit=1 stage=verify category=7 hresult=-2146233087 win32=1168",
            str(raised.exception),
        )
        self.assertFalse(smoke.powershell.call_args.kwargs["check"])

    def test_shell_parse_errors_include_only_the_bounded_category(self):
        smoke = self.windows_smoke(
            "TUN_FAILURE|secret|1|2|3\n", returncode=1, stderr="ParserError: private command"
        )
        with self.assertRaises(RuntimeError) as raised:
            smoke.ensure_windows_tun_address([])
        self.assertEqual(
            "Windows smoke TUN IPv4 failed exit=1 stage=powershell category=ParserError",
            str(raised.exception),
        )

    def test_existing_address_is_never_claimed_and_inconsistent_identity_fails(self):
        smoke = self.windows_smoke("TUN_ADDRESS|existing|42\n")
        owned = []
        smoke.ensure_windows_tun_address(owned)
        self.assertEqual([], owned)
        for output in ("TUN_ADDRESS|created|42", "TUN_OWNED|42\nTUN_ADDRESS|created|43", "TUN_ADDRESS|existing|0"):
            with self.assertRaises(RuntimeError):
                self.windows_smoke(output).ensure_windows_tun_address([])
        with self.assertRaisesRegex(RuntimeError, "identity changed"):
            smoke.ensure_windows_tun_address([("172.19.0.1", 30, 43)])

    def test_opened_adapter_is_held_through_process_and_address_cleanup(self):
        setup = FUNCTIONS["open_windows_tun_adapter"]
        main = FUNCTIONS["run_routing_smoke"]
        cleanup = FUNCTIONS["cleanup_routing_smoke"]
        interface_cleanup = FUNCTIONS["cleanup_routing_interface"]
        self.assertIn("WintunOpenAdapter(INTERFACE)", setup)
        self.assertIn("WintunGetAdapterLUID", setup)
        self.assertIn("ConvertInterfaceLuidToIndex", setup)
        self.assertIn("return api, adapter_handle, index.value", setup)
        self.assertIn("cleanup_routing_smoke(process, owned_routes, owned_addresses, wintun_owner, interface_may_exist, log_file)", main)
        self.assertLess(cleanup.index("stop_process(process)"), cleanup.index("cleanup_routing_interface("))
        self.assertLess(interface_cleanup.index("remove_owned_windows_addresses(owned_addresses)"), interface_cleanup.index("api.WintunCloseAdapter(handle)"))
        self.assertLess(interface_cleanup.index("api.WintunCloseAdapter(handle)"), interface_cleanup.index("remove_interface()"))

    def test_cleanup_continues_after_process_stop_failure(self):
        smoke = self.windows_smoke("")
        events = []

        def stop(_process):
            events.append("stop")
            raise RuntimeError("stop failed")

        smoke.stop_process = stop
        smoke.remove_route = lambda _routes: events.append("route")
        smoke.remove_owned_windows_addresses = lambda _addresses: events.append("address")
        smoke.remove_interface = lambda: events.append("interface")
        smoke.assert_interface_unused = lambda: events.append("interface checked")
        smoke.assert_route_unused = lambda: events.append("route checked")
        api = SimpleNamespace(WintunCloseAdapter=lambda _handle: events.append("adapter"))
        log = SimpleNamespace(close=lambda: events.append("log"))
        with self.assertRaisesRegex(RuntimeError, "stop failed"):
            smoke.cleanup_routing_smoke(object(), [1], [1], (api, object(), 1), True, log)
        self.assertEqual(
            ["stop", "route", "address", "adapter", "interface", "interface checked", "route checked", "log"],
            events,
        )

    def test_interface_cleanup_continues_after_each_failure(self):
        for failing in ("address", "adapter", "interface"):
            with self.subTest(failing=failing):
                smoke = self.windows_smoke("")
                events = []

                def action(name):
                    def call(*_args):
                        events.append(name)
                        if name == failing:
                            raise RuntimeError(name)
                    return call

                smoke.remove_owned_windows_addresses = action("address")
                smoke.remove_interface = action("interface")
                smoke.assert_interface_unused = action("interface checked")
                api = SimpleNamespace(WintunCloseAdapter=action("adapter"))
                with self.assertRaisesRegex(RuntimeError, failing):
                    smoke.cleanup_routing_interface([1], (api, object(), 1), True)
                self.assertEqual(["address", "adapter", "interface", "interface checked"], events)

    def test_main_passes_arguments_to_smoke_and_closes_servers_on_failure(self):
        smoke = self.windows_smoke("")
        smoke.os = SimpleNamespace(name="nt", path=os.path)
        smoke.ctypes = SimpleNamespace(windll=SimpleNamespace(shell32=SimpleNamespace(IsUserAnAdmin=lambda: True)))
        parser = Mock()
        parser.parse_args.return_value = SimpleNamespace(singbox="singbox", wintun="wintun")
        smoke.argparse = SimpleNamespace(ArgumentParser=lambda: parser)
        smoke.shutil = SimpleNamespace(which=lambda _name: "curl")
        server = Mock()
        smoke.start_marker_servers = Mock(return_value=({"process": server}, {"tag": "auth"}))
        smoke.run_routing_smoke = Mock(side_effect=RuntimeError("failure"))
        with self.assertRaisesRegex(RuntimeError, "failure"):
            smoke.main()
        smoke.run_routing_smoke.assert_called_once_with(
            os.path.abspath("singbox"), "wintun", os.path.realpath("curl"), {"process": server}, {"tag": "auth"}
        )
        server.shutdown.assert_called_once_with()
        server.server_close.assert_called_once_with()

    def test_preparation_failure_does_not_open_log(self):
        for failing in ("copy", "validate"):
            with self.subTest(failing=failing):
                smoke = self.windows_smoke("")
                smoke.os = SimpleNamespace(name="nt", path=os.path)
                directory = MagicMock()
                directory.__enter__.return_value = "/tmp/smoke"
                smoke.tempfile = SimpleNamespace(TemporaryDirectory=lambda **_kwargs: directory)
                smoke.shutil = SimpleNamespace(copy2=Mock(side_effect=RuntimeError("copy") if failing == "copy" else None))
                smoke.build_routing_config = Mock(return_value={})
                smoke.validate_routing_config = Mock(side_effect=RuntimeError("validate") if failing == "validate" else None)
                with patch("builtins.open", mock_open()) as opened:
                    self.assertRaisesRegex(
                        RuntimeError, failing, smoke.run_routing_smoke, "singbox", "wintun", "curl", {}, {}
                    )
                opened.assert_not_called()

    def test_smoke_orders_runtime_calls_and_cleans_owned_resources_on_failure(self):
        for failing in (None, "check", "start", "ready", "open", "install", "verify"):
            with self.subTest(failing=failing):
                smoke = self.windows_smoke("")
                smoke.os = SimpleNamespace(name="nt", path=os.path)
                directory = MagicMock()
                directory.__enter__.return_value = "/tmp/smoke"
                smoke.tempfile = SimpleNamespace(TemporaryDirectory=lambda **_kwargs: directory)
                smoke.shutil = SimpleNamespace(copy2=Mock())
                smoke.json = SimpleNamespace(dump=Mock())
                events = []
                process, handle = object(), object()
                api = SimpleNamespace(WintunCloseAdapter=lambda _handle: events.append("adapter"))
                owner = (api, handle, 42)

                def step(name, result=None):
                    def call(*_args, **_kwargs):
                        events.append(name)
                        if name == failing:
                            raise RuntimeError(name)
                        return result
                    return call

                def install(routes, addresses, index):
                    self.assertEqual(42, index)
                    routes.append(1)
                    addresses.append(1)
                    step("install")()

                smoke.subprocess = SimpleNamespace(Popen=step("start", process), DEVNULL=0, STDOUT=1)
                smoke.build_routing_config = step("config", {})
                smoke.validate_routing_config = step("validate")
                smoke.assert_interface_unused = step("interface checked")
                smoke.assert_route_unused = step("route checked")
                smoke.run = step("check")
                smoke.observe_fixture_tun = lambda phase: events.append(phase)
                smoke.interface_ready = step("ready")
                smoke.open_windows_tun_adapter = Mock(side_effect=step("open", owner))
                smoke.install_route = install
                smoke.verify_routing_traffic = step("verify")
                smoke.report_routing_failure = step("report")
                smoke.stop_process = Mock(side_effect=step("stop"))
                smoke.remove_route = Mock(side_effect=step("route"))
                smoke.remove_owned_windows_addresses = Mock(side_effect=step("address"))
                smoke.remove_interface = step("interface")
                log = mock_open().return_value
                output = mock_open().return_value
                writer = mock_open().return_value
                opened = Mock(side_effect=lambda _path, mode, **_kwargs: {"w+b": log, "w": output, "ab": writer}[mode])
                with patch("builtins.open", opened):
                    if failing:
                        self.assertRaisesRegex(
                            RuntimeError, failing, smoke.run_routing_smoke, "singbox", "wintun", "curl", {}, {}
                        )
                    else:
                        smoke.run_routing_smoke("singbox", "wintun", "curl", {}, {})
                setup = ["check", "start", "ready", "open", "install", "verify"]
                reached = setup[:setup.index(failing) + 1] if failing else setup
                if "start" in reached:
                    reached.insert(reached.index("start"), "before-start")
                if "ready" in reached:
                    reached.insert(reached.index("ready") + 1, "after-start")
                cleanup = ["stop"]
                if "install" in reached:
                    cleanup += ["route", "address"]
                if "open" in reached and failing != "open":
                    cleanup.append("adapter")
                if failing != "check":
                    cleanup.append("interface")
                cleanup += ["interface checked", "route checked"]
                self.assertEqual(["config", "validate", "interface checked", "route checked"] + reached
                                 + (["report"] if failing else []) + cleanup, events)
                smoke.stop_process.assert_called_once_with(None if failing in ("check", "start") else process)
                if "open" in reached:
                    smoke.open_windows_tun_adapter.assert_called_once_with("wintun")
                if "install" in reached:
                    smoke.remove_route.assert_called_once_with([1])
                    smoke.remove_owned_windows_addresses.assert_called_once_with([1])
                log.close.assert_called_once_with()

    def test_windows_tun_address_is_bound_to_the_exact_adapter_before_routes(self):
        ensure_address = FUNCTIONS["ensure_windows_tun_address"]
        install_route = FUNCTIONS["install_route"]

        self.assertIn("Get-NetAdapter -Name", ensure_address)
        self.assertIn("Get-NetIPAddress -AddressFamily IPv4", ensure_address)
        self.assertIn("$_.InterfaceIndex -eq $adapter.ifIndex", ensure_address)
        self.assertIn("$_.PrefixLength -eq $prefixLength", ensure_address)
        self.assertIn("New-NetIPAddress -IPAddress $address", ensure_address)
        self.assertIn("TUN_IPV4_ADDRESS = \"172.19.0.1\"", SMOKE_SOURCE)
        self.assertIn("TUN_IPV4_PREFIX_LENGTH = 30", SMOKE_SOURCE)
        self.assertLess(
            install_route.index("ensure_windows_tun_address(owned_addresses, adapter_index)"),
            install_route.index("New-NetRoute"),
        )

    def test_windows_address_cleanup_is_limited_to_owned_adapter_identity(self):
        cleanup = FUNCTIONS["remove_owned_windows_addresses"]

        self.assertIn("reversed(owned_addresses)", cleanup)
        self.assertIn("$adapter.ifIndex -ne $interfaceIndex", cleanup)
        self.assertIn("Get-NetIPAddress -InterfaceIndex $interfaceIndex", cleanup)
        self.assertIn("Remove-NetIPAddress -Confirm:$false", cleanup)
        self.assertIn("owned_addresses.clear()", cleanup)

    def test_owned_address_is_removed_before_the_temporary_pnp_adapter(self):
        main = FUNCTIONS["run_routing_smoke"]
        cleanup = FUNCTIONS["cleanup_routing_smoke"]
        interface_cleanup = FUNCTIONS["cleanup_routing_interface"]

        self.assertIn("install_route(owned_routes, owned_addresses, wintun_owner[2]", main)
        self.assertLess(
            interface_cleanup.index("remove_owned_windows_addresses(owned_addresses)"),
            interface_cleanup.index("remove_interface()"),
        )
        self.assertIn("remove_route(owned_routes)", cleanup)
        self.assertLess(cleanup.index("remove_route(owned_routes)"), cleanup.index("cleanup_routing_interface("))

    def test_windows_tun_is_created_once_by_singbox_and_pinned_before_routes(self):
        main = FUNCTIONS["run_routing_smoke"]
        setup = main.index("open_windows_tun_adapter(wintun)")
        self.assertNotIn("WintunCreateAdapter", SMOKE_SOURCE)
        self.assertLess(main.index("subprocess.Popen("), main.index("interface_ready(process, log_file)"))
        self.assertLess(main.index("interface_ready(process, log_file)"), setup)
        self.assertLess(setup, main.index("install_route("))
        self.assertIn("--wintun is required for the Windows sing-box routing smoke", FUNCTIONS["main"])
        self.assertIn("$adapter.ifIndex -ne {adapter_index}", FUNCTIONS["install_route"])

    def test_windows_visible_adapter_cannot_hide_singbox_startup_failure(self):
        smoke = self.windows_smoke("")
        smoke.time = SimpleNamespace(monotonic=lambda: 0, sleep=Mock())
        process = Mock()
        process.poll.side_effect = [None, 1]
        with self.assertRaisesRegex(RuntimeError, "configure tun interface"):
            smoke.interface_ready(process, io.BytesIO(b"FATAL configure tun interface"))
        smoke.powershell.assert_not_called()
        process.poll.side_effect = [None, None]
        smoke.interface_ready(process, io.BytesIO(b"INFO sing-box started (0.3s)"))
        smoke.powershell.assert_called_once()

    def test_address_must_belong_to_the_pinned_wintun_adapter(self):
        smoke = self.windows_smoke("TUN_ADDRESS|existing|42\n")
        with self.assertRaisesRegex(RuntimeError, "identity changed"):
            smoke.install_route([], [], 43)
        self.assertIn("$expectedIndex = 43", smoke.powershell.call_args.args[0])
        self.assertEqual(1, smoke.powershell.call_count)

    def test_windows_routing_workflow_supplies_the_pinned_wintun_runtime(self):
        workflow = Path(__file__).parents[2] / ".github/workflows/desktop.yml"
        contents = workflow.read_text(encoding="utf-8")
        windows_routing = contents.split("  windows-routing-smokes:\n", 1)[1].split("  windows-functional-smokes:\n", 1)[0]

        self.assertIn("--wintun desktop/src/main/resources/native/warp/windows-x86_64/wintun.dll", windows_routing)

    def test_fakeip_probe_hijacks_sniffed_dns_and_port_53(self):
        main = FUNCTIONS["run_routing_smoke"]
        config = FUNCTIONS["build_routing_config"]

        self.assertIn("build_routing_config(curl, path_curl, auth_outbound, markers)", main)
        self.assertIn('{"protocol": ["dns"], "action": "hijack-dns"}', config)
        self.assertIn('{"port": [53], "action": "hijack-dns"}', config)
        self.assertLess(
            config.index('{"action": "sniff", "sniffer": ["http", "quic", "dns"]}'),
            config.index('{"protocol": ["dns"], "action": "hijack-dns"}'),
        )


if __name__ == "__main__":
    unittest.main()
