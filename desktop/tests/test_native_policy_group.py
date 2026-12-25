"""Linux native policy groups own complete, bounded bridge and routing leases."""

import copy
import unittest
from unittest import mock

from test_singbox_run_mode import helper, bridge_config, run_request
from desktop.tests.helper_source_module import load_helper_with_sources

source_helper = load_helper_with_sources(
    "lease_state.py", "request_validation.py", "singbox_validation.py",
    module_name="ozero_native_group_source_contract",
)

GROUP = "09c7ef09-5515-4d22-91cf-5fce81df09b4"
WARP = "11111111-1111-4111-8111-111111111111"
FPTN = "22222222-2222-4222-8222-222222222222"
UR = "33333333-3333-4333-8333-333333333333"
TUN = "44444444-4444-4444-8444-444444444444"
ROUTES = "55555555-5555-4555-8555-555555555555"


def native(lease_id, mode, interface):
    state = {
        "uuid": lease_id, "uid": 1000, "mode": mode, "phase": "active",
        "interfaceName": interface, "policyGroupId": GROUP,
    }
    if mode == "warp":
        state["plan"] = {"egressOnly": True}
    return state


class NativePolicyGroupTest(unittest.TestCase):
    def setUp(self):
        self.warp = native(WARP, "warp", "ozero012345678")
        self.fptn = native(FPTN, "fptn-tun", "ozero-fptn")
        self.ur = native(UR, "urnetwork-tun", "ozero-urnet")
        self.states = {WARP: self.warp, FPTN: self.fptn, UR: self.ur}

    def journal(self, states, implementation=helper):
        return (
            mock.patch.object(implementation, "lease_files", return_value=list(states)),
            mock.patch.object(implementation, "read_state", side_effect=states.get),
        )

    def test_only_explicit_same_group_distinct_active_egress_can_be_added(self):
        read_files, read_state = self.journal({WARP: self.warp, FPTN: self.fptn})
        with read_files, read_state:
            helper.validate_native_policy_group_start(1000, "urnetwork-tun", GROUP)
            for uid, mode, group in [
                (1001, "urnetwork-tun", GROUP), (1000, "warp", GROUP),
                (1000, "urnetwork-tun", None), (1000, "urnetwork-tun", UR),
            ]:
                with self.subTest(uid=uid, mode=mode, group=group), self.assertRaises(helper.HelperError):
                    helper.validate_native_policy_group_start(uid, mode, group)
        for foreign in [
            dict(self.fptn, phase="stopping"),
            dict(self.warp, plan={"egressOnly": False}),
            dict(self.fptn, mode="routes"),
            dict(self.fptn, policyGroupId=None),
        ]:
            read_files, read_state = self.journal({foreign["uuid"]: foreign})
            with read_files, read_state, self.assertRaises(helper.HelperError):
                helper.validate_native_policy_group_start(1000, "urnetwork-tun", GROUP)

    def test_warp_egress_joins_explicit_group_before_classifier_and_routes(self):
        # At admission there is one active FPTN parent and no route lease.
        read_files, read_state = self.journal({FPTN: self.fptn})
        with read_files, read_state, mock.patch.object(helper, "native_parent_identity_current", return_value=True):
            helper.validate_native_policy_group_start(1000, "warp", GROUP)
            helper.ensure_no_route_lease()

        # Only after both distinct parents are active may the classifier bind
        # the exact complete group and reserve one Bridge table per parent.
        states = {FPTN: self.fptn, WARP: self.warp}
        read_files, read_state = self.journal(states)
        with read_files, read_state, mock.patch.object(helper, "native_parent_identity_current", return_value=True):
            parent_ids = [FPTN, WARP]
            self.assertEqual(parent_ids, helper.validate_singbox_parent_group(parent_ids, 1000))
            helper.validate_policy_group_route_plan(
                {"parentUuids": parent_ids}, {"bridgeRouteTables": [20300, 20301]},
            )
            with self.assertRaises(helper.HelperError):
                helper.validate_singbox_parent_group([FPTN], 1000)

    def test_parent_group_is_exact_and_rejects_missing_unrelated_and_different_group(self):
        read_files, read_state = self.journal(self.states)
        with read_files, read_state:
            self.assertEqual([UR, WARP, FPTN], helper.validate_singbox_parent_group([UR, WARP, FPTN], 1000))
            with self.assertRaises(helper.HelperError):
                helper.validate_singbox_parent_group([WARP, FPTN], 1000)
            with self.assertRaises(helper.HelperError):
                helper.validate_singbox_parent_lease(WARP, 1000)
        for bad in [
            dict(self.ur, uid=1001), dict(self.ur, phase="starting"),
            dict(self.ur, policyGroupId=UR), dict(self.ur, mode="fptn-tun"),
        ]:
            read_files, read_state = self.journal({**self.states, UR: bad})
            with read_files, read_state, self.assertRaises(helper.HelperError):
                helper.validate_singbox_parent_group([WARP, FPTN, UR], 1000)

    def test_group_accepts_only_exact_active_full_warp_child_and_route_guard(self):
        relay_id = "66666666-6666-4666-8666-666666666666"
        relay = {
            "uuid": relay_id, "uid": 1000, "mode": "tgwss-warp-egress", "phase": "active",
            "parentUuid": WARP, "interfaceName": self.warp["interfaceName"],
            "linkIndex": 42, "fullFallback": True,
        }
        parent_ids = [WARP, FPTN, UR]
        states = {**self.states, relay_id: relay}
        policy = {"mode": "singbox-tun", "parentUuids": parent_ids}
        read_files, read_state = self.journal(states)
        with read_files, read_state, mock.patch.object(helper, "tunnel_link_matches", return_value=True) as matches:
            self.assertEqual(parent_ids, helper.validate_singbox_parent_group(parent_ids, 1000))
            self.assertEqual(relay, helper.find_owned_full_warp_relay(policy, 1000))
            matches.assert_called_with(self.warp["interfaceName"], 42)
            matches.return_value = False
            with self.assertRaises(helper.HelperError):
                helper.validate_singbox_parent_group(parent_ids, 1000)
            self.assertIsNone(helper.find_owned_full_warp_relay(policy, 1000))
        for bad in [
            dict(relay, uid=1001), dict(relay, phase="stopping"), dict(relay, fullFallback=False),
            dict(relay, parentUuid=FPTN), dict(relay, interfaceName=self.fptn["interfaceName"]),
        ]:
            read_files, read_state = self.journal({**self.states, relay_id: bad})
            with read_files, read_state, mock.patch.object(helper, "tunnel_link_matches", return_value=True):
                with self.assertRaises(helper.HelperError):
                    helper.validate_singbox_parent_group(parent_ids, 1000)
                self.assertIsNone(helper.find_owned_full_warp_relay(policy, 1000))
        duplicate = dict(relay, uuid="77777777-7777-4777-8777-777777777777")
        read_files, read_state = self.journal({**states, duplicate["uuid"]: duplicate})
        with read_files, read_state, mock.patch.object(helper, "tunnel_link_matches", return_value=True):
            with self.assertRaises(helper.HelperError):
                helper.validate_singbox_parent_group(parent_ids, 1000)
            with self.assertRaisesRegex(helper.HelperError, "ambiguous"):
                helper.find_owned_full_warp_relay(policy, 1000)

    def test_group_request_and_journal_preserve_old_shape_and_reject_duplicates(self):
        for implementation in (helper, source_helper):
            request = {
                "version": implementation.PLAN_VERSION, "mode": "singbox-tun", "interfaceName": implementation.POLICY_TUN_INTERFACE,
                "addresses": implementation.POLICY_TUN_IPV4_ADDRESSES, "mtu": implementation.POLICY_TUN_MTU,
                "parentLeaseIds": [WARP, FPTN, UR],
            }
            self.assertEqual(request, implementation.validate_singbox_tun_request(request))
            for invalid in [
                dict(request, parentLeaseId=WARP),
                dict(request, parentLeaseIds=[]),
                dict(request, parentLeaseIds=[WARP, WARP]),
                dict(request, parentLeaseIds=[WARP, FPTN, UR, ROUTES]),
                dict(request, parentLeaseIds=["invalid"]),
            ]:
                with self.subTest(invalid=invalid), self.assertRaises(implementation.HelperError):
                    implementation.validate_singbox_tun_request(invalid)
            state = {
                "version": implementation.STATE_VERSION, "uuid": TUN, "uid": 1000, "mode": "singbox-tun",
                "phase": "active", "interfaceName": implementation.POLICY_TUN_INTERFACE,
                "addresses": implementation.POLICY_TUN_IPV4_ADDRESSES, "mtu": implementation.POLICY_TUN_MTU,
                "parentUuids": [WARP, FPTN, UR],
            }
            self.assertEqual(state, implementation.validate_singbox_tun_state(state, TUN))
            legacy = {key: value for key, value in state.items() if key != "parentUuids"}
            legacy["parentUuid"] = WARP
            self.assertEqual(legacy, implementation.validate_singbox_tun_state(legacy, TUN))
            self.assertEqual([WARP], implementation.policy_parent_ids(legacy))
            for parents in [[WARP, WARP], [WARP, TUN], []]:
                with self.assertRaises(implementation.HelperError):
                    implementation.validate_singbox_tun_state(dict(state, parentUuids=parents), TUN)

    def test_grouped_routes_require_complete_policy_table_reservation(self):
        for state in self.states.values():
            with self.assertRaises(helper.HelperError):
                helper.validate_policy_group_route_plan(state, {"bridgeRouteTables": []})
        with self.assertRaises(helper.HelperError):
            helper.validate_policy_group_route_plan({"parentUuid": WARP}, {"bridgeRouteTables": [20300, 20301]})
        policy = {"parentUuids": [WARP, FPTN, UR]}
        helper.validate_policy_group_route_plan(policy, {"bridgeRouteTables": [20300, 20301, 20302]})
        for wrong in [[], [20300], [20300, 20302, 20301]]:
            with self.assertRaises(helper.HelperError):
                helper.validate_policy_group_route_plan(policy, {"bridgeRouteTables": wrong})

    def test_each_parent_stays_owned_until_policy_device_stops(self):
        linked = {"mode": "singbox-tun", "uid": 1000, "parentUuids": [WARP, FPTN, UR]}
        states = {**self.states, TUN: linked}
        for parent_id in [WARP, FPTN, UR]:
            read_files, read_state = self.journal(states)
            with read_files, read_state, self.assertRaisesRegex(helper.HelperError, "policy TUN"):
                helper.stop_lease(parent_id, 1000)

    def test_only_reserved_contiguous_unique_bridge_interfaces_and_tables_pass(self):
        for implementation in (helper, source_helper):
            config = bridge_config()
            base = config["outbounds"][0]
            config["outbounds"].insert(1, dict(base, tag="fptn", interface="ozero-fptn",
                                               iproute2_table_index=20301, iproute2_rule_index=18002))
            config["outbounds"].insert(2, dict(base, tag="urnet", interface="ozero-urnet",
                                               iproute2_table_index=20302, iproute2_rule_index=18004))
            validated = implementation.validate_singbox_run_request(run_request(config))
            self.assertEqual([base["interface"], "ozero-fptn", "ozero-urnet"], validated["bridgeInterface"])
            for key, invalid in [
                ("iproute2_table_index", 20300), ("iproute2_table_index", 20302),
                ("iproute2_rule_index", 18000), ("interface", base["interface"]),
            ]:
                altered = copy.deepcopy(config)
                altered["outbounds"][1][key] = invalid
                with self.subTest(key=key, invalid=invalid), self.assertRaises(implementation.HelperError):
                    implementation.validate_singbox_run_request(run_request(altered))

    def test_grouped_run_needs_all_active_named_interfaces_and_reserved_route_lease(self):
        for implementation in (helper, source_helper):
            tun = {"mode": "singbox-tun", "uid": 1000, "uuid": TUN, "phase": "active",
                   "parentUuids": [WARP, FPTN, UR]}
            routes = {"mode": "routes", "uid": 1000, "uuid": ROUTES, "phase": "active", "tunnelUuid": TUN,
                      "plan": {"bridgeRouteTables": [20300, 20301, 20302]}}
            states = {**self.states, TUN: tun, ROUTES: routes}
            interfaces = [self.warp["interfaceName"], self.fptn["interfaceName"], self.ur["interfaceName"]]
            read_files, read_state = self.journal(states, implementation=implementation)
            with read_files, read_state, mock.patch.object(implementation, "find_active_singbox_tun_lease", return_value=tun), \
                    mock.patch.object(implementation, "active_interface", return_value=True) as active:
                self.assertIs(tun, implementation.validate_singbox_run_leases(1000, interfaces))
                active.side_effect = lambda name: name != self.fptn["interfaceName"]
                with self.assertRaisesRegex(implementation.HelperError, "no longer"):
                    implementation.validate_singbox_run_leases(1000, interfaces)
                active.side_effect = None
                for invalid in [interfaces[:2], interfaces[:2] + [interfaces[0]], None, "ozero-fptn"]:
                    with self.assertRaises(implementation.HelperError):
                        implementation.validate_singbox_run_leases(1000, invalid)
            for changed in [
                {**states, ROUTES: dict(routes, phase="starting")},
                {**states, ROUTES: dict(routes, plan={"bridgeRouteTables": [20300]})},
                {**states, UR: dict(self.ur, phase="stopping")},
            ]:
                read_files, read_state = self.journal(changed, implementation=implementation)
                with read_files, read_state, mock.patch.object(implementation, "find_active_singbox_tun_lease", return_value=tun), \
                        mock.patch.object(implementation, "active_interface", return_value=True):
                    with self.assertRaises(implementation.HelperError):
                        implementation.validate_singbox_run_leases(1000, interfaces)

    def test_grouped_start_and_recovery_verify_owned_parent_identities_and_addresses(self):
        for implementation in (helper, source_helper):
            tun = {"mode": "singbox-tun", "uid": 1000, "uuid": TUN, "phase": "active",
                   "parentUuids": [WARP, FPTN, UR], "addresses": implementation.POLICY_TUN_ADDRESSES}
            routes = {"mode": "routes", "uid": 1000, "uuid": ROUTES, "phase": "active", "tunnelUuid": TUN,
                      "plan": {"bridgeRouteTables": [20300, 20301, 20302]}}
            native_states = {
                WARP: dict(self.warp, linkIndex=40),
                FPTN: dict(self.fptn, linkIndex=41, nativeIdentityRequired=True),
                UR: dict(self.ur, linkIndex=42, nativeIdentityRequired=True),
            }
            states = {**native_states, TUN: tun, ROUTES: routes}
            interfaces = [native_states[key]["interfaceName"] for key in (WARP, FPTN, UR)]
            kernel = dict(zip(interfaces, (40, 41, 42)))
            read_files, read_state = self.journal(states, implementation=implementation)
            with read_files, read_state, \
                    mock.patch.object(implementation, "find_active_singbox_tun_lease", return_value=tun), \
                    mock.patch.object(implementation, "active_interface", return_value=True), \
                    mock.patch.object(implementation, "ensure_singbox_tun_interface") as ensure, \
                    mock.patch.object(implementation, "tunnel_link_matches",
                                      side_effect=lambda name, index: kernel.get(name) == index):
                with self.assertRaisesRegex(implementation.HelperError, "addresses do not match"):
                    implementation.validate_singbox_run_leases(1000, interfaces, implementation.POLICY_TUN_IPV4_ADDRESSES)
                ensure.assert_not_called()
                self.assertIs(tun, implementation.validate_singbox_run_leases(1000, interfaces, tun["addresses"]))
                ensure.assert_called_once_with(tun, tun)
                ensure.reset_mock()
                self.assertIs(tun, implementation.validate_singbox_run_leases(
                    1000, interfaces, tun["addresses"], allow_missing_addresses=True))
                ensure.assert_called_once_with(tun, tun, allow_missing_addresses=True)
                for name in interfaces:
                    original = kernel[name]
                    kernel[name] = 99
                    with self.assertRaisesRegex(implementation.HelperError, "no longer"):
                        implementation.validate_singbox_run_leases(1000, interfaces, tun["addresses"])
                    kernel[name] = original
            for altered in (
                {key: value for key, value in states.items() if key != UR},
                {**states, FPTN: dict(native_states[FPTN], uid=1001)},
                {**states, FPTN: dict(native_states[FPTN], policyGroupId=UR)},
                {**states, WARP: dict(native_states[WARP], plan={"egressOnly": False})},
                {**states, FPTN: dict(native_states[FPTN], interfaceName="ozero-other")},
                {**states, "second-route": dict(routes, uuid="second-route")},
            ):
                read_files, read_state = self.journal(altered, implementation=implementation)
                with read_files, read_state, \
                        mock.patch.object(implementation, "find_active_singbox_tun_lease", return_value=tun), \
                        mock.patch.object(implementation, "active_interface", return_value=True), \
                        mock.patch.object(implementation, "tunnel_link_matches",
                                          side_effect=lambda name, index: kernel.get(name) == index), \
                        self.assertRaises(implementation.HelperError):
                    implementation.validate_singbox_run_leases(1000, interfaces)
            legacy = dict(tun, parentUuid=WARP)
            legacy.pop("parentUuids")
            with mock.patch.object(implementation, "find_active_singbox_tun_lease", return_value=legacy), \
                    self.assertRaisesRegex(implementation.HelperError, "grouped policy lease"):
                implementation.validate_singbox_run_leases(1000, interfaces)

    def test_cleanup_is_scoped_to_the_reserved_second_and_third_route_tables(self):
        for table in (20301, 20302):
            with mock.patch.object(helper, "bridge_route_table_routes", return_value=[]) as routes, \
                    mock.patch.object(helper, "bridge_route_table_rules", return_value=[]) as rules:
                helper.cleanup_bridge_route_table(table)
                self.assertTrue(all(call.args[0] == table for call in routes.call_args_list + rules.call_args_list))
        for invalid in (20299, 20303):
            with self.assertRaises(helper.HelperError):
                helper.cleanup_bridge_route_table(invalid)


if __name__ == "__main__":
    unittest.main()
