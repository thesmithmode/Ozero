import copy
import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock
from desktop.tests.test_helper_policy_fakeip_ipv6 import policy_request


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
LEASE_STATE_PATH = Path(__file__).resolve().parents[1] / "linux" / "helper-src" / "lease_state.py"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_state_validation", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)

source_loader = importlib.machinery.SourceFileLoader(
    "ozero_net_helper_state_validation_source", str(HELPER_PATH),
)
source_spec = importlib.util.spec_from_loader(source_loader.name, source_loader)
source_helper = importlib.util.module_from_spec(source_spec)
source_loader.exec_module(source_helper)
lease_state_source = LEASE_STATE_PATH.read_text(encoding="utf-8")
exec(compile(lease_state_source, str(LEASE_STATE_PATH), "exec"), vars(source_helper))


class StateValidationFixture(unittest.TestCase):
    helper = helper
    lease_id = "12345678-1234-1234-1234-123456789abc"
    interface_name = "ozero123456789"


class HelperStateValidationTest(StateValidationFixture):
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
            "startup-guard": "validate_startup_guard_state",
        }
        for mode, validator in validators.items():
            with self.subTest(mode=mode), mock.patch.object(self.helper, validator, return_value=mode) as validate:
                self.assertEqual(mode, self.helper.validate_state({"mode": mode}, self.lease_id))
                validate.assert_called_once_with({"mode": mode}, self.lease_id)
        for value in (None, [], {"mode": "unknown"}):
            with self.subTest(value=value), self.assertRaisesRegex(self.helper.HelperError, "state is invalid"):
                self.helper.validate_state(value, self.lease_id)

    def test_early_local_capture_journals_are_exact_and_old_journals_still_restore(self):
        route_plan = self.helper.validate_routes_request(policy_request(False))
        parent = "87654321-4321-4321-4321-cba987654321"
        legacy = {"version": self.helper.STATE_VERSION, "uuid": self.lease_id, "uid": 1000,
                  "tunnelUuid": parent, "mode": "routes", "phase": "starting", "plan": route_plan,
                  "applied": self.helper.planned_route_operations(route_plan)}
        self.assertNotIn("earlyLocalCapture", self.helper.validate_route_state(legacy, self.lease_id))
        operations = self.helper.planned_route_operations(route_plan, early_capture=True)
        kinds = [operation["kind"] for operation in operations]
        self.assertLess(kinds.index("early_continue"), kinds.index("early_mark"))
        self.assertLess(kinds.index("early_mark"), kinds.index("early_reject"))
        self.assertLess(kinds.index("early_reject"), kinds.index("early_capture"))
        self.assertLess(kinds.index("guard_route"), kinds.index("early_capture"))
        self.assertLess(kinds.index("early_capture"), kinds.index("tunnel_route"))
        current = dict(legacy, earlyLocalCapture=True, applied=operations)
        self.assertTrue(self.helper.validate_route_state(current, self.lease_id)["earlyLocalCapture"])
        for bad in (dict(current, earlyLocalCapture=False), dict(current, applied=operations[:-2] + operations[-1:]),
                    {key: value for key, value in current.items() if key != "earlyLocalCapture"}):
            with self.subTest(bad=bad), self.assertRaises(self.helper.HelperError):
                self.helper.validate_route_state(bad, self.lease_id)
        for length in (0, kinds.index("early_continue") + 1, kinds.index("early_capture") + 1):
            partial = dict(current, applied=operations[:length])
            self.assertEqual(partial["applied"], self.helper.validate_route_state(partial, self.lease_id)["applied"])

        warp_plan = self.warp_plan()
        validated = self.helper.validate_routes_request(warp_plan, allow_egress_only=True)
        old_warp = self.warp_state(warp_plan)
        self.assertNotIn("earlyLocalCapture", self.helper.validate_warp_state(old_warp, self.lease_id))
        new_warp = dict(old_warp, earlyLocalCapture=True, boundGuardFingerprint="a" * 64,
                        applied=self.helper.planned_route_operations(validated, early_capture=True))
        self.assertTrue(self.helper.validate_warp_state(new_warp, self.lease_id)["earlyLocalCapture"])
        with self.assertRaises(self.helper.HelperError):
            self.helper.validate_warp_state(dict(new_warp, earlyLocalCapture=False), self.lease_id)

    def test_startup_guard_route_journal_owns_exact_local_policy_only(self):
        guard = "87654321-4321-4321-4321-cba987654321"
        parent = "fedcba98-7654-3210-1234-567890abcdef"
        plan = self.helper.validate_routes_request(policy_request(False))
        route = {"version": self.helper.STATE_VERSION, "uuid": self.lease_id, "uid": 1000,
                 "tunnelUuid": parent, "mode": "routes", "phase": "active", "plan": plan,
                 "applied": self.helper.planned_route_operations(plan), "dnsBackend": "resolved",
                 "linkIndex": 42, "startupGuardUuid": guard}
        self.assertEqual(self.helper.validate_state(route, self.lease_id)["startupGuardUuid"], guard)
        for foreign in (self.lease_id, parent, None, True, "not-a-lease"):
            with self.subTest(foreign=foreign), self.assertRaises(self.helper.HelperError):
                self.helper.validate_state({**route, "startupGuardUuid": foreign}, self.lease_id)

    def test_guarded_resolved_dns_journal_round_trip_routes_and_warp(self):
        guard = {"uid": 992, "fingerprint": "a" * 64}
        plan = self.helper.validate_routes_request(policy_request(False))
        applied = self.helper.planned_route_operations(plan)
        route = {"version": self.helper.STATE_VERSION, "uuid": self.lease_id, "uid": 1000,
                 "tunnelUuid": "87654321-4321-4321-4321-cba987654321", "mode": "routes", "phase": "active",
                 "plan": plan, "applied": applied, "dnsBackend": "resolved-guarded",
                 "dnsResolvedGuard": guard, "linkIndex": 42}
        warp_plan = self.warp_plan()
        warp_applied = self.helper.planned_route_operations(
            self.helper.validate_routes_request(warp_plan, allow_egress_only=True)
        )
        warp = dict(self.warp_state(warp_plan), phase="active", pid=4242, startTicks=25, dnsApplied=True,
                    dnsBackend="resolved-guarded", applied=warp_applied, dnsResolvedGuard=guard, linkIndex=42)
        for value, validator in ((route, self.helper.validate_route_state), (warp, self.helper.validate_warp_state)):
            with self.subTest(mode=value["mode"]):
                result = validator(value, self.lease_id)
                self.assertEqual(guard, result["dnsResolvedGuard"])
                self.assertEqual(result, validator(result, self.lease_id))
                self.assertEqual(result, self.helper.validate_state(value, self.lease_id))
                self.assert_resolver_guard_requires_link_identity(value)
                starting = dict(value, phase="starting", dnsResolvedGuard={"uid": 992})
                self.assertEqual({"uid": 992}, validator(starting, self.lease_id)["dnsResolvedGuard"])
                for bad in (
                    dict(value, dnsResolvedGuard={"uid": 992}),
                    dict(value, dnsResolvedGuard={"uid": True, "fingerprint": "a" * 64}),
                    dict(value, dnsResolvedGuard={"uid": 0, "fingerprint": "a" * 64}),
                    dict(value, dnsResolvedGuard={"uid": 992, "fingerprint": "bad"}),
                    dict(value, dnsBackend="resolved"),
                    {key: field for key, field in value.items() if key != "dnsResolvedGuard"},
                ):
                    with self.subTest(bad=bad), self.assertRaises(self.helper.HelperError):
                        validator(bad, self.lease_id)
        # Exact Stop may have reverted DNS before retiring later resources.
        self.assertEqual(guard, self.helper.validate_route_state(
            dict(route, phase="stopping", applied=applied[:-1]), self.lease_id
        )["dnsResolvedGuard"])
        self.assertEqual(guard, self.helper.validate_warp_state(
            dict(warp, phase="stopping", dnsApplied=False, applied=[]), self.lease_id
        )["dnsResolvedGuard"])

    def assert_resolver_guard_requires_link_identity(self, value):
        for phase in ("starting", "active", "stopping"):
            malformed = {key: field for key, field in value.items() if key != "linkIndex"}
            malformed["phase"] = phase
            for bad_index in (None, True, 0, 2147483648):
                bad = malformed if bad_index is None else dict(malformed, linkIndex=bad_index)
                with self.subTest(phase=phase, bad_index=bad_index), self.assertRaisesRegex(
                    self.helper.HelperError, "resolver guard link identity"
                ):
                    self.helper.validate_state(bad, self.lease_id)

    def test_validates_starting_and_active_warp_lease_states(self):
        plan = self.warp_plan()
        state = self.warp_state(plan)
        validated = self.helper.validate_warp_state(state, self.lease_id)
        self.assertEqual(["1.1.1.1"], validated["dnsServers"])
        self.assertIsNone(validated["dnsBackend"])
        self.assertEqual([], validated["handoffConnections"])

        operations = self.helper.planned_route_operations(self.helper.validate_routes_request(plan, allow_egress_only=True))
        active = dict(
            state,
            phase="active",
            pid=4242,
            startTicks=25,
            dnsApplied=True,
            dnsBackend="nftables",
            applied=operations,
            handoffConnections=[{"uuid": "87654321-4321-4321-4321-cba987654321", "type": "vpn", "device": "tun0"}],
        )
        active_result = self.helper.validate_warp_state(active, self.lease_id)
        legacy_active = dict(active)
        del legacy_active["dnsBackend"]
        legacy_round_trip = self.helper.validate_warp_state(
            self.helper.validate_warp_state(legacy_active, self.lease_id), self.lease_id
        )
        self.assertNotIn("dnsBackend", legacy_round_trip)
        with self.assertRaises(self.helper.HelperError):
            self.helper.validate_warp_state(dict(legacy_active, dnsBackend=None), self.lease_id)
        self.assertEqual("resolved", self.helper.validate_warp_state(
            dict(active, dnsBackend="resolved"), self.lease_id
        )["dnsBackend"])
        self.assertEqual("active", active_result["phase"])
        self.assertEqual("tun0", active_result["handoffConnections"][0]["device"])
        stopping = dict(state, phase="stopping", preserveOnConflict=False)
        self.assertIs(False, self.helper.validate_warp_state(stopping, self.lease_id)["preserveOnConflict"])
        for invalid in (dict(stopping, preserveOnConflict=1), dict(state, preserveOnConflict=True)):
            with self.assertRaises(self.helper.HelperError):
                self.helper.validate_warp_state(invalid, self.lease_id)

    def test_warp_dns_snapshot_is_validated_and_legacy_state_still_round_trips(self):
        plan = self.warp_plan()
        fingerprint = "a" * 64
        state = dict(self.warp_state(plan), dnsApplied=True, dnsBackend="nftables",
                     dnsGuardFingerprint=fingerprint, linkIndex=42)
        validated = self.helper.validate_warp_state(state, self.lease_id)
        self.assertEqual(fingerprint, validated["dnsGuardFingerprint"])
        self.assertEqual(validated, self.helper.validate_warp_state(validated, self.lease_id))
        stopped = dict(validated, phase="stopping")
        self.assertEqual(fingerprint, self.helper.validate_warp_state(stopped, self.lease_id)["dnsGuardFingerprint"])
        legacy = dict(state)
        legacy.pop("dnsGuardFingerprint")
        self.assertNotIn("dnsGuardFingerprint", self.helper.validate_warp_state(legacy, self.lease_id))
        for invalid in (
            dict(state, dnsGuardFingerprint="z" * 64),
            dict(state, dnsGuardFingerprint=None),
            dict(state, dnsBackend="resolved"),
            dict(state, dnsApplied=False),
            dict(state, plan=dict(plan, egressOnly=True, tunnelRoutes=[])),
        ):
            with self.subTest(invalid=invalid), self.assertRaises(self.helper.HelperError):
                self.helper.validate_warp_state(invalid, self.lease_id)

    def test_warp_egress_family_state_roundtrip_and_legacy_cleanup(self):
        plan = dict(self.warp_plan(), egressOnly=True, tunnelRoutes=[],
                    addresses=["10.64.0.2/32", "fd00::2/128"])
        state = self.warp_state(plan)
        for families in ([4], [6], [4, 6]):
            expected = self.helper.validate_warp_state(dict(state, egressFamilies=families), self.lease_id)
            self.assertEqual(families, expected["egressFamilies"])
            self.assertEqual(expected, self.helper.validate_warp_state(expected, self.lease_id))
        self.assertNotIn("egressFamilies", self.helper.validate_warp_state(state, self.lease_id))
        for families in (None, 4, [], [4,4], [6,4], [4.0], [True], [5], [4,6,6]):
            with self.subTest(families=families), self.assertRaises(self.helper.HelperError):
                self.helper.validate_warp_state(dict(state, egressFamilies=families), self.lease_id)
        single = self.warp_state(dict(plan, addresses=["10.64.0.2/32"]))
        with self.assertRaises(self.helper.HelperError):
            self.helper.validate_warp_state(dict(single, egressFamilies=[4, 6]), self.lease_id)
        with self.assertRaises(self.helper.HelperError):
            self.helper.validate_warp_state(dict(self.warp_state(self.warp_plan()), egressFamilies=[4]), self.lease_id)

    def test_rejects_inconsistent_warp_lease_fields_and_route_progress(self):
        state = self.warp_state(self.warp_plan())
        invalid_states = (
            dict(state, extra=True),
            dict(state, version=True),
            dict(state, version=self.helper.STATE_VERSION + 1),
            dict(state, uuid="87654321-4321-4321-4321-cba987654321"),
            dict(state, uid=True),
            dict(state, uid=0),
            dict(state, mode="routes"),
            dict(state, phase="unknown"),
            dict(state, interfaceName="eth0"),
            dict(state, socketName="other.sock"),
            dict(state, plan=dict(state["plan"], mode="unknown")),
            dict(state, plan=None),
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
            with self.subTest(invalid=invalid), self.assertRaises(self.helper.HelperError):
                self.helper.validate_warp_state(invalid, self.lease_id)

    def test_validates_and_rejects_bydpi_lease_lifecycle_identities(self):
        state = {
            "version": self.helper.STATE_VERSION,
            "uuid": self.lease_id,
            "uid": 1000,
            "mode": "byedpi",
            "phase": "starting",
            "listenPort": 1080,
            "pid": None,
            "startTicks": None,
        }
        self.assertEqual(state, self.helper.validate_bydpi_state(state, self.lease_id))
        active = dict(state, phase="active", pid=4242, startTicks=25)
        self.assertEqual(active, self.helper.validate_bydpi_state(active, self.lease_id))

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
            with self.subTest(invalid=invalid), self.assertRaises(self.helper.HelperError):
                self.helper.validate_bydpi_state(invalid, self.lease_id)

    def test_hev_state_validates_file_identity_and_process_lifecycle(self):
        state = {
            "version": self.helper.STATE_VERSION,
            "uuid": self.lease_id,
            "uid": 1000,
            "mode": "hev",
            "phase": "starting",
            "interfaceName": self.interface_name,
            "configName": "hev-" + self.lease_id + ".yaml",
            "pid": None,
            "startTicks": None,
        }
        self.assertEqual(state, self.helper.validate_hev_state(state, self.lease_id))
        active = dict(state, phase="active", pid=4242, startTicks=25)
        self.assertEqual(active, self.helper.validate_hev_state(active, self.lease_id))

        invalid_states = (
            {**state, "extra": True},
            dict(state, version=True),
            dict(state, version=self.helper.STATE_VERSION + 1),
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
            with self.subTest(invalid=invalid), self.assertRaises(self.helper.HelperError):
                self.helper.validate_hev_state(invalid, self.lease_id)

    def test_tgwss_underlay_state_requires_valid_identity_progress_and_active_routes(self):
        operations = self.helper.planned_tgwss_route_operations(self.interface_name)
        state = {
            "version": self.helper.STATE_VERSION,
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
        self.assertEqual(state, self.helper.validate_tgwss_underlay_state(state, self.lease_id))
        active = dict(state, phase="active", pid=4242, startTicks=0, applied=operations)
        self.assertEqual(active, self.helper.validate_tgwss_underlay_state(active, self.lease_id))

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
            with self.subTest(invalid=invalid), self.assertRaises(self.helper.HelperError):
                self.helper.validate_tgwss_underlay_state(invalid, self.lease_id)

    def test_full_tgwss_recovery_is_bound_to_exact_family_routes_and_link_identity(self):
        parent = "87654321-4321-4321-4321-cba987654321"
        for dual in (False, True):
            operations = self.helper.planned_tgwss_route_operations(self.interface_name, True, dual)
            self.assertEqual([4, 6] if dual else [4],
                             [op["family"] for op in operations if op["kind"] == "tgwss_mark_rule"])
            self.assertEqual(["0.0.0.0/0", "::/0"] if dual else ["0.0.0.0/0"],
                             [op["value"] for op in operations if op["kind"] == "tgwss_target_route"])
            state = {"version": self.helper.STATE_VERSION, "uuid": self.lease_id, "uid": 1000,
                     "mode": "tgwss-warp-egress", "phase": "active", "interfaceName": self.interface_name,
                     "parentUuid": parent, "pid": 4242, "startTicks": 25, "applied": operations,
                     "linkIndex": 42, "fullFallback": True, "ipv6Enabled": dual}
            self.assertEqual(state, self.helper.validate_state(state, self.lease_id))
            for bad in (dict(state, linkIndex=True), dict(state, linkIndex=0), dict(state, linkIndex=2147483648),
                        dict(state, fullFallback=False), dict(state, ipv6Enabled=1),
                        dict(state, ipv6Enabled=not dual), dict(state, applied=operations[:-1])):
                with self.subTest(dual=dual, bad=bad), self.assertRaises(self.helper.HelperError):
                    self.helper.validate_state(bad, self.lease_id)

    def test_untracked_managed_child_journal_requires_pid_without_forged_start_ticks(self):
        common = {"version": self.helper.STATE_VERSION, "uuid": self.lease_id, "uid": 1000,
                  "phase": "untracked", "pid": 4242, "startTicks": None}
        hev = dict(common, mode="hev", interfaceName=self.interface_name,
                   configName="hev-" + self.lease_id + ".yaml")
        dpi = dict(common, mode="byedpi", listenPort=18080)
        for state in (hev, dpi):
            self.assertEqual(state, self.helper.validate_state(state, self.lease_id))
            for invalid in (dict(state, pid=None), dict(state, startTicks=25)):
                with self.subTest(mode=state["mode"], invalid=invalid), self.assertRaisesRegex(
                    self.helper.HelperError, "untracked lease must contain only the child PID"
                ):
                    self.helper.validate_state(invalid, self.lease_id)

    def test_warp_group_only_owns_a_matching_egress_lease_with_family_and_link_identity(self):
        group = "87654321-4321-4321-4321-cba987654321"
        plan = dict(self.warp_plan(), egressOnly=True, tunnelRoutes=[],
                    addresses=["10.64.0.2/32", "fd00::2/128"])
        state = dict(self.warp_state(plan), policyGroupId=group, egressFamilies=[4, 6], linkIndex=42)
        result = self.helper.validate_state(state, self.lease_id)
        self.assertEqual(group, result["policyGroupId"])
        self.assertEqual([4, 6], result["egressFamilies"])
        self.assertEqual(42, result["linkIndex"])
        self.assertEqual(result, self.helper.validate_state(result, self.lease_id))
        for invalid in (dict(state, linkIndex=True), dict(state, linkIndex=0), dict(state, linkIndex="42"),
                        dict(state, policyGroupId="not-a-group"),
                        dict(self.warp_state(self.warp_plan()), policyGroupId=group)):
            with self.subTest(invalid=invalid), self.assertRaises(self.helper.HelperError):
                self.helper.validate_state(invalid, self.lease_id)

    def warp_plan(self):
        return {
            "version": self.helper.PLAN_VERSION,
            "mode": "routes",
            "interfaceName": self.interface_name,
            "addresses": ["10.64.0.2/32"],
            "mtu": 1280,
            "fwmark": self.helper.FWMARK,
            "tunnelRoutes": ["0.0.0.0/1", "128.0.0.0/1"],
            "bypassRoutes": ["198.51.100.8/32"],
        }

    def warp_state(self, plan):
        return {
            "version": self.helper.STATE_VERSION,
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


class HelperRouteAndTunnelStateValidationTest(StateValidationFixture):
    def test_route_lease_state_accepts_legacy_shape_and_rejects_invalid_journal_progress(self):
        plan = self.helper.validate_routes_request(policy_request(False))
        tunnel_uuid = "87654321-4321-4321-4321-cba987654321"
        expected = self.helper.planned_route_operations(plan)
        state = {
            "version": self.helper.STATE_VERSION,
            "uuid": self.lease_id,
            "uid": 1000,
            "tunnelUuid": tunnel_uuid,
            "mode": "routes",
            "phase": "starting",
            "plan": plan,
            "applied": [],
        }
        self.assertEqual([], self.helper.validate_route_state(state, self.lease_id)["handoffConnections"])
        stopping = dict(state, phase="stopping", preserveOnConflict=False)
        self.assertIs(False, self.helper.validate_route_state(stopping, self.lease_id)["preserveOnConflict"])
        for invalid in (dict(stopping, preserveOnConflict=1), dict(state, preserveOnConflict=True)):
            with self.assertRaises(self.helper.HelperError):
                self.helper.validate_route_state(invalid, self.lease_id)
        self.assertIsNone(self.helper.validate_route_state(state, self.lease_id)["dnsBackend"])
        journaled = dict(state, dnsBackend="nftables", applied=expected[:])
        self.assertEqual("nftables", self.helper.validate_route_state(journaled, self.lease_id)["dnsBackend"])
        fingerprint = "a" * 64
        self.assertEqual(fingerprint, self.helper.validate_route_state(
            dict(journaled, dnsGuardFingerprint=fingerprint), self.lease_id,
        )["dnsGuardFingerprint"])
        for invalid in (dict(journaled, dnsGuardFingerprint="x" * 64),
                        dict(journaled, dnsGuardFingerprint=True),
                        dict(journaled, dnsBackend="resolved", dnsGuardFingerprint=fingerprint)):
            with self.assertRaises(self.helper.HelperError):
                self.helper.validate_route_state(invalid, self.lease_id)
        active = dict(state, phase="active", dnsBackend="nftables", applied=expected,
                      handoffConnections=[{"uuid": tunnel_uuid, "type": "vpn", "device": "tun0"}])
        self.assertEqual("tun0", self.helper.validate_route_state(active, self.lease_id)["handoffConnections"][0]["device"])
        legacy_active = dict(active)
        del legacy_active["dnsBackend"]
        legacy_round_trip = self.helper.validate_route_state(
            self.helper.validate_route_state(legacy_active, self.lease_id), self.lease_id
        )
        self.assertNotIn("dnsBackend", legacy_round_trip)
        with self.assertRaises(self.helper.HelperError):
            self.helper.validate_route_state(dict(legacy_active, dnsBackend=None), self.lease_id)

        legacy = dict(state, hevUuid=state["tunnelUuid"])
        del legacy["tunnelUuid"]
        self.assertEqual(tunnel_uuid, self.helper.validate_route_state(legacy, self.lease_id)["tunnelUuid"])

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
            with self.subTest(invalid=invalid), self.assertRaises(self.helper.HelperError):
                self.helper.validate_route_state(invalid, self.lease_id)

    def test_bridge_return_guard_journal_is_backward_compatible_and_reverses_cleanup_safely(self):
        plan = self.helper.validate_routes_request(dict(policy_request(False), bridgeRouteTables=[20300, 20301]))
        state = {
            "version": self.helper.STATE_VERSION, "uuid": self.lease_id, "uid": 1000,
            "tunnelUuid": "87654321-4321-4321-8321-cba987654321",
            "mode": "routes", "phase": "active", "plan": plan, "dnsBackend": "nftables",
        }
        old = dict(state, applied=self.helper.planned_route_operations(plan))
        self.assertNotIn("bridgeReturnGuards", self.helper.validate_route_state(old, self.lease_id))
        guards = self.helper.planned_bridge_return_guards(plan)
        self.assertEqual(["192.0.2.1/32", "2001:db8::1/128", "192.0.2.2/32", "2001:db8::2/128"],
                         [guard["value"] for guard in guards])
        current = dict(state, bridgeReturnGuards=True, applied=self.helper.planned_route_operations(plan, True))
        self.assertEqual(guards, current["applied"][:4])
        self.assertEqual("bridge_route_table", current["applied"][4]["kind"])
        self.assertIs(True, self.helper.validate_route_state(current, self.lease_id)["bridgeReturnGuards"])
        host = {"phase": "mutating", "sysctls": [{"kind": "ipv4Forward", "original": 1},
                            {"kind": "ipv6Forward", "name": "all", "original": 1}]}
        self.assertEqual(host, self.helper.validate_route_state(
            dict(current, bridgeHostState=host), self.lease_id,
        )["bridgeHostState"])
        unexpected_global_forward = dict(host, sysctls=host["sysctls"] + [
            {"kind": "ipv6Forward", "name": "default", "original": 1},
        ])
        with self.assertRaises(self.helper.HelperError):
            self.helper.validate_route_state(dict(current, bridgeHostState=unexpected_global_forward), self.lease_id)
        for invalid_index in (True, 0, 2147483648):
            with self.assertRaisesRegex(self.helper.HelperError, "route lease link identity"):
                self.helper.validate_route_state(dict(current, linkIndex=invalid_index), self.lease_id)
        plain_plan = self.helper.validate_routes_request(policy_request(False))
        with self.assertRaisesRegex(self.helper.HelperError, "Bridge guard journal"):
            self.helper.validate_route_state(dict(current, plan=plain_plan,
                applied=self.helper.planned_route_operations(plain_plan)), self.lease_id)
        for invalid in (dict(host, sysctls=[]), dict(host, sysctls=host["sysctls"] + [
                {"kind": "ipv6Forward", "name": "../etc", "ifindex": 1, "original": 0}]),
                dict(host, sysctls=host["sysctls"] + [{"kind": "ipv4Forward", "original": 1}])):
            with self.assertRaises(self.helper.HelperError):
                self.helper.validate_route_state(dict(current, bridgeHostState=invalid), self.lease_id)
        with self.assertRaises(self.helper.HelperError):
            self.helper.validate_route_state(dict(old, bridgeHostState=host), self.lease_id)
        for invalid in (dict(current, bridgeReturnGuards=False), dict(current, bridgeReturnGuards=1),
                        dict(current, applied=old["applied"]), dict(current, applied=current["applied"][1:])):
            with self.subTest(invalid=invalid), self.assertRaises(self.helper.HelperError):
                self.helper.validate_route_state(invalid, self.lease_id)

    def test_bridge_probe_journal_roundtrips_only_exact_ordered_owned_startup_prefix(self):
        plan = self.helper.validate_routes_request(dict(policy_request(False), bridgeRouteTables=[20300, 20301, 20302]))
        tunnel = "87654321-4321-4321-8321-cba987654321"
        state = {"version": self.helper.STATE_VERSION, "uuid": self.lease_id, "uid": 1000,
                 "tunnelUuid": tunnel, "mode": "routes", "phase": "active", "plan": plan,
                 "dnsBackend": "nftables", "bridgeReturnGuards": True,
                 "applied": self.helper.planned_route_operations(plan, True)}
        entries = [
            {"slot": 0, "parentUuid": "11111111-1111-4111-8111-111111111111",
             "interfaceName": "ozero-warp1", "linkIndex": 41, "applied": 3},
            {"slot": 1, "parentUuid": "22222222-2222-4222-8222-222222222222",
             "interfaceName": "ozero-fptn", "linkIndex": 42, "applied": 1},
            {"slot": 2, "parentUuid": "33333333-3333-4333-8333-333333333333",
             "interfaceName": "ozero-urnet", "linkIndex": 43, "applied": 0},
        ]
        self.assertEqual(entries, self.helper.validate_route_state(
            dict(state, bridgeProbeLookups=entries), self.lease_id)["bridgeProbeLookups"])
        for records in ([], [None], [dict(entries[0], extra=1)], [dict(entries[0], slot=True)],
                        [dict(entries[0], slot=3)], [dict(entries[0], linkIndex=True)],
                        [dict(entries[0], applied=4)], [dict(entries[0], interfaceName="ozero-sbox")],
                        [dict(entries[0], parentUuid=self.lease_id)], [dict(entries[0], parentUuid=tunnel)],
                        [entries[0], dict(entries[1], parentUuid=entries[0]["parentUuid"])],
                        [entries[0], dict(entries[1], interfaceName=entries[0]["interfaceName"])],
                        [entries[0], dict(entries[1], linkIndex=entries[0]["linkIndex"])],
                        [entries[1], entries[0]], [*entries[:2], dict(entries[2], applied=1)]):
            with self.subTest(records=records), self.assertRaises(self.helper.HelperError):
                self.helper.validate_route_state(dict(state, bridgeProbeLookups=records), self.lease_id)
        old = {key: value for key, value in state.items() if key != "bridgeReturnGuards"}
        old["applied"] = self.helper.planned_route_operations(plan)
        with self.assertRaisesRegex(self.helper.HelperError, "guarded route lease"):
            self.helper.validate_route_state(dict(old, bridgeProbeLookups=entries), self.lease_id)

    def test_bridge_host_restore_journal_rejects_ambiguous_or_unowned_sysctl_records(self):
        base = [{"kind": "ipv4Forward", "original": 1},
                {"kind": "ipv6Forward", "name": "all", "original": 0},
                {"kind": "ipv6Forward", "name": "default", "original": 1},
                {"kind": "ipv6Forward", "name": "eth0", "ifindex": 8, "original": 1},
                {"kind": "ipv6AcceptRa", "name": "eth0", "ifindex": 8, "original": 1}]
        restore = {"phase": "restoring", "sysctls": base,
                   "restoreLinks": ["ipv6Forward:default", "ipv6Forward:eth0"], "restoreRedirects": False}
        self.assertEqual(restore, self.helper.validate_bridge_host_state(restore))
        invalid = [
            dict(restore, phase="unknown"),
            dict(restore, phase="captured"),
            dict(restore, restoreLinks=["all"]),
            dict(restore, restoreLinks=["foreign"]),
            dict(restore, restoreLinks=["ipv6Forward:eth0", "ipv6Forward:eth0"]),
            dict(restore, restoreLinks=["ipv6Forward:eth0", []]),
            dict(restore, restoreRedirects=True),
            dict(restore, restoreRedirects=1),
            dict(restore, sysctls=[dict(base[0], original=0)] + base[1:]),
            dict(restore, sysctls=[None] + base[1:]),
            dict(restore, sysctls=[dict(base[0], original=True)] + base[1:]),
            dict(restore, sysctls=[dict(base[0], name="all")] + base[1:]),
            dict(restore, sysctls=[dict(base[0], kind="unknown")] + base[1:]),
            dict(restore, sysctls=base[1:]),
            dict(restore, sysctls=base[:1] + base[2:]),
            dict(restore, sysctls=base[:2] + base[3:]),
            dict(restore, sysctls=base[:3] + base[4:]),
            dict(restore, sysctls=base[:4] + [dict(base[4], ifindex=9)]),
            dict(restore, sysctls=base[:3] + [dict(base[3], ifindex=True)] + base[4:]),
            dict(restore, sysctls=base[:4] + [dict(base[4], original=2)]),
            dict(restore, sysctls=base[:4] + [dict(base[4], name="all", ifindex=8)]),
            dict(restore, sysctls=base[:3] + [dict(base[3], extra=True)] + base[4:]),
            dict(restore, sysctls=base[:3] + [dict(base[3], name=".")] + base[4:]),
            dict(restore, sysctls=base[:3] + [dict(base[3], name="../etc")] + base[4:])
        ]
        for value in invalid:
            with self.subTest(value=value), self.assertRaisesRegex(self.helper.HelperError, "Bridge host journal is invalid"):
                self.helper.validate_bridge_host_state(value)
        mixed = [dict(base[0], original=0),
                 {"kind": "ipv4AcceptRedirects", "original": 0},
                 {"kind": "ipv4LinkForward", "name": "default", "original": 1},
                 {"kind": "ipv4LinkForward", "name": "eth0", "ifindex": 8, "original": 1}] + base[1:]
        mixed_restore = dict(restore, sysctls=mixed,
                             restoreLinks=restore["restoreLinks"] + ["ipv4LinkForward:eth0"],
                             restoreRedirects=True)
        self.assertEqual(mixed_restore, self.helper.validate_bridge_host_state(mixed_restore))
        for invalid_mixed in (mixed[:1] + mixed[2:], mixed[:2] + mixed[3:],
                              [dict(mixed[0], original=1)] + mixed[1:],
                              mixed[:3] + [dict(mixed[3], ifindex=9)] + mixed[4:]):
            with self.assertRaisesRegex(self.helper.HelperError, "Bridge host journal is invalid"):
                self.helper.validate_bridge_host_state(dict(mixed_restore, sysctls=invalid_mixed))

    def test_planned_route_operations_covers_empty_full_lan_and_dns_plans(self):
        self.assertEqual([], self.helper.planned_route_operations({"egressOnly": True}))
        plan = {
            "bridgeRouteTables": [20300],
            "tunnelRoutes": ["0.0.0.0/1"],
            "bypassRoutes": ["192.0.2.0/24"],
            "bypassLan": True,
            "dnsServers": ["1.1.1.1"],
        }
        operations = self.helper.planned_route_operations(plan)
        self.assertEqual("bridge_route_table", operations[0]["kind"])
        self.assertIn({"kind": "dns", "servers": ["1.1.1.1"]}, operations)
        self.assertGreater(sum(item["kind"] == "bypass_rule" for item in operations), 1)

    def test_handoff_validation_covers_systemd_and_networkmanager_records(self):
        connection = {"uuid": "87654321-4321-4321-4321-cba987654321", "type": "vpn", "device": "tun0"}
        self.assertEqual([connection], self.helper.validate_handoff_connections([connection]))
        self.assertEqual([], self.helper.validate_handoff_connections([]))
        with mock.patch.object(self.helper, "validate_systemd_vpn_handoff", return_value={"unit": "ok"}) as validate:
            self.assertEqual([{"unit": "ok"}], self.helper.validate_handoff_connections([{"unit": "test"}]))
            validate.assert_called_once()
        for invalid in (None, [{}], [dict(connection), dict(connection)], [{"unit": "a"}, {"unit": "b"}]):
            with self.subTest(invalid=invalid), self.assertRaises(self.helper.HelperError):
                self.helper.validate_handoff_connections(invalid)

    def test_native_parent_identity_is_durable_and_legacy_journals_remain_readable(self):
        for mode, name, fields in (
            ("fptn-tun", "ozero-fptn", {}),
            ("urnetwork-tun", "ozero-urnet", {"addresses": ["10.88.0.2/32"], "mtu": 1400}),
        ):
            old = {"version": self.helper.STATE_VERSION, "uuid": self.lease_id, "uid": 1000,
                   "mode": mode, "phase": "active", "interfaceName": name, **fields}
            self.assertEqual(old, self.helper.validate_state(old, self.lease_id))
            new = dict(old, nativeIdentityRequired=True, linkIndex=42)
            self.assertEqual(new, self.helper.validate_state(new, self.lease_id))
            for phase in ("starting", "stopping"):
                pending = dict(old, phase=phase, nativeIdentityRequired=True)
                self.assertEqual(pending, self.helper.validate_state(pending, self.lease_id))
            for invalid in (dict(old, nativeIdentityRequired=True), dict(new, nativeIdentityRequired=False),
                            dict(new, nativeIdentityRequired=1), dict(new, linkIndex=True),
                            dict(new, linkIndex=0), dict(new, linkIndex=2147483648),
                            dict(new, linkIndex=None), dict(new, linkIndex="42")):
                with self.subTest(mode=mode, invalid=invalid), self.assertRaises(self.helper.HelperError):
                    self.helper.validate_state(invalid, self.lease_id)

    def test_fptn_tun_state_validation_accepts_owned_shape_and_rejects_bad_fields(self):
        state = {
            "version": self.helper.STATE_VERSION, "uuid": self.lease_id, "uid": 1000,
            "mode": "fptn-tun", "phase": "active", "interfaceName": "ozero-fptn",
        }
        self.assertEqual(state, self.helper.validate_fptn_tun_state(state, self.lease_id))
        for invalid in (
            dict(state, extra=True), dict(state, version=True), dict(state, uuid="bad"),
            dict(state, uid=True), dict(state, uid=0), dict(state, mode="warp"),
            dict(state, phase="failed"), dict(state, interfaceName="eth0"),
        ):
            with self.subTest(invalid=invalid), self.assertRaises(self.helper.HelperError):
                self.helper.validate_fptn_tun_state(invalid, self.lease_id)

    def test_urnetwork_tun_state_validates_plan_and_identity(self):
        state = {
            "version": self.helper.STATE_VERSION, "uuid": self.lease_id, "uid": 1000,
            "mode": "urnetwork-tun", "phase": "stopping", "interfaceName": "ozero-urnet",
            "addresses": ["100.64.0.1/32"], "mtu": 1400,
        }
        self.assertEqual(state, self.helper.validate_urnetwork_tun_state(state, self.lease_id))
        for invalid in (
            dict(state, extra=True), dict(state, version=True), dict(state, uuid="bad"),
            dict(state, uid=True), dict(state, uid=0), dict(state, mode="warp"),
            dict(state, phase="failed"), dict(state, interfaceName="eth0"),
        ):
            with self.subTest(invalid=invalid), self.assertRaises(self.helper.HelperError):
                self.helper.validate_urnetwork_tun_state(invalid, self.lease_id)

    def test_singbox_tun_state_validates_parent_identity_and_plan(self):
        state = {
            "version": self.helper.STATE_VERSION, "uuid": self.lease_id, "uid": 1000,
            "mode": "singbox-tun", "phase": "starting", "interfaceName": self.helper.POLICY_TUN_INTERFACE,
            "addresses": self.helper.POLICY_TUN_IPV4_ADDRESSES, "mtu": self.helper.POLICY_TUN_MTU,
            "parentUuid": None,
        }
        self.assertIsNone(self.helper.validate_singbox_tun_state(state, self.lease_id)["parentUuid"])
        parent_uuid = "87654321-4321-4321-4321-cba987654321"
        for invalid in (dict(state, parentUuid=self.lease_id),
                        dict(state, parentUuid=parent_uuid, byeDpiUuid=parent_uuid)):
            with self.assertRaises(self.helper.HelperError):
                self.helper.validate_singbox_tun_state(invalid, self.lease_id)
        self.assertEqual(parent_uuid, self.helper.validate_singbox_tun_state(
            dict(state, parentUuid=parent_uuid), self.lease_id,
        )["parentUuid"])
        classifier_uuid = "12345678-1234-4234-8234-123456789abc"
        self.assertEqual(classifier_uuid, self.helper.validate_singbox_tun_state(
            dict(state, classifierUuid=classifier_uuid), self.lease_id,
        )["classifierUuid"])
        for invalid in (
            dict(state, extra=True), dict(state, version=True), dict(state, uuid="bad"),
            dict(state, uid=True), dict(state, uid=0), dict(state, mode="warp"),
            dict(state, phase="failed"), dict(state, parentUuid="bad"),
            dict(state, classifierUuid="bad"), dict(state, classifierUuid=self.lease_id),
            dict(state, parentUuid=parent_uuid, classifierUuid=parent_uuid),
            dict(state, byeDpiUuid=parent_uuid, classifierUuid=parent_uuid),
        ):
            with self.subTest(invalid=invalid), self.assertRaises(self.helper.HelperError):
                self.helper.validate_singbox_tun_state(invalid, self.lease_id)


class ExtractedHelperStateValidationTest(HelperStateValidationTest):
    helper = source_helper


class ExtractedHelperRouteAndTunnelStateValidationTest(HelperRouteAndTunnelStateValidationTest):
    helper = source_helper


if __name__ == "__main__":
    unittest.main()
