import ast
from pathlib import Path
import unittest


SMOKE_PATH = Path(__file__).with_name("smoke_singbox_routing_traffic.py")
SMOKE_SOURCE = SMOKE_PATH.read_text(encoding="utf-8")
SMOKE_TREE = ast.parse(SMOKE_SOURCE)
FUNCTIONS = {
    node.name: ast.get_source_segment(SMOKE_SOURCE, node)
    for node in SMOKE_TREE.body
    if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef))
}


class SingboxRoutingSmokeContractTest(unittest.TestCase):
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
