import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock



HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_handover_recheck_helper", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


CONFIRMED_TUN = {"interfaceName": "tun0", "interfaceIndex": 42, "manager": "network-manager"}


def query_tun(arguments, **_kwargs):
    if arguments == ["-d", "link", "show", "dev", "tun0"]:
        return [{"ifname": "tun0", "ifindex": 42}]
    return []


class HelperHandoverRecheckTest(unittest.TestCase):
    def test_each_conflict_source_is_rechecked_after_handover(self):
        conflict = (52, "tun0", "openvpn")
        for source in ("rule", "main", "fakeip", "dns"):
            disconnected = []

            def query(arguments, **_kwargs):
                if not disconnected and source == "rule" and "rule" in arguments:
                    return [{"priority": 1000, "table": 52}]
                return query_tun(arguments)

            def conflict_at(kind):
                return conflict if source == kind and not disconnected else None

            with self.subTest(source=source), \
                    mock.patch.object(helper.os.path, "exists", return_value=True), \
                    mock.patch.object(helper, "query_ip_json", side_effect=query), \
                    mock.patch.object(helper, "describe_conflicting_tunnel", side_effect=lambda *_: conflict_at("rule")), \
                    mock.patch.object(helper, "describe_main_route_conflict", side_effect=lambda *_: conflict_at("main")), \
                    mock.patch.object(helper, "describe_fakeip_address_conflict", side_effect=lambda *_: conflict_at("fakeip")), \
                    mock.patch.object(helper, "conflicting_resolved_dns_tunnel", side_effect=lambda *_: conflict_at("dns")), \
                    mock.patch.object(helper, "recognize_vpn_handover",
                                      return_value=("network-manager", ("profile", "vpn"), None, "confirmed")), \
                    mock.patch.object(helper, "disconnect_network_manager_vpn",
                                      side_effect=lambda *_: disconnected.append(True)) as disconnect:
                journal = mock.Mock()
                helper.validate_route_network_state(
                    "ozero0", True, journal, expected_handover_identity=CONFIRMED_TUN,
                )
                journal.assert_called_once_with({"uuid": "profile", "type": "vpn", "device": "tun0"})
                disconnect.assert_called_once_with("profile", "tun0", "vpn")

    def test_missing_manager_dependency_is_reported_without_handover(self):
        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=[[], [{"priority": 1000}]]), \
                mock.patch.object(helper, "describe_conflicting_tunnel", return_value=(52, "tun0", None)), \
                mock.patch.object(helper, "recognize_vpn_handover",
                                  return_value=(None, None, None, "dependency_missing")), \
                self.assertRaises(helper.MissingHelperDependency):
            helper.validate_route_network_state(
                "ozero0", True, mock.Mock(), expected_handover_identity=CONFIRMED_TUN,
            )

    def test_second_owner_after_one_consent_is_reported_without_another_handover(self):
        disconnected = []
        first = (52, "tun0", "openvpn uid=0")
        second = (53, "tun1", "tailscaled uid=1000")

        def query(arguments, **_kwargs):
            if "rule" in arguments and not disconnected:
                return [{"priority": 1000, "table": 52}]
            return query_tun(arguments)

        with mock.patch.object(helper.os.path, "exists", return_value=True), \
                mock.patch.object(helper, "query_ip_json", side_effect=query), \
                mock.patch.object(helper, "describe_conflicting_tunnel", return_value=first), \
                mock.patch.object(helper, "describe_main_route_conflict", side_effect=lambda *_: second if disconnected else None), \
                mock.patch.object(helper, "describe_fakeip_address_conflict", return_value=None), \
                mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None), \
                mock.patch.object(helper, "recognize_vpn_handover", return_value=("network-manager", ("profile", "vpn"), None, "confirmed")), \
                mock.patch.object(helper, "disconnect_network_manager_vpn", side_effect=lambda *_: disconnected.append(True)), \
                self.assertRaisesRegex(helper.RouteConflictError, "separate confirmation") as raised:
            helper.validate_route_network_state(
                "ozero0", True, mock.Mock(), expected_handover_identity=CONFIRMED_TUN,
            )
        self.assertEqual("tun1", raised.exception.interface_name)
        self.assertEqual([True], disconnected)


class HelperLanBypassBoundaryTest(unittest.TestCase):
    def test_ipv4_only_tunnel_preserves_ipv6_local_networks(self):
        self.assertEqual(["fc00::/7", "fe80::/10"], helper.lan_bypass_networks(["0.0.0.0/0"]))

    def test_partial_routes_leave_uncovered_address_space_available(self):
        self.assertEqual(["0.0.0.0/1", "192.0.0.0/2", "fc00::/7", "fe80::/10"],
                         helper.lan_bypass_networks(["128.0.0.0/2"]))


if __name__ == "__main__":
    unittest.main()
