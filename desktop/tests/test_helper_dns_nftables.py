import importlib.machinery
import importlib.util
import json
import os
import select
import shutil
import signal
import socket
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_dns_nftables", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


def completed(returncode=0, stdout=b"", stderr=b""):
    return subprocess.CompletedProcess(["nft"], returncode, stdout, stderr)


class DnsBackendSelectionTest(unittest.TestCase):
    def test_resolved_backend_requires_resolvectl_runtime_and_stub_configuration(self):
        cases = [
            (False, True, ["nameserver 127.0.0.53"], "nftables"),
            (True, False, ["nameserver 127.0.0.53"], "nftables"),
            (True, True, ["nameserver 127.0.0.53"], "resolved"),
            (True, True, ["nameserver 192.168.1.1"], "nftables"),
        ]
        for has_resolvectl, runtime, lines, expected in cases:
            with (
                self.subTest(has_resolvectl=has_resolvectl, runtime=runtime, lines=lines),
                mock.patch.object(helper.os.path, "lexists", return_value=has_resolvectl),
                mock.patch.object(helper.os.path, "isfile", return_value=runtime),
                mock.patch.object(helper, "read_resolver_config", return_value=lines),
            ):
                self.assertEqual(expected, helper.warp_dns_backend())

    def test_installation_requires_the_tool_of_the_selected_backend(self):
        with (
            mock.patch.object(helper, "warp_dns_backend", return_value="resolved"),
            mock.patch.object(helper, "validate_installed_executable") as validate,
        ):
            helper.validate_dns_backend_installation()
        validate.assert_called_once_with(helper.RESOLVECTL_PATH)
        with (
            mock.patch.object(helper, "warp_dns_backend", return_value="nftables"),
            mock.patch.object(helper.socket, "if_nametoindex", return_value=42),
            mock.patch.object(helper, "validate_installed_executable") as validate,
        ):
            helper.validate_dns_backend_installation()
        validate.assert_called_once_with(helper.NFT_PATH)

    def test_missing_nft_is_a_typed_dependency_with_its_own_error_code(self):
        with (
            mock.patch.object(helper, "warp_dns_backend", return_value="nftables"),
            mock.patch.object(helper, "validate_installed_executable", side_effect=helper.HelperError("A required system component is unavailable")),
            mock.patch.object(helper.os.path, "lexists", return_value=False),
        ):
            with self.assertRaises(helper.MissingHelperDependency) as raised:
                helper.validate_dns_backend_installation()
        self.assertEqual("nft is unavailable", str(raised.exception))
        message = helper.SessionBroker._safe_failure_message(raised.exception)
        self.assertEqual(
            ("DEPENDENCY_MISSING", {"dependency": "nftables"}),
            helper.SessionBroker._safe_error_payload(message, raised.exception),
        )

    def test_untrusted_nft_keeps_the_trust_failure(self):
        failure = helper.HelperError("A required system component is not trusted")
        with (
            mock.patch.object(helper, "warp_dns_backend", return_value="nftables"),
            mock.patch.object(helper, "validate_installed_executable", side_effect=failure),
            mock.patch.object(helper.os.path, "lexists", return_value=True),
        ):
            with self.assertRaises(helper.HelperError) as raised:
                helper.validate_dns_backend_installation()
        self.assertIs(failure, raised.exception)

    def test_missing_resolvectl_on_a_resolved_host_stays_a_resolved_dependency(self):
        with (
            mock.patch.object(helper, "warp_dns_backend", return_value="resolved"),
            mock.patch.object(helper, "validate_installed_executable", side_effect=helper.MissingHelperDependency("resolvectl is unavailable")),
        ):
            with self.assertRaises(helper.MissingHelperDependency):
                helper.validate_dns_backend_installation()


class NftDnsRulesetTest(unittest.TestCase):
    def test_only_marked_builtin_direct_udp_dns_bypasses_redirect_and_egress_guard(self):
        ruleset = helper.nft_dns_redirect_ruleset(
            ["1.1.1.1"], tunnel_ipv6=False, interface_name="ozero0",
        )
        nat, egress = ruleset.split("chain dns_egress")
        egress, _ = egress.split("chain postrouting_filter")
        exception = f"meta mark {helper.FWMARK} ip daddr 77.88.8.8 udp dport 53 return"
        self.assertEqual(1, nat.count("meta mark"))
        self.assertEqual(1, egress.count("meta mark"))
        self.assertIn(exception, nat)
        self.assertIn(exception, egress)
        self.assertLess(nat.index(exception), nat.index("dnat ip"))
        self.assertLess(egress.index(exception), egress.index('meta oifname != "ozero0" drop'))
        self.assertIn("dnat ip to 1.1.1.1", nat)
        self.assertIn('meta oifname != "ozero0" drop', egress)

    def test_ipv4_tunnel_redirects_all_queries_and_rejects_ipv6_leaks(self):
        ruleset = helper.nft_dns_redirect_ruleset(["1.1.1.1", "1.0.0.1", "2606:4700:4700::1111"], tunnel_ipv6=False)
        self.assertIn("table inet ozero_dns {", ruleset)
        self.assertIn("type nat hook output priority -100; policy accept;", ruleset)
        self.assertIn("ip daddr 127.0.0.0/8 return", ruleset)
        self.assertIn("ip daddr { 1.1.1.1, 1.0.0.1 } return", ruleset)
        self.assertIn("meta nfproto ipv4 meta l4proto { tcp, udp } th dport 53 dnat ip to 1.1.1.1", ruleset)
        self.assertNotIn("dnat ip6", ruleset)
        self.assertIn("meta nfproto ipv6 meta l4proto { tcp, udp } th dport 53 drop", ruleset)
        self.assertIn("type filter hook postrouting priority 0", ruleset)
        self.assertIn("meta skuid >= 0 jump dns_egress", ruleset)
        self.assertTrue(ruleset.endswith("}\n"))

    def test_dual_stack_tunnel_redirects_both_families(self):
        ruleset = helper.nft_dns_redirect_ruleset(["1.1.1.1", "2606:4700:4700::1111"], tunnel_ipv6=True)
        self.assertIn("dnat ip6 to 2606:4700:4700::1111", ruleset)
        self.assertIn("ip6 daddr { 2606:4700:4700::1111 } return", ruleset)
        self.assertIn('meta oifname != "ozero0" drop', ruleset)
        self.assertNotIn("meta nfproto ipv6 meta l4proto { tcp, udp } th dport 53 drop", ruleset)

    def test_ipv6_only_resolver_rejects_ipv4_queries_instead_of_leaking(self):
        ruleset = helper.nft_dns_redirect_ruleset(["2606:4700:4700::1111"], tunnel_ipv6=True)
        self.assertIn("ip daddr != 127.0.0.0/8 meta l4proto { tcp, udp } th dport 53 drop", ruleset)
        self.assertNotIn("dnat ip to", ruleset)

    def test_empty_and_invalid_server_lists_are_refused(self):
        with self.assertRaises(helper.DnsRedirectError):
            helper.nft_dns_redirect_ruleset([])
        with self.assertRaises(ValueError):
            helper.nft_dns_redirect_ruleset(["not-an-address"])

    def test_interface_ipv6_ignores_link_local_and_other_links(self):
        import tempfile
        with tempfile.NamedTemporaryFile("w", delete=False) as stream:
            stream.write("fe800000000000000000000000000001 05 40 20 80 ozero0\n")
            stream.write("20010db8000000000000000000000001 06 40 00 80 eth0\n")
            path = stream.name
        self.addCleanup(os.unlink, path)
        self.assertFalse(helper.interface_has_ipv6("ozero0", path))
        self.assertTrue(helper.interface_has_ipv6("eth0", path))
        self.assertFalse(helper.interface_has_ipv6("ozero0", path + ".missing"))


class NftDnsRedirectLifecycleTest(unittest.TestCase):
    owner = "12345678-1234-1234-1234-123456789abc"

    def table(self, marker=None):
        entries = [{"table": {"family": "inet", "name": "ozero_dns", "handle": 17}}]
        if marker is not None:
            entries.append({"chain": {"family": "inet", "table": "ozero_dns", "name": marker}})
        return completed(stdout=json.dumps({"nftables": entries}).encode())

    def test_apply_creates_exclusively_and_verifies_ownership(self):
        marker = "ozero_" + self.owner.replace("-", "")
        with mock.patch.object(helper, "run_nft", side_effect=[completed(), self.table(marker)]) as run, mock.patch.object(helper.os.path, "lexists", return_value=True):
            helper.apply_nft_dns_redirect(["1.1.1.1"], owner=self.owner)
        script = run.call_args_list[0].kwargs["input_text"]
        self.assertTrue(script.startswith("create table inet ozero_dns\ntable inet ozero_dns {"))
        self.assertNotIn("delete table", script)
        self.assertIn("add chain inet ozero_dns " + marker, script)
        self.assertEqual(["-j", "list", "table", "inet", "ozero_dns"], run.call_args_list[1].args[0])

    def test_recovery_dns_fingerprint_includes_exact_rules_not_tool_metadata(self):
        marker = "ozero_" + self.owner.replace("-", "")
        entries = [
            {"metainfo": {"version": "original"}},
            {"table": {"family": "inet", "name": "ozero_dns", "handle": 17}},
            {"chain": {"family": "inet", "table": "ozero_dns", "name": marker}},
            {"rule": {"family": "inet", "table": "ozero_dns", "handle": 21, "expr": [{"accept": None}]}},
        ]
        new_tool = [dict(entries[0], metainfo={"version": "changed"})] + entries[1:]
        changed_rule = entries[:-1] + [{"rule": dict(entries[-1]["rule"], expr=[{"drop": None}])}]
        fingerprints = []
        for snapshot in (entries, new_tool, changed_rule):
            values = []
            with mock.patch.object(helper.os.path, "lexists", return_value=True), \
                    mock.patch.object(helper, "run_nft", return_value=completed(stdout=json.dumps({"nftables": snapshot}).encode())):
                self.assertEqual(17, helper.nft_dns_redirect_handle(self.owner, values))
            fingerprints.append(values)
        self.assertEqual(fingerprints[0], fingerprints[1])
        self.assertNotEqual(fingerprints[0], fingerprints[2])
        with mock.patch.object(helper.os.path, "lexists", return_value=False), \
                self.assertRaises(helper.MissingHelperDependency):
            helper.nft_dns_redirect_handle(self.owner, [])
        with mock.patch.object(helper.os.path, "lexists", return_value=True), \
                mock.patch.object(helper, "run_nft", return_value=completed(stdout=b"not-json")), \
                self.assertRaises(helper.DnsRedirectError):
            helper.nft_dns_redirect_handle(self.owner, [])

    def test_changed_owned_dns_table_preserves_the_route_lease_until_exact_cleanup_can_retry(self):
        marker = "ozero_" + self.owner.replace("-", "")
        original = json.loads(self.table(marker).stdout)["nftables"]
        original.append({"rule": {"family": "inet", "table": "ozero_dns", "handle": 21,
                                  "expr": [{"accept": None}]}})
        changed = original + [{"rule": {"family": "inet", "table": "ozero_dns", "handle": 55,
                                        "expr": [{"drop": None}]}}]

        def snapshot(entries):
            return completed(stdout=json.dumps({"nftables": entries}).encode())

        with mock.patch.object(helper.os.path, "lexists", return_value=True), \
                mock.patch.object(helper, "run_nft", return_value=snapshot(original)):
            fingerprint = []
            self.assertEqual(17, helper.nft_dns_redirect_handle(self.owner, fingerprint))
        operations = [{"kind": "tunnel_rule", "family": 4}, {"kind": "dns", "servers": ["9.9.9.9"]}]
        state = {
            "uuid": self.owner, "phase": "active", "linkIndex": 42, "dnsBackend": "nftables",
            "dnsGuardFingerprint": fingerprint[0], "plan": {"interfaceName": "ozero-sbox"},
            "applied": list(operations),
        }
        with mock.patch.object(helper.os.path, "lexists", return_value=True), \
                mock.patch.object(helper, "tunnel_link_matches", return_value=True), \
                mock.patch.object(helper, "run_nft", return_value=snapshot(changed)) as nft, \
                mock.patch.object(helper, "write_state"), \
                mock.patch.object(helper, "run_ip") as ip, \
                mock.patch.object(helper, "restore_managed_vpns") as restore, \
                mock.patch.object(helper, "remove_state") as remove:
            with self.assertRaisesRegex(helper.DnsRedirectError, "owned DNS redirect changed"):
                helper.rollback_routes(state)
            self.assertEqual("stopping", state["phase"])
            self.assertEqual(operations, state["applied"])
            self.assertEqual([mock.call(["-j", "list", "table", "inet", "ozero_dns"],
                                       stage="The DNS redirect could not be inspected")], nft.call_args_list)
            ip.assert_not_called()
            restore.assert_not_called()
            remove.assert_not_called()
            nft.reset_mock()
            nft.side_effect = [snapshot(original), completed()]
            helper.rollback_routes(state)
            self.assertEqual(["delete", "table", "inet", "handle", "17"], nft.call_args.args[0])
            self.assertEqual([], state["applied"])
            ip.assert_called_once()
            restore.assert_called_once()
            remove.assert_called_once_with(self.owner)

    def test_warp_dns_foreign_edit_retains_exact_journal_until_cleanup_can_retry(self):
        marker = "ozero_" + self.owner.replace("-", "")
        original = json.loads(self.table(marker).stdout)["nftables"]
        original.append({"rule": {"family": "inet", "table": "ozero_dns", "handle": 21,
                                  "expr": [{"accept": None}]}})
        changed = original + [{"rule": {"family": "inet", "table": "ozero_dns", "handle": 55,
                                        "expr": [{"drop": None}]}}]

        def snapshot(entries):
            return completed(stdout=json.dumps({"nftables": entries}).encode())

        with mock.patch.object(helper.os.path, "lexists", return_value=True), \
                mock.patch.object(helper, "run_nft", return_value=snapshot(original)):
            fingerprint = []
            self.assertEqual(17, helper.nft_dns_redirect_handle(self.owner, fingerprint))
        state = {
            "uuid": self.owner, "phase": "active", "linkIndex": 42,
            "interfaceName": "ozero0", "dnsBackend": "nftables",
            "dnsApplied": True, "dnsGuardFingerprint": fingerprint[0], "applied": [],
        }
        with mock.patch.object(helper.os.path, "lexists", return_value=True), \
                mock.patch.object(helper, "tunnel_link_matches", return_value=False), \
                mock.patch.object(helper, "run_nft", return_value=snapshot(changed)) as nft, \
                mock.patch.object(helper, "write_state"), \
                mock.patch.object(helper, "terminate_owned_process"), \
                mock.patch.object(helper, "remove_awg_socket") as socket_remove, \
                mock.patch.object(helper, "restore_managed_vpns") as restore, \
                mock.patch.object(helper, "remove_state") as remove:
            with self.assertRaisesRegex(helper.DnsRedirectError, "owned DNS redirect changed"):
                helper.cleanup_warp_state(state)
            self.assertTrue(state["dnsApplied"])
            self.assertEqual(fingerprint[0], state["dnsGuardFingerprint"])
            self.assertEqual("stopping", state["phase"])
            self.assertEqual(1, nft.call_count)
            socket_remove.assert_not_called()
            restore.assert_not_called()
            remove.assert_not_called()
            nft.reset_mock()
            nft.side_effect = [snapshot(original), completed()]
            helper.cleanup_warp_state(state)
            self.assertEqual(["delete", "table", "inet", "handle", "17"], nft.call_args.args[0])
            self.assertFalse(state["dnsApplied"])
            self.assertNotIn("dnsGuardFingerprint", state)
            socket_remove.assert_called_once()
            restore.assert_called_once()
            remove.assert_called_once_with(self.owner)

    def test_persisted_dns_snapshot_distinguishes_missing_table_from_removed_owner_marker(self):
        marker = "ozero_" + self.owner.replace("-", "")
        with mock.patch.object(helper.os.path, "lexists", return_value=True), \
                mock.patch.object(helper, "run_nft", return_value=self.table(marker)):
            fingerprint = []
            helper.nft_dns_redirect_handle(self.owner, fingerprint)
        with mock.patch.object(helper.os.path, "lexists", return_value=True):
            missing = completed(1, stderr=b"No such file or directory")
            with mock.patch.object(helper, "run_nft", return_value=missing) as run:
                helper.remove_nft_dns_redirect(self.owner, fingerprint[0])
                run.assert_called_once()
            for foreign in (self.table(), self.table("foreign-owner")):
                with self.subTest(table=foreign.stdout), \
                        mock.patch.object(helper, "run_nft", return_value=foreign) as run, \
                        self.assertRaisesRegex(helper.DnsRedirectError, "owned DNS redirect changed"):
                    # The exact fingerprint is still authoritative with a legacy
                    # journal missing the current link index.
                    helper.revert_warp_dns("ozero0", "nftables", None, self.owner, fingerprint[0])
                run.assert_called_once()

    def test_apply_failure_reports_status_and_nft_diagnostic(self):
        with mock.patch.object(helper, "run_nft", return_value=completed(1, stderr=b"Error: Could not process rule: No such file or directory\n  nat chain\n")):
            with self.assertRaises(helper.DnsRedirectError) as raised:
                helper.apply_nft_dns_redirect(["1.1.1.1"], owner=self.owner)
        self.assertIn("status 1", str(raised.exception))
        self.assertIn("Could not process rule", str(raised.exception))

    def test_apply_refuses_when_the_table_is_missing_afterwards(self):
        with mock.patch.object(helper, "run_nft", side_effect=[completed(), completed(1)]), mock.patch.object(helper.os.path, "lexists", return_value=True):
            with self.assertRaises(helper.DnsRedirectError):
                helper.apply_nft_dns_redirect(["1.1.1.1"], owner=self.owner)

    def test_remove_is_idempotent_and_reports_real_failures(self):
        with mock.patch.object(helper.os.path, "lexists", return_value=False), mock.patch.object(helper, "run_nft") as run:
            helper.remove_nft_dns_redirect()
        run.assert_not_called()
        with mock.patch.object(helper.os.path, "lexists", return_value=True):
            for stderr in (b"Error: No such file or directory; did you mean table", b"Error: table does not exist"):
                with mock.patch.object(helper, "run_nft", return_value=completed(1, stderr=stderr)) as run:
                    helper.remove_nft_dns_redirect(self.owner)
                self.assertEqual(1, run.call_count)
            with mock.patch.object(helper, "run_nft", return_value=self.table("foreign")) as run:
                helper.remove_nft_dns_redirect(self.owner)
            self.assertEqual(1, run.call_count)
            with mock.patch.object(helper, "run_nft", side_effect=[
                self.table("ozero_" + self.owner.replace("-", "")), completed()
            ]) as run:
                helper.remove_nft_dns_redirect(self.owner)
            self.assertEqual(["delete", "table", "inet", "handle", "17"], run.call_args.args[0])
            with mock.patch.object(helper, "run_nft", return_value=completed(1, stderr=b"Operation not permitted")):
                with self.assertRaises(helper.DnsRedirectError):
                    helper.remove_nft_dns_redirect(self.owner)

    def test_legacy_or_replaced_link_never_reverts_foreign_dns(self):
        with (
            mock.patch.object(helper.socket, "if_nametoindex", return_value=99),
            mock.patch.object(helper, "query_ip_json", return_value=[{"ifindex": 99}]),
            mock.patch.object(helper, "legacy_nft_table_exists", return_value=False),
            mock.patch.object(helper, "run_resolvectl") as resolved,
            mock.patch.object(helper, "remove_nft_dns_redirect") as nft,
        ):
            helper.revert_warp_dns("ozero0", None, 42, self.owner)
            helper.revert_warp_dns("ozero0", "resolved", 42, self.owner)
            helper.revert_warp_dns("ozero0", "nftables", None, self.owner)
            resolved.assert_not_called()
            nft.assert_not_called()
            helper.revert_warp_dns("ozero0", "nftables", 42, self.owner)
            nft.assert_called_once_with(self.owner)

    def test_resolved_cleanup_requires_proof_the_original_link_is_gone(self):
        with mock.patch.object(helper.socket, "if_nametoindex", side_effect=OSError("unavailable")), \
                mock.patch.object(helper, "query_ip_json") as links, \
                mock.patch.object(helper, "run_resolvectl") as resolved:
            for snapshot in ([{"ifindex": 42, "ifname": "renamed0"}], None, [{}], [{"ifindex": True}]):
                with self.subTest(snapshot=snapshot):
                    links.return_value = snapshot
                    with self.assertRaises(helper.HelperError):
                        helper.revert_warp_dns("ozero0", "resolved", 42, self.owner)
            links.side_effect = helper.HelperError("inspection failed")
            with self.assertRaises(helper.HelperError):
                helper.revert_warp_dns("ozero0", "resolved", 42, self.owner)
            links.side_effect = None
            links.return_value = [{"ifindex": 99, "ifname": "ozero0"}]
            helper.revert_warp_dns("ozero0", "resolved", 42, self.owner)
            resolved.assert_not_called()

    def test_run_nft_maps_process_failures(self):
        with mock.patch.object(helper.subprocess, "run", side_effect=FileNotFoundError()):
            with self.assertRaises(helper.MissingHelperDependency):
                helper.run_nft(["list", "tables"])
        with mock.patch.object(helper.subprocess, "run", side_effect=subprocess.TimeoutExpired("nft", 1)):
            with self.assertRaisesRegex(helper.DnsRedirectError, "timed out"):
                helper.run_nft(["list", "tables"])
        with mock.patch.object(helper.subprocess, "run", side_effect=PermissionError(13, "denied")):
            with self.assertRaisesRegex(helper.DnsRedirectError, "errno 13"):
                helper.run_nft(["list", "tables"])
        with mock.patch.object(helper.subprocess, "run", return_value=completed()) as run:
            helper.run_nft(["-f", "-"], input_text="x")
        self.assertEqual(b"x", run.call_args.kwargs["input"])
        self.assertIsNone(run.call_args.kwargs["stdin"])
        self.assertEqual([helper.NFT_PATH, "-f", "-"], run.call_args.args[0])

    def test_present_check_without_nft_is_false(self):
        with mock.patch.object(helper.os.path, "lexists", return_value=False):
            self.assertFalse(helper.nft_dns_redirect_present())

    def test_apply_and_revert_use_nftables_without_touching_resolvectl(self):
        with (
            mock.patch.object(helper, "warp_dns_backend", return_value="nftables"),
            mock.patch.object(helper, "tunnel_link_index", return_value=42),
            mock.patch.object(helper, "tunnel_link_matches", return_value=True),
            mock.patch.object(helper, "interface_has_ipv6", return_value=True),
            mock.patch.object(helper, "apply_nft_dns_redirect") as apply,
            mock.patch.object(helper, "remove_nft_dns_redirect") as remove,
            mock.patch.object(helper, "run_resolvectl") as resolvectl,
        ):
            helper.apply_warp_dns("ozero0", ["1.1.1.1"], "nftables", 42, self.owner)
            helper.revert_warp_dns("ozero0", "nftables", 42, self.owner)
        apply.assert_called_once_with(["1.1.1.1"], tunnel_ipv6=True, owner=self.owner, interface_name="ozero0")
        remove.assert_called_once_with(self.owner)
        resolvectl.assert_not_called()

    def test_journaled_backend_controls_apply_after_host_backend_changes(self):
        with (
            mock.patch.object(helper, "warp_dns_backend", return_value="nftables") as select,
            mock.patch.object(helper, "validate_resolved_dns_root_exclusive"),
            mock.patch.object(helper, "run_resolvectl") as resolver,
            mock.patch.object(helper, "verify_system_dns") as verify,
        ):
            helper.apply_warp_dns("ozero0", ["1.1.1.1"], "resolved")
        select.assert_not_called()
        resolver.assert_has_calls([
            mock.call(["dns", "ozero0", "1.1.1.1"]),
            mock.call(["domain", "ozero0", "~."]),
            mock.call(["default-route", "ozero0", "yes"]),
        ])
        verify.assert_called_once_with(["1.1.1.1"])

    def test_cleanup_after_crash_delegates_to_journaled_backend(self):
        plan = {"interfaceName": "ozero-gone0", "bridgeRouteTables": []}
        with mock.patch.object(helper, "revert_warp_dns") as revert:
            helper.remove_route_operation({"kind": "dns", "servers": ["1.1.1.1"]}, plan, "nftables", 42)
        revert.assert_called_once_with("ozero-gone0", "nftables", 42, None)

    def test_route_dns_recovery_passes_backend_and_link_identity(self):
        operation = {"kind": "dns", "servers": ["1.1.1.1"]}
        with mock.patch.object(helper, "revert_warp_dns") as revert:
            for backend in ("resolved", "nftables"):
                helper.remove_route_operation(operation, {"interfaceName": "ozero0"}, backend, 42)
        self.assertEqual([mock.call("ozero0", "resolved", 42, None), mock.call("ozero0", "nftables", 42, None)],
                         revert.call_args_list)


def _root_netns_available():
    return (
        hasattr(os, "geteuid") and os.geteuid() == 0
        and hasattr(os, "unshare") and hasattr(os, "CLONE_NEWNS")
        and os.path.exists(helper.NFT_PATH) and shutil.which("ip") is not None and shutil.which("mount") is not None
    )


def _enter_private_network_namespace():
    os.unshare(os.CLONE_NEWNET | os.CLONE_NEWNS)
    subprocess.run(["mount", "--make-rprivate", "/"], check=True, stdin=subprocess.DEVNULL,
                   stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
    subprocess.run(
        ["mount", "-t", "sysfs", "-o", "ro,nodev,nosuid,noexec", "sysfs", "/sys"],
        check=True, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
    )


@unittest.skipUnless(_root_netns_available(), "needs root, os.unshare, nft and ip (run desktop/scripts/run-netns-e2e.sh)")
class NftDnsRedirectNetnsE2ETest(unittest.TestCase):
    """Real kernel check: queries to any resolver reach the tunnel resolver, and stop after cleanup."""

    def _in_netns(self, body):
        read_end, write_end = os.pipe()
        pid = os.fork()
        if pid == 0:
            os.close(read_end)
            result = {"ok": False}
            try:
                _enter_private_network_namespace()
                result = body()
            except BaseException as failure:  # noqa: BLE001 - reported to the parent
                result = {"ok": False, "error": repr(failure)}
            finally:
                os.write(write_end, json.dumps(result).encode())
                os._exit(0)
        os.close(write_end)
        data = b""
        while chunk := os.read(read_end, 65536):
            data += chunk
        os.close(read_end)
        os.waitpid(pid, 0)
        return json.loads(data or b"{}")

    def test_suppressed_lan_and_tailscale_tun_are_admitted_only_without_an_exit_route(self):
        def body():
            def ip(*arguments):
                subprocess.run(["ip", *arguments], check=True)

            ip("link", "set", "lo", "up")
            ip("link", "add", "lan0", "type", "veth", "peer", "name", "lan1")
            ip("link", "set", "lan0", "up")
            ip("link", "set", "lan1", "up")
            ip("tuntap", "add", "dev", "ozero-sbox", "mode", "tun")
            ip("link", "set", "ozero-sbox", "up")
            ip("link", "set", "ozero-sbox", "mtu", "1280")
            ip("address", "add", "192.168.42.2/24", "dev", "lan0")
            ip("route", "add", "default", "via", "192.168.42.1")
            # A marked Tailscale rule may look up the main table that already
            # contains this session's own helper TUN; the unmarked main check
            # must still validate the exact current interface independently.
            ip("route", "add", "default", "dev", "ozero-sbox", "metric", "100")
            ip("route", "add", "192.168.43.0/24", "via", "192.168.42.1", "dev", "lan0")
            ip("rule", "add", "pref", "5000", "lookup", "main", "suppress_prefixlength", "0")
            ip("tuntap", "add", "dev", "tailscale0", "mode", "tun")
            ip("link", "set", "tailscale0", "up")
            ip("route", "add", "100.64.0.0/10", "dev", "tailscale0", "table", "52")
            ip("-6", "route", "add", "fd7a:115c:a1e0::/48", "dev", "tailscale0", "table", "52")
            ip("rule", "add", "pref", "5200", "not", "fwmark", "0x80000/0xff0000", "lookup", "52")
            ip("rule", "add", "pref", "5210", "fwmark", "0x80000/0xff0000", "lookup", "main", "protocol", "boot")
            ip("rule", "add", "pref", "5230", "fwmark", "0x80000/0xff0000", "lookup", "default")
            ip("rule", "add", "pref", "5250", "fwmark", "0x80000/0xff0000", "unreachable")
            ip("rule", "add", "pref", "5270", "lookup", "52")
            ip("-6", "rule", "add", "pref", "5200", "not", "fwmark", "0x80000/0xff0000", "lookup", "52")
            ip("-6", "rule", "add", "pref", "5210", "fwmark", "0x80000/0xff0000", "lookup", "main", "protocol", "boot")
            ip("-6", "rule", "add", "pref", "5230", "fwmark", "0x80000/0xff0000", "lookup", "default")
            ip("-6", "rule", "add", "pref", "5250", "fwmark", "0x80000/0xff0000", "unreachable")
            ip("-6", "rule", "add", "pref", "5270", "lookup", "52")
            rules = {row["priority"]: row for row in helper.query_ip_json(["-4", "rule", "show"])}
            rules6 = {row["priority"]: row for row in helper.query_ip_json(["-6", "rule", "show"])}
            lan = helper.inactive_early_lookup(rules[5000], 4, allow_routed=True)
            mark_main = helper.inactive_early_lookup(rules[5210], 4, allow_routed=True)
            mark_default = helper.inactive_early_lookup(rules[5230], 4, allow_routed=True)
            mark_unreachable = helper.inert_early_control_flow(rules[5250], 5250)
            mesh = helper.tailscale_mesh_lookup(rules[5200], 4) and helper.tailscale_mesh_lookup(rules[5270], 4)
            mesh6 = helper.tailscale_mesh_lookup(rules6[5200], 6) and helper.tailscale_mesh_lookup(rules6[5270], 6)
            conflict = helper.describe_conflicting_tunnel(rules[5270], 4)
            suppressed_main_conflict = helper.describe_conflicting_tunnel(rules[5000], 4)
            unsuppressed_main_rule = dict(rules[5000])
            unsuppressed_main_rule.pop("suppress_prefixlen", None)
            unsuppressed_main_conflict = helper.describe_conflicting_tunnel(unsuppressed_main_rule, 4)
            with mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None):
                capture_required = helper.validate_route_network_state("ozero-sbox", early_capture=True)
            plan = {"interfaceName": "ozero-sbox", "bridgeRouteTables": [],
                    "tunnelRoutes": ["0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"],
                    "bypassRoutes": [], "bypassLan": False, "dnsServers": [], "addresses": [], "mtu": 1280}
            operations = helper.planned_route_operations(plan, early_capture=True)
            early = [operation for operation in operations if operation["kind"].startswith("early_")]
            for operation in operations:
                if operation["kind"] == "guard_route":
                    helper.add_route_operation(operation, plan)
            for operation in early:
                if operation["kind"] != "early_capture":
                    helper.add_route_operation(operation, plan)
            for operation in early:
                if operation["kind"] == "early_capture":
                    helper.add_route_operation(operation, plan)
            tunnel_link_index = socket.if_nametoindex("ozero-sbox")
            for operation in operations:
                if operation["kind"] == "tunnel_route":
                    helper.add_route_operation(operation, plan, link_index=tunnel_link_index)
            for family in (4, 6):
                ip("-" + str(family), "rule", "add", "pref", str(helper.MARK_PRIORITY),
                   "fwmark", str(helper.FWMARK) + "/0xffffffff", "lookup", "main")
                ip("-" + str(family), "rule", "add", "pref", str(helper.TUNNEL_PRIORITY),
                   "lookup", str(helper.ROUTE_TABLE))
            retained = sorted(helper.require_retained_guard_family(4, operations, None))
            retained6 = sorted(helper.require_retained_guard_family(6, operations, None))
            ip("route", "add", "default", "dev", "tailscale0", "table", "52")
            exit_conflict = helper.describe_conflicting_tunnel(rules[5270], 4)
            try:
                helper.require_retained_guard_family(4, operations, None)
                retained_exit_rejected = False
            except helper.HelperError:
                retained_exit_rejected = True
            return {"ok": True, "lan": lan, "mesh": mesh, "mark_main": mark_main,
                    "mark_default": mark_default, "mark_unreachable": mark_unreachable, "conflict": conflict,
                    "suppressed_main_conflict": suppressed_main_conflict,
                    "unsuppressed_main_conflict": unsuppressed_main_conflict,
                    "mesh6": mesh6, "capture_required": capture_required, "retained": retained,
                    "retained6": retained6, "retained_exit_rejected": retained_exit_rejected,
                    "exit": exit_conflict, "gateway": helper.inactive_early_lookup(rules[5000], 4, allow_routed=True)}

        result = self._in_netns(body)
        self.assertTrue(result.get("ok"), result)
        self.assertTrue(result["lan"], result)
        self.assertTrue(result["mesh"], result)
        self.assertTrue(result["mesh6"], result)
        self.assertTrue(result["capture_required"], result)
        self.assertEqual([], result["retained"], result)
        self.assertEqual([], result["retained6"], result)
        self.assertTrue(result["retained_exit_rejected"], result)
        self.assertTrue(result["mark_main"], result)
        self.assertTrue(result["mark_default"], result)
        self.assertTrue(result["mark_unreachable"], result)
        self.assertIsNone(result["conflict"], result)
        self.assertIsNone(result["suppressed_main_conflict"], result)
        self.assertEqual(["main", "ozero-sbox"], result["unsuppressed_main_conflict"][:2], result)
        self.assertEqual(["52", "tailscale0"], result["exit"][:2], result)
        self.assertTrue(result["gateway"], result)

    def test_lan_resolver_queries_are_redirected_to_the_tunnel_resolver_and_restored(self):
        def body():
            def ip(*arguments):
                subprocess.run(["ip", *arguments], check=True)

            ip("link", "set", "lo", "up")
            # The resolver lives across a veth link in a second isolated
            # namespace. A local address on lo would bypass the tunnel route.
            ip("link", "add", "ozero42", "type", "veth", "peer", "name", "dnspeer0")
            ip("link", "add", "uplink0", "type", "veth", "peer", "name", "uplinkpeer0")
            ip("address", "add", "10.77.0.2/24", "dev", "ozero42")
            ip("address", "add", "192.168.1.2/24", "dev", "uplink0")
            ip("link", "set", "ozero42", "up")
            ip("link", "set", "uplink0", "up")
            ip("-6", "address", "add", "fd42:1::2/64", "dev", "uplink0", "nodad")
            with open("/proc/sys/net/ipv4/conf/ozero42/rp_filter", "w") as setting:
                setting.write("2")
            ready_read, ready_write = os.pipe()
            start_read, start_write = os.pipe()
            peer = os.fork()
            if peer == 0:
                os.close(ready_read)
                os.close(start_write)
                try:
                    os.unshare(os.CLONE_NEWNET)
                    os.write(ready_write, b"R")
                    if os.read(start_read, 1) != b"S":
                        os._exit(1)
                    ip("link", "set", "lo", "up")
                    ip("address", "add", "10.77.0.53/24", "dev", "dnspeer0")
                    ip("link", "set", "dnspeer0", "up")
                    ip("address", "add", "192.168.1.1/24", "dev", "uplinkpeer0")
                    ip("address", "add", "77.88.8.8/32", "dev", "uplinkpeer0")
                    ip("-6", "address", "add", "fd42:1::1/64", "dev", "uplinkpeer0", "nodad")
                    ip("link", "set", "uplinkpeer0", "up")
                    # The redirected socket may retain its original uplink
                    # source address. Route tunnel replies back over the tunnel.
                    ip("rule", "add", "from", "10.77.0.53/32", "table", "100")
                    ip("route", "add", "table", "100", "192.168.1.2/32", "via", "10.77.0.2", "dev", "dnspeer0", "onlink")
                    # Permit asymmetric source validation in this isolated
                    # namespace regardless of the host's default sysctls.
                    with open("/proc/sys/net/ipv4/conf/dnspeer0/rp_filter", "w") as setting:
                        setting.write("2")
                    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as tunnel, \
                         socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as uplink, \
                         socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as direct, \
                         socket.socket(socket.AF_INET6, socket.SOCK_DGRAM) as uplink6:
                        tunnel.bind(("10.77.0.53", 53))
                        uplink.bind(("192.168.1.1", 53))
                        direct.bind(("77.88.8.8", 53))
                        uplink6.bind(("fd42:1::1", 53))
                        os.write(ready_write, b"S")
                        while True:
                            for server in select.select([tunnel, uplink, direct, uplink6], [], [])[0]:
                                payload, address = server.recvfrom(512)
                                prefix = b"tunnel:" if server is tunnel else b"direct:" if server is direct else b"uplink:"
                                server.sendto(prefix + payload, address)
                except BaseException:
                    os._exit(1)
            os.close(ready_write)
            os.close(start_read)

            def query(label, mark=0, destination="192.168.1.1"):
                client = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                client.settimeout(1.5)
                try:
                    if mark:
                        client.setsockopt(socket.SOL_SOCKET, socket.SO_MARK, mark)
                    client.sendto(label, (destination, 53))
                    payload, source = client.recvfrom(512)
                    return payload.decode(), source[0]
                except OSError as failure:
                    return None, type(failure).__name__
                finally:
                    client.close()

            def ipv6_dns_on_uplink():
                with socket.socket(socket.AF_INET6, socket.SOCK_DGRAM) as client:
                    client.settimeout(1.5)
                    try:
                        client.sendto(b"six", ("fd42:1::1", 53))
                        return client.recvfrom(512)[0].decode()
                    except OSError:
                        return None

            try:
                if os.read(ready_read, 1) != b"R":
                    raise RuntimeError("The resolver namespace did not start")
                ip("link", "set", "dnspeer0", "netns", str(peer))
                ip("link", "set", "uplinkpeer0", "netns", str(peer))
                os.write(start_write, b"S")
                if os.read(ready_read, 1) != b"S":
                    raise RuntimeError("The resolver did not start")
                ip("route", "add", "77.88.8.8/32", "via", "192.168.1.1", "dev", "uplink0")
                owner = NftDnsRedirectLifecycleTest.owner
                helper.apply_nft_dns_redirect(["10.77.0.53"], tunnel_ipv6=False, owner=owner, interface_name="ozero42")
                # Only this fork reads the static resolver file. Never change host DNS.
                with tempfile.NamedTemporaryFile() as resolver:
                    resolver.write(b"nameserver 192.168.1.1\n")
                    resolver.flush()
                    helper.RESOLV_CONF = resolver.name
                    direct = {"dns": {"servers": [
                        {"type": "fakeip", "tag": "fake"},
                        {"type": "udp", "tag": "engine", "server": "77.88.8.8",
                         "server_port": 53, "detour": "engine"},
                        {"type": "udp", "tag": "ozero-direct-dns", "server": "77.88.8.8", "server_port": 53},
                    ]}}
                    helper.materialize_policy_direct_mark(direct)
                    server = direct["dns"]["servers"][2]
                    if ((server["type"], server["server_port"], server["routing_mark"]) != ("udp", 53, helper.FWMARK)
                            or "routing_mark" in direct["dns"]["servers"][1]):
                        raise RuntimeError("Built-in Direct DNS transport changed")
                redirected = query(b"one")
                marked = query(b"marked", helper.FWMARK)
                direct_query = query(b"direct", server["routing_mark"], server["server"])
                unmarked_direct = query(b"foreign", 0, "77.88.8.8")
                other_mark = query(b"other-mark", helper.WARP_RELAY_FWMARK, "77.88.8.8")
                ipv6_leaked = ipv6_dns_on_uplink()
                present = helper.nft_dns_redirect_present()
                helper.remove_nft_dns_redirect(owner)
                helper.remove_nft_dns_redirect(owner)
                removed = not helper.nft_dns_redirect_present()
                after = query(b"two")
                ipv6_restored = ipv6_dns_on_uplink()
                return {"ok": True, "redirected": list(redirected), "marked": list(marked),
                        "direct": list(direct_query), "unmarked_direct": list(unmarked_direct),
                        "other_mark": list(other_mark), "present": present, "removed": removed,
                        "after": list(after), "ipv6_leaked": ipv6_leaked, "ipv6_restored": ipv6_restored}
            finally:
                os.close(ready_read)
                os.close(start_write)
                try:
                    os.kill(peer, signal.SIGTERM)
                except ProcessLookupError:
                    pass
                os.waitpid(peer, 0)

        result = self._in_netns(body)
        self.assertTrue(result.get("ok"), result)
        self.assertEqual(["tunnel:one", "192.168.1.1"], result["redirected"])
        self.assertEqual(["tunnel:marked", "192.168.1.1"], result["marked"], result)
        self.assertEqual(["direct:direct", "77.88.8.8"], result["direct"], result)
        self.assertEqual(["tunnel:foreign", "77.88.8.8"], result["unmarked_direct"], result)
        self.assertEqual(["tunnel:other-mark", "77.88.8.8"], result["other_mark"], result)
        self.assertTrue(result["present"])
        self.assertTrue(result["removed"])
        self.assertEqual(["uplink:two", "192.168.1.1"], result["after"], result)
        self.assertIsNone(result["ipv6_leaked"], result)
        self.assertEqual("uplink:six", result["ipv6_restored"], result)


if __name__ == "__main__":
    unittest.main()
