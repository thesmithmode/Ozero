import copy
import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
LEASE_STATE_PATH = Path(__file__).resolve().parents[1] / "linux" / "helper-src" / "lease_state.py"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_state_validation", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)
lease_state_source = LEASE_STATE_PATH.read_text(encoding="utf-8")
exec(compile(lease_state_source, str(LEASE_STATE_PATH), "exec"), vars(helper))


class HelperStateValidationTest(unittest.TestCase):
    lease_id = "12345678-1234-1234-1234-123456789abc"
    interface_name = "ozero123456789"

    def test_dispatches_each_known_lease_mode_and_rejects_unknown_modes(self):
        validators = {
            "routes": "validate_route_state",
            "fptn-tun": "validate_fptn_tun_state",
            "urnetwork-tun": "validate_urnetwork_tun_state",
            "singbox-tun": "validate_singbox_tun_state",
            "hev": "validate_hev_state",
            "warp": "validate_warp_state",
            "byedpi": "validate_bydpi_state",
            "tgwss-warp-egress": "validate_tgwss_underlay_state",
        }
        for mode, validator in validators.items():
            with self.subTest(mode=mode), mock.patch.object(helper, validator, return_value=mode) as validate:
                self.assertEqual(mode, helper.validate_state({"mode": mode}, self.lease_id))
                validate.assert_called_once_with({"mode": mode}, self.lease_id)
        for value in (None, [], {"mode": "unknown"}):
            with self.subTest(value=value), self.assertRaisesRegex(helper.HelperError, "state is invalid"):
                helper.validate_state(value, self.lease_id)

    def test_validates_starting_and_active_warp_lease_states(self):
        plan = self.warp_plan()
        state = self.warp_state(plan)
        validated = helper.validate_warp_state(state, self.lease_id)
        self.assertEqual(["1.1.1.1"], validated["dnsServers"])
        self.assertEqual([], validated["handoffConnections"])

        operations = helper.planned_route_operations(helper.validate_routes_request(plan, allow_egress_only=True))
        active = dict(
            state,
            phase="active",
            pid=4242,
            startTicks=25,
            dnsApplied=True,
            applied=operations,
            handoffConnections=[{"uuid": "87654321-4321-4321-4321-cba987654321", "type": "vpn", "device": "tun0"}],
        )
        active_result = helper.validate_warp_state(active, self.lease_id)
        self.assertEqual("active", active_result["phase"])
        self.assertEqual("tun0", active_result["handoffConnections"][0]["device"])

    def test_rejects_inconsistent_warp_lease_fields_and_route_progress(self):
        state = self.warp_state(self.warp_plan())
        invalid_states = (
            dict(state, extra=True),
            dict(state, version=True),
            dict(state, version=helper.STATE_VERSION + 1),
            dict(state, uuid="87654321-4321-4321-4321-cba987654321"),
            dict(state, uid=True),
            dict(state, uid=0),
            dict(state, mode="routes"),
            dict(state, phase="unknown"),
            dict(state, interfaceName="eth0"),
            dict(state, socketName="other.sock"),
            dict(state, plan=dict(state["plan"], interfaceName="ozero987654321")),
            dict(state, dnsServers=[]),
            dict(state, dnsServers=["not-an-ip"]),
            dict(state, dnsServers=["1.1.1.1", "1.1.1.1"]),
            dict(state, dnsApplied=1),
            dict(state, pid=True),
            dict(state, pid=1),
            dict(state, startTicks=-1),
            dict(state, pid=4242),
            dict(state, applied=[{"kind": "unexpected"}]),
            dict(state, phase="active"),
            dict(state, handoffConnections=[{"uuid": "bad", "type": "vpn", "device": "tun0"}]),
        )
        for invalid in invalid_states:
            with self.subTest(invalid=invalid), self.assertRaises(helper.HelperError):
                helper.validate_warp_state(invalid, self.lease_id)

    def test_validates_and_rejects_bydpi_lease_lifecycle_identities(self):
        state = {
            "version": helper.STATE_VERSION,
            "uuid": self.lease_id,
            "uid": 1000,
            "mode": "byedpi",
            "phase": "starting",
            "listenPort": 1080,
            "pid": None,
            "startTicks": None,
        }
        self.assertEqual(state, helper.validate_bydpi_state(state, self.lease_id))
        active = dict(state, phase="active", pid=4242, startTicks=25)
        self.assertEqual(active, helper.validate_bydpi_state(active, self.lease_id))

        invalid_states = (
            dict(state, extra=True),
            dict(state, version=False),
            dict(state, uuid="87654321-4321-4321-4321-cba987654321"),
            dict(state, uid=True),
            dict(state, uid=0),
            dict(state, mode="hev"),
            dict(state, phase="unknown"),
            dict(state, listenPort=True),
            dict(state, listenPort=80),
            dict(state, pid=True),
            dict(state, pid=1),
            dict(state, startTicks=-1),
            dict(state, pid=4242),
            dict(state, phase="active"),
        )
        for invalid in invalid_states:
            with self.subTest(invalid=invalid), self.assertRaises(helper.HelperError):
                helper.validate_bydpi_state(invalid, self.lease_id)

    def test_hev_state_validates_file_identity_and_process_lifecycle(self):
        state = {
            "version": helper.STATE_VERSION,
            "uuid": self.lease_id,
            "uid": 1000,
            "mode": "hev",
            "phase": "starting",
            "interfaceName": self.interface_name,
            "configName": "hev-" + self.lease_id + ".yaml",
            "pid": None,
            "startTicks": None,
        }
        self.assertEqual(state, helper.validate_hev_state(state, self.lease_id))
        active = dict(state, phase="active", pid=4242, startTicks=25)
        self.assertEqual(active, helper.validate_hev_state(active, self.lease_id))

        invalid_states = (
            {**state, "extra": True},
            dict(state, version=True),
            dict(state, version=helper.STATE_VERSION + 1),
            dict(state, uuid="87654321-4321-4321-4321-cba987654321"),
            dict(state, uid=True),
            dict(state, uid=0),
            dict(state, mode="warp"),
            dict(state, phase="unknown"),
            dict(state, interfaceName="eth0"),
            dict(state, configName="other.yaml"),
            dict(state, pid=True),
            dict(state, pid=1),
            dict(state, startTicks=True),
            dict(state, startTicks=-1),
            dict(state, pid=4242),
            dict(state, phase="active"),
        )
        for invalid in invalid_states:
            with self.subTest(invalid=invalid), self.assertRaises(helper.HelperError):
                helper.validate_hev_state(invalid, self.lease_id)

    def test_tgwss_underlay_state_requires_valid_identity_progress_and_active_routes(self):
        operations = helper.planned_tgwss_route_operations(self.interface_name)
        state = {
            "version": helper.STATE_VERSION,
            "uuid": self.lease_id,
            "uid": 1000,
            "mode": "tgwss-warp-egress",
            "phase": "starting",
            "interfaceName": self.interface_name,
            "parentUuid": "87654321-4321-4321-4321-cba987654321",
            "pid": None,
            "startTicks": None,
            "applied": [],
        }
        self.assertEqual(state, helper.validate_tgwss_underlay_state(state, self.lease_id))
        active = dict(state, phase="active", pid=4242, startTicks=0, applied=operations)
        self.assertEqual(active, helper.validate_tgwss_underlay_state(active, self.lease_id))

        invalid_states = (
            {**state, "unexpected": True},
            dict(state, version=True),
            dict(state, uuid="87654321-4321-4321-4321-cba987654321"),
            dict(state, uid=True),
            dict(state, uid=0),
            dict(state, mode="warp"),
            dict(state, phase="failed"),
            dict(state, interfaceName="eth0"),
            dict(state, parentUuid="bad-uuid"),
            dict(state, pid=True),
            dict(state, pid=1),
            dict(state, startTicks=True),
            dict(state, startTicks=-1),
            dict(state, pid=4242),
            dict(state, applied=None),
            dict(state, applied=[{**operations[0], "kind": "unexpected"}]),
            dict(state, phase="active"),
            dict(active, applied=[]),
        )
        for invalid in invalid_states:
            with self.subTest(invalid=invalid), self.assertRaises(helper.HelperError):
                helper.validate_tgwss_underlay_state(invalid, self.lease_id)

    def test_route_lease_state_accepts_legacy_shape_and_rejects_invalid_journal_progress(self):
        plan = helper.validate_routes_request(self.warp_plan())
        tunnel_uuid = "87654321-4321-4321-4321-cba987654321"
        expected = helper.planned_route_operations(plan)
        state = {
            "version": helper.STATE_VERSION,
            "uuid": self.lease_id,
            "uid": 1000,
            "tunnelUuid": tunnel_uuid,
            "mode": "routes",
            "phase": "starting",
            "plan": plan,
            "applied": [],
        }
        self.assertEqual([], helper.validate_route_state(state, self.lease_id)["handoffConnections"])
        active = dict(state, phase="active", applied=expected,
                      handoffConnections=[{"uuid": tunnel_uuid, "type": "vpn", "device": "tun0"}])
        self.assertEqual("tun0", helper.validate_route_state(active, self.lease_id)["handoffConnections"][0]["device"])

        legacy = dict(state, hevUuid=state["tunnelUuid"])
        del legacy["tunnelUuid"]
        self.assertEqual(tunnel_uuid, helper.validate_route_state(legacy, self.lease_id)["tunnelUuid"])

        invalid_states = (
            None,
            {**state, "extra": True},
            dict(state, version=True),
            dict(state, mode="warp"),
            dict(state, uuid="00000000-0000-4000-8000-000000000001"),
            dict(state, uid=True),
            dict(state, uid=0),
            dict(state, tunnelUuid=self.lease_id),
            dict(state, phase="unknown"),
            dict(state, applied=None),
            dict(state, applied=[{"kind": "not-owned"}]),
            dict(state, phase="active"),
            dict(state, handoffConnections=[{"uuid": "bad", "type": "vpn", "device": "tun0"}]),
        )
        for invalid in invalid_states:
            with self.subTest(invalid=invalid), self.assertRaises(helper.HelperError):
                helper.validate_route_state(invalid, self.lease_id)

    def warp_plan(self):
        return {
            "version": helper.PLAN_VERSION,
            "mode": "routes",
            "interfaceName": self.interface_name,
            "addresses": ["10.64.0.2/32"],
            "mtu": 1280,
            "fwmark": helper.FWMARK,
            "tunnelRoutes": ["0.0.0.0/1", "128.0.0.0/1"],
            "bypassRoutes": ["198.51.100.8/32"],
        }

    def warp_state(self, plan):
        return {
            "version": helper.STATE_VERSION,
            "uuid": self.lease_id,
            "uid": 1000,
            "mode": "warp",
            "phase": "starting",
            "interfaceName": self.interface_name,
            "socketName": self.interface_name + ".sock",
            "pid": None,
            "startTicks": None,
            "plan": copy.deepcopy(plan),
            "dnsServers": ["1.1.1.1"],
            "dnsApplied": False,
            "applied": [],
        }


if __name__ == "__main__":
    unittest.main()
