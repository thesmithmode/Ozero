import importlib.machinery
import importlib.util
from pathlib import Path
import subprocess
import types
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_systemd_wireguard", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


UUID = "12345678-1234-4234-8234-123456789abc"


def result(stdout=b"", stderr=b"", code=0):
    return types.SimpleNamespace(stdout=stdout, stderr=stderr, returncode=code)


class HelperSystemdAndWireGuardTest(unittest.TestCase):
    def test_amneziawg_interfaces_require_exact_kernel_link_kind(self):
        with mock.patch.object(helper, "query_ip_json", return_value=[
            {"ifname": "awg0", "linkinfo": {"info_kind": "amneziawg"}},
        ]) as query:
            self.assertEqual({"awg0"}, helper.amneziawg_interfaces())
        query.assert_called_once_with(["-d", "link", "show", "type", "amneziawg"])
        for invalid in (
            None,
            [{"ifname": "wg0", "linkinfo": {"info_kind": "wireguard"}}],
            [{"ifname": "unsafe/name", "linkinfo": {"info_kind": "amneziawg"}}],
            [
                {"ifname": "awg0", "linkinfo": {"info_kind": "amneziawg"}},
                {"ifname": "awg0", "linkinfo": {"info_kind": "amneziawg"}},
            ],
        ):
            with self.subTest(invalid=invalid), mock.patch.object(helper, "query_ip_json", return_value=invalid):
                with self.assertRaises(helper.WireGuardObservationError):
                    helper.amneziawg_interfaces()

    def test_run_systemctl_checks_dependency_bounds_exit_status_and_ascii(self):
        with mock.patch.object(helper, "validate_installed_executable") as validate, \
                mock.patch.object(helper.subprocess, "run", return_value=result(b"active\n")) as run:
            self.assertEqual("active\n", helper.run_systemctl(["is-active", "openvpn.service"]))
        validate.assert_called_once_with(helper.SYSTEMCTL_PATH)
        self.assertEqual([helper.SYSTEMCTL_PATH, "--no-pager", "--no-ask-password", "is-active", "openvpn.service"],
                         run.call_args.args[0])

        for failure in (OSError("failed"), subprocess.TimeoutExpired("systemctl", 1)):
            with mock.patch.object(helper, "validate_installed_executable"), \
                    mock.patch.object(helper.subprocess, "run", side_effect=failure), \
                    self.assertRaisesRegex(helper.HelperError, "systemd VPN operation failed"):
                helper.run_systemctl(["is-active", "openvpn.service"])

        for response, message in (
            (result(code=1), "operation failed"),
            (result(stdout=b"x" * 8193), "operation failed"),
            (result(stderr=b"x" * 8193), "operation failed"),
            (result(stdout=b"\xff"), "unit information is invalid"),
        ):
            with self.subTest(message=message), \
                    mock.patch.object(helper, "validate_installed_executable"), \
                    mock.patch.object(helper.subprocess, "run", return_value=response), \
                    self.assertRaisesRegex(helper.HelperError, message):
                helper.run_systemctl(["show", "openvpn.service"])

    def test_wireguard_interface_observation_is_strict_and_reports_missing_dependency(self):
        with mock.patch.object(helper, "validate_installed_executable"), \
                mock.patch.object(helper.subprocess, "run", return_value=result(b"wg0 wg1\n")):
            self.assertEqual({"wg0", "wg1"}, helper.wireguard_interfaces())

        with mock.patch.object(helper, "validate_installed_executable", side_effect=helper.MissingHelperDependency("wg")), \
                mock.patch.object(helper, "query_ip_json", return_value=[
                    {"ifname": "wg0", "linkinfo": {"info_kind": "wireguard"}},
                ]) as query:
            self.assertEqual({"wg0"}, helper.wireguard_interfaces())
            query.assert_called_once_with(["-d", "link", "show", "type", "wireguard"])
        for invalid in (None, [{}], [{"ifname": "tun0", "linkinfo": {"info_kind": "tun"}}]):
            with mock.patch.object(helper, "validate_installed_executable",
                                   side_effect=helper.MissingHelperDependency("wg")), \
                    mock.patch.object(helper, "query_ip_json", return_value=invalid), \
                    self.assertRaises(helper.WireGuardObservationError):
                helper.wireguard_interfaces()

        for failure in (helper.HelperError("not trusted"), OSError("failed"), subprocess.TimeoutExpired("wg", 1)):
            with mock.patch.object(helper, "validate_installed_executable"), \
                    mock.patch.object(helper.subprocess, "run", side_effect=failure), \
                    self.assertRaises(helper.WireGuardObservationError):
                helper.wireguard_interfaces()

        for response in (
            result(code=1),
            result(stdout=b"x" * 8193),
            result(stderr=b"x" * 8193),
            result(stdout=b"wg0\n\xff"),
            result(stdout=b"wg0 invalid/name"),
        ):
            with self.subTest(stdout=response.stdout[:12], code=response.returncode), \
                    mock.patch.object(helper, "validate_installed_executable"), \
                    mock.patch.object(helper.subprocess, "run", return_value=response), \
                    self.assertRaises(helper.WireGuardObservationError):
                helper.wireguard_interfaces()

    def test_network_manager_vpn_restore_is_idempotent_and_fails_closed(self):
        connection = {"uuid": UUID, "type": "vpn", "device": "tun0"}
        state = {"handoffConnections": [connection]}

        with mock.patch.object(helper, "active_network_manager_vpns", return_value=[(UUID, "vpn", "tun0")]), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=("main", "tun0", None)), \
                mock.patch.object(helper, "network_manager_vpn_by_address", return_value=(UUID, "vpn", "tun0")), \
                mock.patch.object(helper, "write_state") as write_state:
            helper.restore_network_manager_vpns(state)
        self.assertEqual([], state["handoffConnections"])
        write_state.assert_called_once_with(state)

        with mock.patch.object(helper.os.path, "exists", return_value=False), \
                mock.patch.object(helper, "active_network_manager_vpns", side_effect=[[], [(UUID, "vpn", "tun0")]]), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=("main", "tun0", None)), \
                mock.patch.object(helper, "network_manager_vpn_by_address", return_value=(UUID, "vpn", "tun0")), \
                mock.patch.object(helper.subprocess, "run", return_value=result()), \
                mock.patch.object(helper, "write_state"):
            helper.restore_network_manager_vpns({"handoffConnections": [connection]})

        with mock.patch.object(helper, "active_network_manager_vpns", return_value=[("other", "vpn", "tun0")]), \
                self.assertRaisesRegex(helper.HelperError, "another NetworkManager VPN"):
            helper.restore_network_manager_vpns({"handoffConnections": [connection]})

        failures = (
            OSError("failed"),
            subprocess.TimeoutExpired("nmcli", 1),
        )
        for failure in failures:
            with mock.patch.object(helper.os.path, "exists", return_value=False), \
                    mock.patch.object(helper, "active_network_manager_vpns", return_value=[]), \
                    mock.patch.object(helper.subprocess, "run", side_effect=failure), \
                    self.assertRaisesRegex(helper.HelperError, "could not be restored|was not restored"):
                helper.restore_network_manager_vpns({"handoffConnections": [connection]})

        for response, active in ((result(code=1), []), (result(stdout=b"x" * (helper.MAX_IP_OUTPUT_BYTES + 1)), []),
                                 (result(), [])):
            with self.subTest(code=response.returncode, output=len(response.stdout)), \
                    mock.patch.object(helper.os.path, "exists", return_value=False), \
                    mock.patch.object(helper, "active_network_manager_vpns", side_effect=[[], active]), \
                    mock.patch.object(helper.subprocess, "run", return_value=response), \
                    self.assertRaisesRegex(helper.HelperError, "could not be restored|was not restored"):
                helper.restore_network_manager_vpns({"handoffConnections": [connection]})

        for invalid in (None, [connection, connection], [{"uuid": "bad", "type": "vpn", "device": "tun0"}]):
            with self.subTest(invalid=invalid), self.assertRaises(helper.HelperError):
                helper.restore_network_manager_vpns({"handoffConnections": invalid})


if __name__ == "__main__":
    unittest.main()
