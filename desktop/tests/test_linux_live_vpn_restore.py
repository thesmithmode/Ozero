import importlib.machinery
import importlib.util
import contextlib
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_live_restore", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)

UUID = "12345678-1234-1234-1234-123456789abc"
CONNECTION = {"uuid": UUID, "type": "vpn", "device": "tun0"}


class LiveVpnRestoreTest(unittest.TestCase):
    def test_selected_full_tunnel_requires_both_route_probes(self):
        links = [{"ifname": "wg7", "flags": ["UP"], "linkinfo": {"info_kind": "wireguard"}}]
        routes = [{"dev": "wg7", "table": 2022, "dst": "0.0.0.0/1"},
                  {"dev": "wg7", "table": 2022, "dst": "128.0.0.0/1"}]

        def observe(second_device):
            def query(arguments):
                if arguments == ["-d", "link", "show"]:
                    return links
                if arguments[1:3] == ["route", "show"]:
                    return routes if arguments[0] == "-4" else []
                if arguments[1:3] == ["rule", "show"]:
                    return []
                if arguments[1:3] == ["route", "get"]:
                    return [{"dev": "wg7" if arguments[3] == "1.1.1.1" else second_device}]
                raise AssertionError(arguments)

            with mock.patch.object(helper, "query_ip_json", side_effect=query):
                return helper.selected_full_tunnel_devices(1000)

        self.assertEqual({"wg7"}, observe("wg7"))
        with self.assertRaisesRegex(helper.HelperError, "route is ambiguous"):
            observe("eth0")
        routes[1]["table"] = 254
        self.assertEqual(set(), observe("wg7"))

    def test_new_full_tunnel_prevents_restoring_previous_vpn(self):
        state = {"uid": 1000, "handoffConnections": [CONNECTION.copy()]}
        with (
            mock.patch.object(helper, "selected_full_tunnel_devices", return_value={"wg7"}) as selected,
            mock.patch.object(helper, "restore_network_manager_vpns") as restore,
            mock.patch.object(helper, "write_state") as write,
        ):
            helper.restore_managed_vpns(state)
        selected.assert_called_once_with(1000)
        restore.assert_not_called()
        self.assertEqual([], state["handoffConnections"])
        write.assert_called_once_with(state)

    def test_failed_preflight_preserves_journal_when_another_tunnel_is_active(self):
        connections = (
            CONNECTION.copy(),
            {"unit": "wg-quick@wg0.service", "device": "wg0"},
            {"unit": "openvpn-client@work.service", "device": "tun9"},
        )
        for connection in connections:
            state = {"uid": 1000, "handoffConnections": [connection]}
            with (
                self.subTest(connection=connection),
                mock.patch.object(helper, "selected_full_tunnel_devices", return_value={"wg7"}),
                mock.patch.object(helper, "network_manager_vpn_for_device", return_value=None),
                mock.patch.object(helper, "restore_network_manager_vpns") as restore,
                mock.patch.object(helper, "run_systemctl") as systemctl,
                mock.patch.object(helper, "write_state") as write,
            ):
                with self.assertRaisesRegex(helper.HelperError, "blocked by an active tunnel"):
                    helper.restore_managed_vpns(state, preserve_on_conflict=True)
                self.assertEqual([connection], state["handoffConnections"])
                restore.assert_not_called()
                systemctl.assert_not_called()
                write.assert_not_called()

    def test_failed_warp_start_preserves_journal_until_cleanup_is_resolved(self):
        state = {"uuid": "lease", "uid": 1000, "phase": "starting", "interfaceName": "ozero0",
                 "dnsApplied": False, "handoffConnections": [CONNECTION.copy()]}
        with (
            mock.patch.object(helper, "selected_full_tunnel_devices", side_effect=[{"wg7"}, {"wg7"}, set()]),
            mock.patch.object(helper, "network_manager_vpn_for_device", return_value=None),
            mock.patch.object(helper, "write_state"),
            mock.patch.object(helper, "terminate_owned_process"),
            mock.patch.object(helper, "rollback_warp_routes"),
            mock.patch.object(helper, "remove_awg_socket"),
            mock.patch.object(helper, "restore_network_manager_vpns") as restore,
            mock.patch.object(helper, "remove_state") as remove,
        ):
            with self.assertRaisesRegex(helper.HelperError, "blocked by an active tunnel"):
                helper.cleanup_warp_state(state)
            with self.assertRaisesRegex(helper.HelperError, "blocked by an active tunnel"):
                helper.cleanup_warp_state(state)
            self.assertEqual([CONNECTION], state["handoffConnections"])
            restore.assert_not_called()
            remove.assert_not_called()
            helper.cleanup_warp_state(state)
        restore.assert_called_once_with(state)
        remove.assert_called_once_with("lease")

    def test_active_session_still_yields_to_new_full_tunnel(self):
        state = {"uuid": "lease", "uid": 1000, "phase": "active", "applied": [],
                 "handoffConnections": [CONNECTION.copy()]}
        with (
            mock.patch.object(helper, "selected_full_tunnel_devices", return_value={"wg7"}),
            mock.patch.object(helper, "write_state"),
            mock.patch.object(helper, "restore_network_manager_vpns") as restore,
            mock.patch.object(helper, "remove_state") as remove,
        ):
            helper.rollback_routes(state)
        self.assertEqual([], state["handoffConnections"])
        restore.assert_not_called()
        remove.assert_called_once_with("lease")

    def test_active_warp_cleanup_yields_to_new_full_tunnel(self):
        state = {"uuid": "lease", "uid": 1000, "phase": "active", "interfaceName": "ozero0",
                 "dnsApplied": False, "handoffConnections": [CONNECTION.copy()]}
        with (
            mock.patch.object(helper, "selected_full_tunnel_devices", return_value={"wg7"}),
            mock.patch.object(helper, "write_state"),
            mock.patch.object(helper, "terminate_owned_process"),
            mock.patch.object(helper, "rollback_warp_routes"),
            mock.patch.object(helper, "remove_awg_socket"),
            mock.patch.object(helper, "restore_network_manager_vpns") as restore,
            mock.patch.object(helper, "remove_state") as remove,
        ):
            helper.cleanup_warp_state(state)
        self.assertEqual([], state["handoffConnections"])
        restore.assert_not_called()
        remove.assert_called_once_with("lease")

    def test_already_restored_vpn_clears_journal_only_with_matching_owner(self):
        wg = {"unit": "wg-quick@wg0.service", "device": "wg0"}
        openvpn = {"unit": "openvpn-client@work.service", "device": "tun9"}
        cases = (
            (CONNECTION, "network_manager_vpn_for_device", (UUID, "vpn", "tun0")),
            (wg, "wgquick_unit_for_device", wg),
            (openvpn, "openvpn_unit_for_device", (openvpn, (1, 0, "openvpn", 2))),
        )
        for connection, inspector, matched in cases:
            for identity in (matched, None):
                state = {"uid": 1000, "phase": "stopping", "handoffConnections": [connection.copy()]}
                with (
                    self.subTest(connection=connection, identity=identity),
                    mock.patch.object(helper, "selected_full_tunnel_devices", return_value={connection["device"]}),
                    mock.patch.object(helper, inspector, return_value=identity),
                    mock.patch.object(helper, "write_state") as write,
                ):
                    if identity is None:
                        with self.assertRaisesRegex(helper.HelperError, "blocked by an active tunnel"):
                            helper.restore_managed_vpns(state)
                        self.assertEqual([connection], state["handoffConnections"])
                        write.assert_not_called()
                    else:
                        helper.restore_managed_vpns(state)
                        self.assertEqual([], state["handoffConnections"])
                        write.assert_called_once_with(state)

    def test_interrupted_legacy_rollback_retries_without_discarding_handoff(self):
        state = {"uuid": "lease", "uid": 1000, "phase": "stopping", "applied": [],
                 "handoffConnections": [CONNECTION.copy()]}
        with (
            mock.patch.object(helper, "selected_full_tunnel_devices", side_effect=[{"wg7"}, {"wg7"}, set()]),
            mock.patch.object(helper, "network_manager_vpn_for_device", return_value=None),
            mock.patch.object(helper, "write_state"),
            mock.patch.object(helper, "restore_network_manager_vpns") as restore,
            mock.patch.object(helper, "remove_state") as remove,
        ):
            for _ in range(2):
                with self.assertRaisesRegex(helper.HelperError, "blocked by an active tunnel"):
                    helper.rollback_routes(state)
                self.assertEqual([CONNECTION], state["handoffConnections"])
                remove.assert_not_called()
            helper.rollback_routes(state)
        restore.assert_called_once_with(state)
        remove.assert_called_once_with("lease")

    def test_restored_identity_requires_matching_profile_and_device(self):
        wg = {"unit": "wg-quick@wg0.service", "device": "wg0"}
        openvpn = {"unit": "openvpn-client@work.service", "device": "tun9"}
        with mock.patch.object(helper, "network_manager_vpn_for_device") as inspect:
            inspect.return_value = (UUID, "vpn", "tun7")
            self.assertTrue(helper.handoff_already_restored(CONNECTION, "tun7"))
            for identity in (("other", "vpn", "tun7"), (UUID, "wireguard", "tun7"),
                             (UUID, "vpn", "tun0"), None):
                inspect.return_value = identity
                self.assertFalse(helper.handoff_already_restored(CONNECTION, "tun7"))
        with (
            mock.patch.object(helper, "wgquick_unit_for_device") as inspect_wg,
            mock.patch.object(helper, "openvpn_unit_for_device") as inspect_openvpn,
        ):
            self.assertFalse(helper.handoff_already_restored(wg, "wg7"))
            self.assertFalse(helper.handoff_already_restored(openvpn, "tun7"))
            inspect_wg.assert_not_called()
            inspect_openvpn.assert_not_called()
            inspect_openvpn.return_value = ({"unit": "openvpn-client@other.service", "device": "tun9"},
                                            (1, 0, "openvpn", 2))
            self.assertFalse(helper.handoff_already_restored(openvpn, "tun9"))

    def test_explicit_yield_relinquishes_stopping_handoff_only_for_owner(self):
        state = {"uid": 1000, "mode": "routes", "phase": "stopping",
                 "handoffConnections": [CONNECTION.copy()]}
        with (
            mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()),
            mock.patch.object(helper, "read_state", return_value=state),
            mock.patch.object(helper, "write_state") as write,
        ):
            with self.assertRaisesRegex(helper.HelperError, "belongs to another user"):
                helper.relinquish_handoff("lease", 1001)
            self.assertEqual([CONNECTION], state["handoffConnections"])
            helper.relinquish_handoff("lease", 1000)
        self.assertEqual([], state["handoffConnections"])
        write.assert_called_once_with(state)

    def test_conflicting_families_block_preflight_and_restoration(self):
        links = [
            {"ifname": "wg7", "flags": ["UP"], "linkinfo": {"info_kind": "wireguard"}},
            {"ifname": "tun8", "flags": ["UP"], "linkinfo": {"info_kind": "tun"}},
        ]
        probes = []

        def query(arguments):
            if arguments == ["-d", "link", "show"]:
                return links
            if arguments[1:3] == ["route", "show"]:
                return [{"dev": "wg7" if arguments[0] == "-4" else "tun8", "dst": "default"}]
            if arguments[1:3] == ["rule", "show"]:
                return []
            if arguments[1:3] == ["route", "get"]:
                self.assertEqual(["uid", "1000"], arguments[4:])
                probes.append(arguments[3])
                return [{"dev": "wg7" if arguments[0] == "-4" else "tun8"}]
            raise AssertionError(arguments)

        state = {"uid": 1000, "handoffConnections": [CONNECTION.copy()]}
        with (
            mock.patch.object(helper, "query_ip_json", side_effect=query),
            mock.patch.object(helper, "restore_network_manager_vpns") as restore,
            mock.patch.object(helper, "write_state") as write,
        ):
            with self.assertRaisesRegex(helper.HelperError, "owner is ambiguous"):
                helper.karing_preflight_route(1000)
            with self.assertRaisesRegex(helper.HelperError, "owner is ambiguous"):
                helper.restore_managed_vpns(state)
        self.assertIn("2620:fe::fe", probes)
        self.assertEqual([CONNECTION], state["handoffConnections"])
        restore.assert_not_called()
        write.assert_not_called()

    def test_own_link_is_excluded_only_with_matching_index(self):
        state = {"uid": 1000, "interfaceName": "ozero0", "linkIndex": 42,
                 "handoffConnections": [CONNECTION.copy()]}
        with (
            mock.patch.object(helper, "selected_full_tunnel_devices", return_value={"ozero0"}),
            mock.patch.object(helper, "tunnel_link_matches", return_value=True),
            mock.patch.object(helper, "restore_network_manager_vpns") as restore,
        ):
            helper.restore_managed_vpns(state)
        restore.assert_called_once_with(state)

    def test_unavailable_route_inspection_does_not_restore_or_discard_journal(self):
        state = {"uid": 1000, "handoffConnections": [CONNECTION.copy()]}
        with (
            mock.patch.object(helper, "selected_full_tunnel_devices", side_effect=helper.HelperError("inspection failed")),
            mock.patch.object(helper, "restore_network_manager_vpns") as restore,
            self.assertRaisesRegex(helper.HelperError, "inspection failed"),
        ):
            helper.restore_managed_vpns(state)
        restore.assert_not_called()
        self.assertEqual([CONNECTION], state["handoffConnections"])

    def test_recognition_refuses_duplicate_uuid_before_journaling(self):
        active = [(UUID, "vpn", "tun0"), (UUID, "vpn", "tun7")]
        with mock.patch.object(helper, "active_network_manager_vpns", return_value=active):
            self.assertEqual((None, None, None, "ambiguous"), helper.recognize_vpn_handover("tun0", None))

    def test_disconnect_refuses_uuid_active_on_multiple_devices(self):
        active = [(UUID, "vpn", "tun0"), (UUID, "vpn", "tun7")]
        with (
            mock.patch.object(helper, "active_network_manager_vpns", return_value=active),
            mock.patch.object(helper.subprocess, "run") as run,
            self.assertRaisesRegex(helper.HelperError, "changed before handover"),
        ):
            helper.disconnect_network_manager_vpn(UUID, "tun0", "vpn")
        run.assert_not_called()

    def test_restore_refuses_unrelated_link_at_the_old_device_name(self):
        with (
            mock.patch.object(helper, "active_network_manager_vpns", return_value=[]),
            mock.patch.object(helper.os.path, "exists", return_value=True),
            mock.patch.object(helper.subprocess, "run") as run,
            self.assertRaisesRegex(helper.HelperError, "owns the handed-off interface"),
        ):
            helper.restore_network_manager_vpns({"handoffConnections": [CONNECTION.copy()]})
        run.assert_not_called()

    def test_already_restored_vpn_may_have_a_new_device_name(self):
        state = {"handoffConnections": [CONNECTION.copy()]}
        with (
            mock.patch.object(helper, "active_network_manager_vpns", return_value=[(UUID, "vpn", "tun7")]),
            mock.patch.object(helper, "describe_tunnel_device", return_value=("main", "tun7", None)),
            mock.patch.object(helper, "network_manager_vpn_by_address", return_value=(UUID, "vpn", "tun7")),
            mock.patch.object(helper.subprocess, "run") as run,
            mock.patch.object(helper, "write_state") as write_state,
        ):
            helper.restore_network_manager_vpns(state)
        run.assert_not_called()
        self.assertEqual([], state["handoffConnections"])
        write_state.assert_called_once_with(state)

    def test_reactivated_vpn_can_receive_a_new_device_name(self):
        state = {"handoffConnections": [CONNECTION.copy()]}
        response = SimpleNamespace(returncode=0, stdout=b"", stderr=b"")
        with (
            mock.patch.object(helper.os.path, "exists", return_value=False),
            mock.patch.object(helper, "active_network_manager_vpns", side_effect=[[], [(UUID, "vpn", "tun7")]]),
            mock.patch.object(helper, "describe_tunnel_device", return_value=("main", "tun7", None)),
            mock.patch.object(helper, "network_manager_vpn_by_address", return_value=(UUID, "vpn", "tun7")),
            mock.patch.object(helper.subprocess, "run", return_value=response) as run,
            mock.patch.object(helper, "write_state"),
        ):
            helper.restore_network_manager_vpns(state)
        self.assertEqual([helper.NMCLI_PATH, "connection", "up", "uuid", UUID], run.call_args.args[0])
        self.assertEqual([], state["handoffConnections"])

    def test_physical_parent_requires_verified_tunnel_on_restore(self):
        active = [(UUID, "vpn", "wlan0")]
        for confirmed in (False, True):
            state = {"handoffConnections": [CONNECTION.copy()]}
            match = (UUID, "vpn", "tun0") if confirmed else None
            with (
                self.subTest(confirmed=confirmed),
                mock.patch.object(helper, "active_network_manager_vpns", return_value=active),
                mock.patch.object(helper, "describe_tunnel_device", return_value=None),
                mock.patch.object(helper, "network_manager_vpn_by_address", return_value=match) as lookup,
                mock.patch.object(helper, "write_state") as write,
            ):
                if confirmed:
                    helper.restore_network_manager_vpns(state)
                    self.assertEqual([], state["handoffConnections"])
                    write.assert_called_once()
                else:
                    with self.assertRaisesRegex(helper.HelperError, "device could not be verified"):
                        helper.restore_network_manager_vpns(state)
                    self.assertEqual([CONNECTION], state["handoffConnections"])
                    write.assert_not_called()
                lookup.assert_called_once_with(None, active, UUID)

    def test_changed_type_or_duplicate_uuid_is_rejected(self):
        for active in ([(UUID, "wireguard", "wg0")], [(UUID, "vpn", "tun0"), (UUID, "vpn", "tun7")]):
            with (
                self.subTest(active=active),
                mock.patch.object(helper, "active_network_manager_vpns", return_value=active),
                mock.patch.object(helper.subprocess, "run") as run,
                self.assertRaisesRegex(helper.HelperError, "identity changed"),
            ):
                helper.restore_network_manager_vpns({"handoffConnections": [CONNECTION.copy()]})
            run.assert_not_called()
