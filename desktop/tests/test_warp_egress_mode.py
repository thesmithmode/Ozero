import importlib.machinery
import importlib.util
import contextlib
from pathlib import Path
import threading
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_warp_egress", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class WarpEgressModeTest(unittest.TestCase):
    def test_warp_request_rejects_invalid_schema_dns_and_profile_values(self):
        valid = warp_egress_request(addresses=["10.64.0.2/32"], allowed_ips="0.0.0.0/0")
        invalid_requests = (
            {**valid, "unexpected": True},
            {**valid, "dnsServers": [" 1.1.1.1"]},
            {**valid, "dnsServers": ["not-an-ip"]},
            {**valid, "dnsServers": ["0.0.0.0"]},
            {**valid, "dnsServers": ["224.0.0.1"]},
            {**valid, "dnsServers": ["1.1.1.1", "1.1.1.1"]},
            {**valid, "profile": ""},
        )
        for request in invalid_requests:
            with self.subTest(request=request), self.assertRaises(helper.HelperError):
                helper.validate_warp_request(request)

    def test_vpn_handover_consent_defaults_to_false_and_is_strictly_boolean(self):
        request = warp_egress_request(
            addresses=["10.64.0.2/32"],
            allowed_ips="0.0.0.0/0",
        )

        self.assertFalse(helper.validate_warp_request(request)["consentHandover"])
        request["consentHandover"] = True
        self.assertTrue(helper.validate_warp_request(request)["consentHandover"])
        request["consentHandover"] = 1
        with self.assertRaisesRegex(helper.HelperError, "runtime identity is unsupported"):
            helper.validate_warp_request(request)

    def test_warp_egress_accepts_ipv4_only_profile_and_interface_address(self):
        request = warp_egress_request(
            addresses=["10.64.0.2/32"],
            allowed_ips="0.0.0.0/0",
        )

        validated = helper.validate_warp_request(request)

        self.assertTrue(validated["egressOnly"])
        self.assertEqual(["10.64.0.2/32"], validated["plan"]["addresses"])
        self.assertEqual([], validated["plan"]["tunnelRoutes"])
        self.assertIn("AllowedIPs = 0.0.0.0/0", validated["profile"])
        self.assertNotIn("::/0", validated["profile"])

    def test_warp_egress_accepts_ipv4_split_default_routes_without_ipv6(self):
        request = warp_egress_request(
            addresses=["10.64.0.2/32"],
            allowed_ips="0.0.0.0/1, 128.0.0.0/1",
        )

        validated = helper.validate_warp_request(request)

        self.assertTrue(validated["egressOnly"])
        self.assertEqual([], validated["plan"]["tunnelRoutes"])

    def test_warp_egress_accepts_ipv6_only_profile(self):
        request = warp_egress_request(
            addresses=["fd00::2/128"],
            allowed_ips="::/0",
        )

        validated = helper.validate_warp_request(request)

        self.assertTrue(validated["egressOnly"])
        self.assertEqual(["fd00::2/128"], validated["plan"]["addresses"])

    def test_warp_egress_rejects_profile_without_a_complete_address_family_route(self):
        request = warp_egress_request(
            addresses=["10.64.0.2/32"],
            allowed_ips="10.0.0.0/8",
        )

        with self.assertRaisesRegex(helper.HelperError, "full IPv4 or IPv6 peer routes"):
            helper.validate_warp_request(request)

    def test_session_start_uses_broker_validated_warp_request_without_revalidating(self):
        request = warp_egress_request(
            addresses=["10.64.0.2/32"],
            allowed_ips="0.0.0.0/0",
        )
        validated = helper.validate_session_start_payload(request, 1000)
        started = []

        with (
            mock.patch.object(helper, "validate_installation"),
            mock.patch.object(helper, "validate_warp_runtime"),
            mock.patch.object(helper, "lease_lock", return_value=contextlib.nullcontext()),
            mock.patch.object(
                helper,
                "start_warp_lease",
                side_effect=lambda *args: started.append(args[3]) or (object(), None),
            ),
            mock.patch.object(helper, "monitor_managed_process", return_value=None),
            mock.patch.object(helper, "stop_owned_lease"),
        ):
            lease = helper.start_session_lease(
                "lease-a", 1000, 1000, validated, threading.Event(), lambda _exit_code: None,
            )

        self.assertEqual({"ready": "READY"}, lease.result)
        self.assertEqual([validated], started)

    def test_warp_identity_check_waits_until_setpriv_execs_amneziawg(self):
        process = mock.Mock(pid=4242)
        process.poll.return_value = None
        checks = iter((False, False, True))

        with (
            mock.patch.object(helper, "verify_warp_process_privileges", side_effect=lambda *_: next(checks)),
            mock.patch.object(helper.time, "sleep"),
        ):
            self.assertTrue(helper.wait_for_warp_process_privileges(process, 7, 1000, 1000))

    def test_warp_identity_check_stops_when_process_exits_or_start_is_cancelled(self):
        exited = mock.Mock(pid=4242)
        exited.poll.return_value = 1
        running = mock.Mock(pid=4243)
        running.poll.return_value = None
        cancelled = threading.Event()
        cancelled.set()

        with mock.patch.object(helper, "verify_warp_process_privileges", return_value=False):
            self.assertFalse(helper.wait_for_warp_process_privileges(exited, 7, 1000, 1000))
            self.assertFalse(helper.wait_for_warp_process_privileges(running, 7, 1000, 1000, cancelled))

    def test_warp_identity_check_gives_up_after_startup_timeout(self):
        running = mock.Mock(pid=4243)
        running.poll.return_value = None
        clock = iter((0.0, 0.0, helper.AWG_STARTUP_TIMEOUT_SECONDS + 1))

        with (
            mock.patch.object(helper, "verify_warp_process_privileges", return_value=False),
            mock.patch.object(helper.time, "monotonic", side_effect=lambda: next(clock)),
            mock.patch.object(helper.time, "sleep"),
        ):
            self.assertFalse(helper.wait_for_warp_process_privileges(running, 7, 1000, 1000))

    def test_egress_plan_does_not_install_policy_routes_or_endpoint_bypasses(self):
        plan = helper.validate_routes_request({
            "version": 1,
            "mode": "routes",
            "interfaceName": "ozero123456789",
            "addresses": [],
            "mtu": 1280,
            "fwmark": helper.FWMARK,
            "tunnelRoutes": [],
            "bypassRoutes": ["198.51.100.8/32"],
            "egressOnly": True,
        }, allow_egress_only=True)

        self.assertEqual(helper.planned_route_operations(plan), [])

    def test_egress_plan_rejects_system_routes_and_dns_ownership(self):
        request = {
            "version": 1,
            "mode": "routes",
            "interfaceName": "ozero123456789",
            "addresses": [],
            "mtu": 1280,
            "fwmark": helper.FWMARK,
            "tunnelRoutes": ["0.0.0.0/1"],
            "bypassRoutes": ["198.51.100.8/32"],
            "egressOnly": True,
        }

        with self.assertRaisesRegex(helper.HelperError, "cannot own tunnel routes"):
            helper.validate_routes_request(request, allow_egress_only=True)

    def test_generic_route_lease_rejects_egress_only_mode(self):
        request = {
            "version": 1,
            "mode": "routes",
            "interfaceName": "ozero123456789",
            "addresses": [],
            "mtu": 1280,
            "fwmark": helper.FWMARK,
            "tunnelRoutes": [],
            "bypassRoutes": ["198.51.100.8/32"],
            "egressOnly": True,
        }

        with self.assertRaisesRegex(helper.HelperError, "Egress-only route plans are not allowed"):
            helper.validate_routes_request(request)


def warp_egress_request(addresses, allowed_ips, consent_handover=False):
    profile = "\n".join((
        "[Interface]",
        "PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=",
        "Address = " + ", ".join(addresses),
        "DNS = 1.1.1.1",
        "MTU = 1280",
        "",
        "[Peer]",
        "PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=",
        "AllowedIPs = " + allowed_ips,
        "Endpoint = 198.51.100.8:2408",
    ))
    return {
        "version": 1,
        "mode": "warp",
        "runtimeCommit": helper.AWG_GO_COMMIT,
        "interfaceName": "ozero123456789",
        "addresses": addresses,
        "mtu": 1280,
        "fwmark": helper.FWMARK,
        "tunnelRoutes": [],
        "bypassRoutes": ["198.51.100.8/32"],
        "dnsServers": ["1.1.1.1"],
        "profile": profile,
        "egressOnly": True,
        "consentHandover": consent_handover,
    }

if __name__ == "__main__":
    unittest.main()
