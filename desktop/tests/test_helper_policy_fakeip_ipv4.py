import copy
import unittest
from unittest import mock

from desktop.tests.test_helper_policy_fakeip_ipv6 import LEASE, helper, journal, policy_request
from desktop.tests.helper_source_module import pin_systemd_resolved_dns_backend, pin_tunnel_link_index


class PolicyFakeIpV4Test(unittest.TestCase):
    def setUp(self):
        pin_systemd_resolved_dns_backend(self, helper)
        pin_tunnel_link_index(self, helper)

    def test_explicit_synthetic_host_cannot_precede_policy_tunnel_even_when_lan_bypass_is_off(self):
        for dual in (False, True):
            for lan in (False, True):
                plan = policy_request(dual)
                if not lan:
                    del plan["policyFakeIpV6"]
                    plan.update(bypassLan=False, tunnelRoutes=["0.0.0.0/0"] + (["::/0"] if dual else []))
                adjacent = ["198.17.255.255/32", "198.20.0.0/32"]
                valid = helper.validate_session_start_payload(dict(plan, bypassRoutes=adjacent), 1000)
                self.assertEqual(adjacent, valid["bypassRoutes"])
                for route in ("198.18.0.0/32", "198.18.0.42/32", "198.19.255.255/32"):
                    with self.subTest(dual=dual, lan=lan, route=route), self.assertRaisesRegex(helper.HelperError, "FakeIP"):
                        helper.validate_session_start_payload(dict(plan, bypassRoutes=adjacent + [route]), 1000)

    def test_cleanup_replays_owned_ipv4_host_only_for_both_old_journal_formats(self):
        route = "198.18.0.42/32"
        for marked in (False, True):
            plan = helper.validate_routes_request(policy_request(True))
            if not marked:
                del plan["policyFakeIpV6"]
            plan["bypassRoutes"] = [route]
            legacy = journal(plan, helper.planned_route_operations(plan))
            restored = helper.validate_state(copy.deepcopy(legacy), LEASE)
            self.assertEqual(legacy, restored)
            indexed = dict(legacy, linkIndex=42)
            self.assertEqual(indexed, helper.validate_state(indexed, LEASE))
            for invalid in (False, 0, -1, "42", 2147483648):
                with self.subTest(invalid=invalid), self.assertRaises(helper.HelperError):
                    helper.validate_state(dict(legacy, linkIndex=invalid), LEASE)
            altered = copy.deepcopy(legacy)
            altered["plan"]["bypassRoutes"] = ["198.18.0.43/32"]
            with self.assertRaises(helper.HelperError):
                helper.validate_state(altered, LEASE)
            with mock.patch.object(helper, "run_ip") as ip, mock.patch.object(helper, "write_state"), \
                    mock.patch.object(helper, "remove_state") as remove, \
                    mock.patch.object(helper.os.path, "exists", return_value=True), \
                    mock.patch.object(helper, "run_resolvectl") as resolver:
                restored["linkIndex"] = 42
                helper.rollback_routes(restored)
                resolver.assert_called_once_with(["revert", "42"])
                remove.assert_called_once_with(LEASE)
                targets = [call.args[0] for call in ip.call_args_list if route in call.args[0]]
                self.assertEqual([["-4", "rule", "del", "to", route, "lookup", "main",
                                   "priority", str(helper.BYPASS_PRIORITY)]], targets)
                self.assertEqual([], restored["applied"])

    def test_unrelated_route_plans_keep_their_own_address_space(self):
        request = policy_request(False)
        del request["policyFakeIpV6"]
        request.update(interfaceName="ozero-fptn", bypassRoutes=["198.18.0.42/32"])
        self.assertEqual(request["bypassRoutes"], helper.validate_routes_request(request)["bypassRoutes"])
