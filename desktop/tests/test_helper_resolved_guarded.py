"""Fail-closed guarded resolved DNS: exact service identity, journal, recovery and Stop."""
import contextlib
import copy
import subprocess
import unittest
from unittest import mock

from desktop.tests.test_helper_resolved_root_exclusivity import helper, status_result
from desktop.tests.test_helper_remaining_lease_coverage import plan as external_plan


LEASE = "01234567-89ab-cdef-0123-456789abcdef"
UID = 992
FP = "a" * 64
SERVER = ["1.1.1.1", "2606:4700:4700::1111"]


def state(fingerprint=None):
    guard = {"uid": UID}
    if fingerprint is not None:
        guard["fingerprint"] = fingerprint
    return {"uuid": LEASE, "dnsBackend": "resolved-guarded", "dnsResolvedGuard": guard,
            "linkIndex": 42, "plan": {"interfaceName": "ozero0", "dnsServers": SERVER}}


def present_snapshot(fingerprint=FP, owner=True, present=True):
    def inspect(_uuid, fingerprints, exists):
        exists.append(present)
        if owner and present:
            fingerprints.append(fingerprint)
            return 17
        return None
    return inspect


class ResolvedGuardedTests(unittest.TestCase):
    def test_verified_known_link_requires_exact_positive_nonvpn_evidence(self):
        row = {"ifname": "eth0", "ifindex": 7, "link_type": "ether", "linkinfo": {"info_kind": "veth"}}
        with mock.patch.object(helper, "query_ip_json", return_value=[row]), mock.patch.object(helper.os.path, "exists", return_value=False):
            self.assertTrue(helper.verified_resolved_non_vpn_link("eth0"))
            self.assertFalse(helper.verified_resolved_non_vpn_link("bad/name"))
        for bad in ([], None, [{}], [dict(row, ifname="eth1")], [dict(row, linkinfo=None)],
                    [dict(row, linkinfo={"info_kind": "tun"})], [dict(row, link_type="none")]):
            with self.subTest(bad=bad), mock.patch.object(helper, "query_ip_json", return_value=bad):
                self.assertFalse(helper.verified_resolved_non_vpn_link("eth0"))
        with mock.patch.object(helper, "query_ip_json", return_value=[row]), mock.patch.object(helper.os.path, "exists", return_value=True):
            self.assertFalse(helper.verified_resolved_non_vpn_link("eth0"))

    def test_only_global_and_proven_nonvpn_roots_may_be_guarded(self):
        status = {"Global": {"Domains": ["~."]}, "Interfaces": [{"Name": "eth0", "Domains": ["~."]}]}
        with mock.patch.object(helper, "resolved_status", return_value=status_result(status)), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=None), \
                mock.patch.object(helper, "verified_resolved_non_vpn_link", return_value=True) as verified:
            with self.assertRaises(helper.ResolvedNonExclusiveRoot):
                helper.validate_resolved_dns_root_exclusive("ozero0")
            helper.validate_resolved_dns_guardable_root("ozero0")
            verified.assert_called_once_with("eth0")
        with mock.patch.object(helper, "resolved_status", return_value=status_result(status)), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=None), \
                mock.patch.object(helper, "verified_resolved_non_vpn_link", return_value=False):
            with self.assertRaisesRegex(helper.ResolverInspectionError, "unverified"):
                helper.validate_resolved_dns_guardable_root("ozero0")
        with mock.patch.object(helper, "resolved_status", return_value=status_result(status)), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=("DNS", "tun9", None)):
            with self.assertRaisesRegex(helper.ResolverInspectionError, "Another VPN"):
                helper.validate_resolved_dns_guardable_root("ozero0")

    def test_static_resolver_uid_must_be_unique_and_nonroot(self):
        lines = ["root:x:0:0:root:/root:/bin/sh", "systemd-resolve:x:992:992::/:/usr/sbin/nologin"]
        with mock.patch.object(helper, "validate_installed_file") as trusted, \
                mock.patch.object(helper, "read_resolver_config", return_value=lines):
            self.assertEqual(UID, helper.resolved_static_uid())
            trusted.assert_called_once_with("/etc/passwd")
        for bad in ([], ["systemd-resolve:x:0:0::/:/bin/sh"], lines + ["other:x:992:1::/:/bin/sh"],
                    lines + [lines[-1]], ["systemd-resolve:x:4294967295:1::/:/bin/sh"]):
            with self.subTest(bad=bad), mock.patch.object(helper, "validate_installed_file"), \
                    mock.patch.object(helper, "read_resolver_config", return_value=bad):
                with self.assertRaises(helper.ResolverInspectionError):
                    helper.resolved_static_uid()

    def test_bus_inspection_is_exact_bounded_and_read_only(self):
        result = subprocess.CompletedProcess([], 0, b"u 1234\n", b"")
        with mock.patch.object(helper, "validate_installed_executable") as validate, \
                mock.patch.object(helper.subprocess, "run", return_value=result) as run:
            self.assertEqual(1234, helper.resolved_bus_identity("GetConnectionUnixProcessID"))
            validate.assert_called_once_with(helper.BUSCTL_PATH)
            self.assertEqual(["s", "org.freedesktop.resolve1"], run.call_args.args[0][-2:])
            with self.assertRaises(helper.ResolverInspectionError):
                helper.resolved_bus_identity("RestartUnit")
            self.assertEqual(1, run.call_count)
        for bad in (subprocess.CompletedProcess([], 1, b"u 1234\n", b""),
                    subprocess.CompletedProcess([], 0, b"u 4294967295\n", b""),
                    subprocess.CompletedProcess([], 0, b"i 1234\n", b"")):
            with self.subTest(bad=bad), mock.patch.object(helper, "validate_installed_executable"), \
                    mock.patch.object(helper.subprocess, "run", return_value=bad):
                with self.assertRaises(helper.ResolverInspectionError):
                    helper.resolved_bus_identity("GetConnectionUnixUser")
        with mock.patch.object(helper, "validate_installed_executable"), \
                mock.patch.object(helper.subprocess, "run", side_effect=subprocess.TimeoutExpired("busctl", 5)):
            with self.assertRaises(helper.ResolverInspectionError):
                helper.resolved_bus_identity("GetConnectionUnixUser")

    def test_actual_bus_owner_must_match_static_uid_executable_and_stable_pid(self):
        exe = "/usr/lib/systemd/systemd-resolved"
        status = ["Name:\tsystemd-resolve", "Uid:\t992\t992\t992\t992"]
        with mock.patch.object(helper, "resolved_static_uid", return_value=UID), \
                mock.patch.object(helper, "resolved_bus_identity", side_effect=[1234, UID, 1234]), \
                mock.patch.object(helper.os, "readlink", return_value=exe), \
                mock.patch.object(helper.os.path, "isfile", return_value=True), \
                mock.patch.object(helper.os.path, "realpath", return_value=exe), \
                mock.patch.object(helper, "validate_installed_executable") as validate, \
                mock.patch.object(helper, "read_resolver_config", return_value=status):
            self.assertEqual(UID, helper.verified_resolved_service_uid())
            validate.assert_called_once_with(exe)
        for identities, actual_exe, actual_status in (
            ([1], exe, status), ([1234, UID + 1], exe, status),
            ([1234, UID], "/tmp/not-real", status),
            ([1234, UID], exe, ["Uid: 992 992 0 992"]),
            ([1234, UID, 1235], exe, status),
        ):
            with self.subTest(identities=identities, actual_exe=actual_exe), \
                    mock.patch.object(helper, "resolved_static_uid", return_value=UID), \
                    mock.patch.object(helper, "resolved_bus_identity", side_effect=identities), \
                    mock.patch.object(helper.os, "readlink", return_value=actual_exe), \
                    mock.patch.object(helper.os.path, "isfile", return_value=True), \
                    mock.patch.object(helper.os.path, "realpath", return_value=exe), \
                    mock.patch.object(helper, "validate_installed_executable"), \
                    mock.patch.object(helper, "read_resolver_config", return_value=actual_status):
                with self.assertRaises(helper.ResolverInspectionError):
                    helper.verified_resolved_service_uid()

    def test_precise_uid_rules_do_not_allow_loopback_forwarder_or_physical_dns(self):
        rules = helper.resolved_dns_guard_ruleset(UID, "ozero0", SERVER, True)
        self.assertIn("meta skuid 992 jump resolver_egress", rules)
        self.assertIn("ip daddr 127.0.0.0/8 meta l4proto { tcp, udp } th sport 53 return", rules)
        self.assertIn("ip6 daddr ::1 meta l4proto { tcp, udp } th sport 53 return", rules)
        self.assertIn('meta oifname "ozero0" ip daddr { 1.1.1.1 } meta l4proto { tcp, udp } th dport 53 return', rules)
        self.assertIn('meta oifname "ozero0" ip6 daddr { 2606:4700:4700::1111 } meta l4proto { tcp, udp } th dport 53 return', rules)
        self.assertTrue(rules.endswith("    drop\n  }\n}\n"))
        self.assertNotIn("meta mark", rules)
        self.assertNotIn("counter", rules)
        self.assertNotIn("2606:", helper.resolved_dns_guard_ruleset(UID, "ozero0", SERVER, False))
        for uid, link, servers, v6 in ((0, "ozero0", SERVER, True), (True, "ozero0", SERVER, True),
                                        (UID, "eth0", SERVER, True), (UID, "ozero0", SERVER[1:], False)):
            with self.subTest(uid=uid, link=link, v6=v6), self.assertRaises(helper.DnsRedirectError):
                helper.resolved_dns_guard_ruleset(uid, link, servers, v6)

    def test_guard_journal_written_before_any_dns_configuration(self):
        value = {"uuid": LEASE, "dnsBackend": "resolved", "linkIndex": 42}
        order = []
        with mock.patch.object(helper, "warp_dns_backend", return_value="resolved"), \
                mock.patch.object(helper, "validate_resolved_dns_guardable_root"), \
                mock.patch.object(helper.os.path, "lexists", return_value=True), \
                mock.patch.object(helper, "validate_installed_executable"), \
                mock.patch.object(helper, "verified_resolved_service_uid", return_value=UID), \
                mock.patch.object(helper, "write_state", side_effect=lambda s: order.append(("journal", copy.deepcopy(s)))), \
                mock.patch.object(helper, "tunnel_link_matches", return_value=True), \
                mock.patch.object(helper, "interface_has_ipv6", return_value=True), \
                mock.patch.object(helper, "apply_owned_dns_table", side_effect=lambda *a: order.append(("kernel", a)) or FP), \
                mock.patch.object(helper, "run_resolvectl", side_effect=lambda a: order.append(("resolved", a))), \
                mock.patch.object(helper, "verify_system_dns"), \
                mock.patch.object(helper, "require_resolved_guard_snapshot"), \
                mock.patch.object(helper, "require_resolved_link_settings") as settings:
            helper.start_guarded_resolved_dns(value, "ozero0", SERVER)
        self.assertEqual(["journal", "kernel", "journal", "resolved", "resolved", "resolved", "resolved"],
                         [entry[0] for entry in order])
        self.assertEqual({"uid": UID}, order[0][1]["dnsResolvedGuard"])
        self.assertEqual({"uid": UID, "fingerprint": FP}, order[2][1]["dnsResolvedGuard"])
        self.assertEqual([["dns", "42", *SERVER], ["domain", "42", "~."],
                          ["dnsovertls", "42", "no"], ["default-route", "42", "yes"]],
                         [entry[1] for entry in order[3:]])
        settings.assert_called_once_with(value, "ozero0", SERVER, guarded=True)

    def test_changed_backend_uid_or_link_refuses_guard_installation(self):
        with mock.patch.object(helper, "warp_dns_backend", return_value="nftables"):
            with self.assertRaises(helper.ResolverInspectionError):
                helper.start_guarded_resolved_dns({"dnsBackend": "resolved"}, "ozero0", SERVER)
        with mock.patch.object(helper, "warp_dns_backend", return_value="resolved"), \
                mock.patch.object(helper, "validate_resolved_dns_guardable_root"), \
                mock.patch.object(helper.os.path, "lexists", return_value=False):
            with self.assertRaises(helper.MissingHelperDependency):
                helper.start_guarded_resolved_dns({"dnsBackend": "resolved"}, "ozero0", SERVER)
        original = {"dnsBackend": "resolved"}
        with mock.patch.object(helper, "warp_dns_backend", return_value="resolved"), \
                mock.patch.object(helper, "validate_resolved_dns_guardable_root"), \
                mock.patch.object(helper.os.path, "lexists", return_value=True), \
                mock.patch.object(helper, "validate_installed_executable"), \
                mock.patch.object(helper, "verified_resolved_service_uid",
                                  side_effect=helper.ResolverInspectionError("unknown owner")), \
                mock.patch.object(helper, "write_state") as write:
            with self.assertRaises(helper.ResolverInspectionError):
                helper.start_guarded_resolved_dns(original, "ozero0", SERVER)
            self.assertEqual({"dnsBackend": "resolved"}, original)
            write.assert_not_called()
        for uid, match in ((UID + 1, True), (UID, False)):
            with mock.patch.object(helper, "verified_resolved_service_uid", return_value=uid), \
                    mock.patch.object(helper, "validate_resolved_dns_guardable_root"), \
                    mock.patch.object(helper, "tunnel_link_matches", return_value=match), \
                    mock.patch.object(helper, "apply_owned_dns_table") as apply:
                with self.assertRaises(helper.HelperError):
                    helper.apply_guarded_resolved_dns(state(), "ozero0", SERVER)
                apply.assert_not_called()

    def test_missing_link_identity_never_removes_guard_or_accepts_recovery(self):
        for index in (None, True, 0, 2147483648):
            value = state(FP)
            if index is None:
                value.pop("linkIndex")
            else:
                value["linkIndex"] = index
            with self.subTest(index=index), mock.patch.object(helper, "nft_dns_redirect_handle") as inspect, \
                    mock.patch.object(helper, "run_resolvectl") as revert, \
                    mock.patch.object(helper, "remove_nft_dns_redirect") as remove:
                with self.assertRaisesRegex(helper.DnsRedirectError, "link identity"):
                    helper.require_resolved_guard_snapshot(value)
                with self.assertRaisesRegex(helper.DnsRedirectError, "link identity"):
                    helper.revert_guarded_resolved_dns(value, "ozero0")
                inspect.assert_not_called()
                revert.assert_not_called()
                remove.assert_not_called()

    def test_stop_never_deletes_changed_or_unfingerprinted_table(self):
        for value, snapshot in ((state(), present_snapshot()),
                                (state(FP), present_snapshot("b" * 64)),
                                (state(FP), present_snapshot(owner=False))):
            with mock.patch.object(helper, "nft_dns_redirect_handle", side_effect=snapshot), \
                    mock.patch.object(helper, "run_resolvectl") as revert, \
                    mock.patch.object(helper, "remove_nft_dns_redirect") as remove:
                with self.assertRaises(helper.DnsRedirectError):
                    helper.revert_guarded_resolved_dns(value, "ozero0")
                revert.assert_not_called()
                remove.assert_not_called()
        with mock.patch.object(helper, "nft_dns_redirect_handle", side_effect=present_snapshot(present=False)), \
                mock.patch.object(helper, "tunnel_link_matches", return_value=True), \
                mock.patch.object(helper, "run_resolvectl") as revert, \
                mock.patch.object(helper, "remove_nft_dns_redirect") as remove:
            helper.revert_guarded_resolved_dns(state(FP), "ozero0")
            revert.assert_called_once_with(["revert", "42"])
            remove.assert_not_called()

    def test_stop_reverts_exact_link_before_removing_owned_guard_and_retries_failure(self):
        order = []
        with mock.patch.object(helper, "nft_dns_redirect_handle", side_effect=present_snapshot()), \
                mock.patch.object(helper, "tunnel_link_matches", return_value=True), \
                mock.patch.object(helper, "run_resolvectl", side_effect=lambda a: order.append(a)), \
                mock.patch.object(helper, "remove_nft_dns_redirect", side_effect=lambda *a: order.append(a)):
            helper.revert_guarded_resolved_dns(state(FP), "ozero0")
        self.assertEqual([["revert", "42"], (LEASE, FP)], order)
        with mock.patch.object(helper, "nft_dns_redirect_handle", side_effect=present_snapshot()), \
                mock.patch.object(helper, "tunnel_link_matches", return_value=False), \
                mock.patch.object(helper, "query_ip_json", return_value=[{"ifindex": 43}]), \
                mock.patch.object(helper, "run_resolvectl") as revert, \
                mock.patch.object(helper, "remove_nft_dns_redirect") as remove:
            helper.revert_guarded_resolved_dns(state(FP), "ozero0")
            revert.assert_not_called()
            remove.assert_called_once_with(LEASE, FP)
        with mock.patch.object(helper, "nft_dns_redirect_handle", side_effect=present_snapshot()), \
                mock.patch.object(helper, "tunnel_link_matches", return_value=False), \
                mock.patch.object(helper, "query_ip_json", return_value=[{"ifindex": 42, "ifname": "renamed"}]), \
                mock.patch.object(helper, "run_resolvectl") as revert, \
                mock.patch.object(helper, "remove_nft_dns_redirect") as remove:
            with self.assertRaisesRegex(helper.HelperError, "identity changed"):
                helper.revert_guarded_resolved_dns(state(FP), "ozero0")
            revert.assert_not_called()
            remove.assert_not_called()
        with mock.patch.object(helper, "nft_dns_redirect_handle", side_effect=present_snapshot()), \
                mock.patch.object(helper, "tunnel_link_matches", return_value=True), \
                mock.patch.object(helper, "run_resolvectl", side_effect=helper.ResolverInspectionError("busy")), \
                mock.patch.object(helper, "remove_nft_dns_redirect") as remove:
            with self.assertRaises(helper.ResolverInspectionError):
                helper.revert_guarded_resolved_dns(state(FP), "ozero0")
            remove.assert_not_called()

    def test_retained_classifier_requires_original_guard_uid_and_no_foreign_vpn(self):
        value = state(FP)
        with mock.patch.object(helper, "warp_dns_backend", return_value="resolved"), \
                mock.patch.object(helper, "validate_installed_executable"), \
                mock.patch.object(helper, "verify_system_dns"), \
                mock.patch.object(helper, "validate_resolved_dns_guardable_root") as scopes, \
                mock.patch.object(helper, "verified_resolved_service_uid", return_value=UID), \
                mock.patch.object(helper, "nft_dns_redirect_handle", side_effect=present_snapshot()), \
                mock.patch.object(helper, "require_resolved_link_settings") as settings:
            helper.require_retained_dns_guard(value)
            scopes.assert_called_once_with("ozero0")
            settings.assert_called_once_with(value, "ozero0", SERVER, True)
        with mock.patch.object(helper, "warp_dns_backend", return_value="resolved"), \
                mock.patch.object(helper, "validate_installed_executable"), \
                mock.patch.object(helper, "verify_system_dns"), \
                mock.patch.object(helper, "validate_resolved_dns_guardable_root"), \
                mock.patch.object(helper, "verified_resolved_service_uid", return_value=UID + 1):
            with self.assertRaisesRegex(helper.HelperError, "identity changed"):
                helper.require_retained_dns_guard(value)

    def test_guarded_link_readback_requires_tls_disabled_and_exact_dns(self):
        replies = {"dns": "Link 42 (ozero0): " + " ".join(SERVER),
                   "domain": "Link 42 (ozero0): ~.", "default-route": "Link 42 (ozero0): yes",
                   "dnsovertls": "Link 42 (ozero0): no"}
        def read(arguments):
            return status_result(replies[arguments[0]])
        with mock.patch.object(helper, "resolved_status", side_effect=read):
            helper.require_resolved_link_settings(state(FP), "ozero0", SERVER, True)
            for key, wrong in (("dnsovertls", "Link 42 (ozero0): yes"),
                               ("dns", "Link 42 (ozero0): 9.9.9.9"),
                               ("domain", "Link 42 (foreign): ~.")):
                with self.subTest(key=key), mock.patch.dict(replies, {key: wrong}):
                    with self.assertRaises(helper.HelperError):
                        helper.require_resolved_link_settings(state(FP), "ozero0", SERVER, True)


class ResolvedGuardedDispatchTests(unittest.TestCase):
    @staticmethod
    def install_guard(value, interface, servers):
        if interface != "ozero0" or servers != SERVER:
            raise AssertionError("Unexpected guarded DNS operation")
        value["dnsBackend"] = "resolved-guarded"
        value["dnsResolvedGuard"] = {"uid": UID, "fingerprint": FP}

    def test_routes_start_only_retries_proven_nonexclusive_root(self):
        operation = {"kind": "dns", "servers": SERVER}
        for error, accepted in ((helper.ResolvedNonExclusiveRoot("parallel root"), True),
                                (helper.ResolverInspectionError("foreign VPN"), False)):
            with self.subTest(accepted=accepted), contextlib.ExitStack() as stack:
                stack.enter_context(mock.patch.object(helper.os.path, "lexists", return_value=False))
                for name in ("ensure_no_route_lease", "ensure_tun_interface",
                             "validate_bridge_route_tables_available", "validate_route_network_state"):
                    stack.enter_context(mock.patch.object(helper, name))
                stack.enter_context(mock.patch.object(helper, "find_active_hev_lease",
                                                      return_value={"uuid": "tunnel"}))
                stack.enter_context(mock.patch.object(helper, "tunnel_link_index", return_value=42))
                stack.enter_context(mock.patch.object(helper, "warp_dns_backend", return_value="resolved"))
                stack.enter_context(mock.patch.object(helper, "STOP_REQUESTED", False))
                stack.enter_context(mock.patch.object(helper, "planned_route_operations", return_value=[operation]))
                stack.enter_context(mock.patch.object(helper, "add_route_operation", side_effect=error))
                states = []
                stack.enter_context(mock.patch.object(helper, "write_state",
                                                      side_effect=lambda value, **_kw: states.append(copy.deepcopy(value))))
                guard = stack.enter_context(mock.patch.object(helper, "start_guarded_resolved_dns",
                                                              side_effect=self.install_guard))
                rollback = stack.enter_context(mock.patch.object(helper, "rollback_routes"))
                if accepted:
                    helper.start_routes(LEASE, 1000, external_plan(dnsServers=SERVER))
                    guard.assert_called_once()
                    rollback.assert_not_called()
                    self.assertEqual("active", states[-1]["phase"])
                    self.assertEqual([operation], states[-1]["applied"])
                    self.assertEqual({"uid": UID, "fingerprint": FP}, states[-1]["dnsResolvedGuard"])
                else:
                    with self.assertRaises(helper.ResolverInspectionError):
                        helper.start_routes(LEASE, 1000, external_plan(dnsServers=SERVER))
                    guard.assert_not_called()
                    rollback.assert_called_once()

    def test_standalone_warp_only_retries_proven_nonexclusive_root(self):
        request = {"interfaceName": "ozero0", "profile": "[Interface]\nPrivateKey = test\n",
                   "plan": {"mtu": 1380, "addresses": ["10.0.0.1/32"], "egressOnly": False},
                   "dnsServers": SERVER, "consentHandover": False}
        for error, accepted in ((helper.ResolvedNonExclusiveRoot("parallel root"), True),
                                (helper.ResolverInspectionError("foreign VPN"), False)):
            with self.subTest(accepted=accepted), contextlib.ExitStack() as stack:
                process = mock.Mock(pid=42)
                process.poll.return_value = None
                stack.enter_context(mock.patch.object(helper.os.path, "lexists", return_value=False))
                stack.enter_context(mock.patch.object(helper, "STOP_REQUESTED", False))
                stack.enter_context(mock.patch.object(helper, "lease_files", return_value=[]))
                for name in ("ensure_awg_uapi_directory", "ensure_no_route_lease", "configure_awg",
                             "run_ip", "validate_route_network_state", "apply_warp_routes", "verify_warp_handshake"):
                    stack.enter_context(mock.patch.object(helper, name))
                stack.enter_context(mock.patch.object(helper, "create_warp_tun", return_value=7))
                stack.enter_context(mock.patch.object(helper.socket, "socket", return_value=mock.Mock()))
                stack.enter_context(mock.patch.object(helper, "tunnel_link_index", return_value=42))
                for name in ("chmod", "set_inheritable", "close"):
                    stack.enter_context(mock.patch.object(helper.os, name))
                stack.enter_context(mock.patch.object(helper, "start_warp_process", return_value=(process, 12)))
                stack.enter_context(mock.patch.object(helper, "ensure_tun_interface"))
                stack.enter_context(mock.patch.object(helper, "wait_for_warp_process_privileges", return_value=True))
                stack.enter_context(mock.patch.object(helper, "active_interface", return_value=True))
                stack.enter_context(mock.patch.object(helper, "tunnel_link_matches", return_value=True))
                stack.enter_context(mock.patch.object(helper, "warp_dns_backend", return_value="resolved"))
                stack.enter_context(mock.patch.object(helper, "apply_warp_dns", side_effect=error))
                states = []
                stack.enter_context(mock.patch.object(helper, "write_state",
                                                      side_effect=lambda value, **_kw: states.append(copy.deepcopy(value))))
                guard = stack.enter_context(mock.patch.object(helper, "start_guarded_resolved_dns",
                                                              side_effect=self.install_guard))
                cleanup = stack.enter_context(mock.patch.object(helper, "cleanup_warp_state"))
                if accepted:
                    self.assertEqual((process, 12), helper.start_warp_lease(LEASE, 1000, 1000, request))
                    guard.assert_called_once()
                    cleanup.assert_not_called()
                    self.assertEqual("active", states[-1]["phase"])
                    self.assertTrue(states[-1]["dnsApplied"])
                    self.assertEqual({"uid": UID, "fingerprint": FP}, states[-1]["dnsResolvedGuard"])
                else:
                    with self.assertRaises(helper.ResolverInspectionError):
                        helper.start_warp_lease(LEASE, 1000, 1000, request)
                    guard.assert_not_called()
                    cleanup.assert_called_once()
