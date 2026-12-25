import ast
import importlib.util
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest.mock import Mock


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
        smoke.os = SimpleNamespace(name="nt")
        smoke.INTERFACE = "ozroute-123456"
        smoke.powershell = Mock(return_value=SimpleNamespace(stdout=stdout, stderr=stderr, returncode=returncode))
        return smoke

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

    def test_created_adapter_is_held_through_process_and_address_cleanup(self):
        setup = FUNCTIONS["create_windows_tun_adapter"]
        main = FUNCTIONS["main"]
        self.assertIn('("wintun" + INTERFACE).encode("utf-8")', setup)
        self.assertIn("return api, adapter_handle", setup)
        self.assertLess(main.index("stop_process(process)"), main.index("api.WintunCloseAdapter(handle)"))
        self.assertLess(main.index("remove_owned_windows_addresses(owned_addresses)"), main.index("api.WintunCloseAdapter(handle)"))
        self.assertLess(main.index("api.WintunCloseAdapter(handle)"), main.index("remove_interface()"))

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
            install_route.index("ensure_windows_tun_address(owned_addresses)"),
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
        main = FUNCTIONS["main"]

        self.assertIn("install_route(owned_routes, owned_addresses)", main)
        self.assertLess(
            main.index("remove_owned_windows_addresses(owned_addresses)"),
            main.index("remove_interface()"),
        )
        self.assertIn("remove_route(owned_routes)", main)

    def test_windows_tun_address_is_configured_before_singbox_process_discovery(self):
        main = FUNCTIONS["main"]
        setup = main.index("create_windows_tun_adapter(args.wintun, owned_addresses)")
        launch = main.index("subprocess.Popen(")

        self.assertIn("WintunCreateAdapter", FUNCTIONS["create_windows_tun_adapter"])
        self.assertIn("ensure_windows_tun_address(owned_addresses)", FUNCTIONS["create_windows_tun_adapter"])
        self.assertLess(setup, launch)
        self.assertIn("--wintun is required for the Windows sing-box routing smoke", main)

    def test_windows_routing_workflow_supplies_the_pinned_wintun_runtime(self):
        workflow = Path(__file__).parents[2] / ".github/workflows/desktop.yml"
        contents = workflow.read_text(encoding="utf-8")
        windows_routing = contents.split("  windows-routing-smokes:\n", 1)[1].split("  windows-functional-smokes:\n", 1)[0]

        self.assertIn("--wintun desktop/src/main/resources/native/warp/windows-x86_64/wintun.dll", windows_routing)

    def test_fakeip_probe_hijacks_sniffed_dns_and_port_53(self):
        main = FUNCTIONS["main"]

        self.assertIn('{"protocol": ["dns"], "action": "hijack-dns"}', SMOKE_SOURCE)
        self.assertIn('{"port": [53], "action": "hijack-dns"}', SMOKE_SOURCE)
        self.assertLess(
            main.index('{"action": "sniff", "sniffer": ["http", "quic", "dns"]}'),
            main.index('{"protocol": ["dns"], "action": "hijack-dns"}'),
        )


if __name__ == "__main__":
    unittest.main()
