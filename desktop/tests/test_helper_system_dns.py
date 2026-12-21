import copy
import importlib.machinery
import importlib.util
import os
from pathlib import Path
import tempfile
import unittest
from unittest import mock
from desktop.tests.helper_source_module import pin_systemd_resolved_dns_backend, pin_tunnel_link_index


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_system_dns", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class SystemDnsTest(unittest.TestCase):
    def setUp(self):
        pin_systemd_resolved_dns_backend(self, helper)
        pin_tunnel_link_index(self, helper)
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.nss = Path(directory.name) / "nsswitch.conf"
        self.resolv = Path(directory.name) / "resolv.conf"
        self.nss.write_text("hosts: files dns\n")
        for key, path in (("NSSWITCH_CONF", self.nss), ("RESOLV_CONF", self.resolv)):
            patch = mock.patch.object(helper, key, str(path))
            patch.start()
            self.addCleanup(patch.stop)

    def test_stub_and_systemd_managed_upstream_compatibility(self):
        for address in ("127.0.0.53", "127.0.0.54"):
            self.resolv.write_text(f"# nameserver 8.8.8.8\n nameserver\t{address} ; stub\noptions edns0\n")
            helper.verify_system_dns(["1.1.1.1"])
        with mock.patch.object(helper.os.path, "realpath", return_value="/run/systemd/resolve/resolv.conf"):
            self.resolv.write_text("nameserver 1.1.1.1\nnameserver 2001:0db8::53\n")
            helper.verify_system_dns(["1.1.1.1", "2001:db8::53"])
            with self.assertRaises(helper.ResolverInspectionError):
                helper.verify_system_dns(["1.1.1.1"])

    def test_valid_nss_resolve_precedes_dns_but_not_when_module_missing_or_order_reversed(self):
        self.resolv.write_text("nameserver 192.168.1.1\n")
        self.nss.write_text("hosts: files mdns4_minimal [NOTFOUND=return] resolve [!UNAVAIL=return] dns\n")
        with mock.patch.object(helper.os.path, "isfile", return_value=True):
            helper.verify_system_dns(["1.1.1.1"])
        with mock.patch.object(helper.os.path, "isfile", return_value=False), \
                self.assertRaises(helper.ResolverInspectionError):
            helper.verify_system_dns(["1.1.1.1"])
        for hosts in ("dns resolve", "files dns # resolve", "files myhostname"):
            self.nss.write_text(f"hosts: {hosts}\n")
            with self.subTest(hosts=hosts), mock.patch.object(helper.os.path, "isfile", return_value=True), \
                    self.assertRaises(helper.ResolverInspectionError):
                helper.verify_system_dns(["1.1.1.1"])

    def test_missing_dangling_non_regular_or_mixed_resolver_is_never_modified(self):
        with self.assertRaises(helper.ResolverInspectionError):
            helper.verify_system_dns(["1.1.1.1"])
        missing = self.resolv.with_name("missing")
        self.resolv.symlink_to(missing)
        with self.assertRaises(helper.ResolverInspectionError):
            helper.verify_system_dns(["1.1.1.1"])
        self.assertFalse(missing.exists())
        self.resolv.unlink()
        os.mkfifo(self.resolv)
        with self.assertRaises(helper.ResolverInspectionError):
            helper.verify_system_dns(["1.1.1.1"])
        self.resolv.unlink()
        for content in ("", "nameserver", "nameserver invalid", "nameserver 127.0.0.1",
                        "nameserver 127.0.0.53\nnameserver 192.168.1.1",
                        "nameserver 127.0.0.53\0", "#" * 65537):
            with self.subTest(content=content[:40]):
                self.resolv.write_text(content)
                with self.assertRaises(helper.ResolverInspectionError):
                    helper.verify_system_dns(["1.1.1.1"])
                self.assertEqual(content, self.resolv.read_text())

    def test_policy_dns_failure_reverts_routes_and_reconnect_respects_system_dns(self):
        lease = "01234567-89ab-cdef-0123-456789abcdef"
        plan = helper.validate_routes_request({
            "version": 1, "mode": "routes", "interfaceName": "ozero-sbox", "mtu": 1280,
            "addresses": ["10.89.0.1/30"], "fwmark": helper.FWMARK, "externalTunnel": True,
            "tunnelRoutes": ["0.0.0.0/1", "128.0.0.0/1"], "bypassRoutes": ["203.0.113.8/32"],
            "dnsServers": ["9.9.9.9"],
        })
        writes = []
        self.resolv.write_text("nameserver 192.168.1.1\n")
        with mock.patch.object(helper.os.path, "lexists", return_value=False), \
                mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "ensure_no_route_lease"), \
                mock.patch.object(helper, "find_active_singbox_tun_lease", return_value={"uuid": "parent"}), \
                mock.patch.object(helper, "ensure_singbox_tun_interface"), \
                mock.patch.object(helper, "ensure_tun_interface"), \
                mock.patch.object(helper, "validate_route_network_state"), \
                mock.patch.object(helper, "run_ip") as ip, \
                mock.patch.object(helper, "write_state", side_effect=lambda state, **_: writes.append(copy.deepcopy(state))), \
                mock.patch.object(helper, "remove_state") as remove, \
                mock.patch.object(helper, "run_resolvectl") as resolver:
            with self.assertRaises(helper.ResolverInspectionError):
                helper.start_routes(lease, 1000, plan)
            self.assertEqual("stopping", writes[-1]["phase"])
            self.assertEqual([], writes[-1]["applied"])
            self.assertFalse(any(state["phase"] == "active" for state in writes))
            remove.assert_called_once_with(lease)
            self.assertEqual([mock.call(["dns", "42", "9.9.9.9"]), mock.call(["domain", "42", "~."]),
                              mock.call(["default-route", "42", "yes"]), mock.call(["revert", "42"])],
                             resolver.call_args_list)
            actions = [call.args[0][2] for call in ip.call_args_list]
            self.assertGreater(actions.count("add"), 0)
            self.assertEqual(actions.count("add"), actions.count("del"))
            self.resolv.write_text("nameserver 127.0.0.53\n")
            helper.start_routes(lease, 1000, plan)
            self.assertEqual("active", writes[-1]["phase"])
            helper.rollback_routes(copy.deepcopy(writes[-1]))
            resolver.assert_called_with(["revert", "42"])
            resolver.reset_mock()
            self.resolv.unlink()
            helper.start_routes(lease, 1000, dict(plan, dnsServers=[]))
            self.assertEqual("active", writes[-1]["phase"])
            resolver.assert_not_called()
