import argparse
from contextlib import ExitStack, nullcontext
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch, call
from types import SimpleNamespace

import acceptance_linux_deb as acceptance


class AcceptanceContractTest(unittest.TestCase):
    def private_resolver(self, stack):
        resolver = SimpleNamespace(pid=123)
        stack.enter_context(patch.object(acceptance, "isolated_resolver", return_value=nullcontext(resolver)))
        return resolver

    def test_route_snapshot_ignores_dump_order_but_preserves_rules_and_duplicates(self):
        replay = acceptance.replay
        routes = [{"dst": "default", "dev": "lab0"}, {"dst": "2001:db8::/64", "dev": "lab0"}]
        table52 = [{"dst": "100.64.0.0/10", "dev": "tailscale0"}]
        rules = [{"priority": 0}, {"priority": 9000}]

        def snapshot(route_entries, rule_entries, table52_entries):
            def query(namespace, *arguments):
                self.assertEqual(namespace, "isolated")
                return json.dumps(rule_entries if "rule" in arguments else route_entries)

            with patch.object(replay, "managed_ip", side_effect=query):
                with patch.object(replay, "managed_route_table", return_value=table52_entries):
                    return replay.routing_policy_snapshot("isolated")

        baseline = snapshot(routes, rules, table52)
        self.assertEqual(baseline, snapshot(list(reversed(routes)), rules, table52))
        self.assertNotEqual(baseline, snapshot(routes + routes[:1], rules, table52))
        self.assertNotEqual(baseline, snapshot(routes, list(reversed(rules)), table52))
        self.assertNotEqual(baseline, snapshot(routes, rules, table52 + table52[:1]))
        self.assertNotEqual(baseline, snapshot([{"dst": "default", "dev": "other"}] + routes[1:], rules, table52))

    def test_sha_requires_full_lowercase_hex(self):
        self.assertEqual(acceptance.sha_argument("a" * 40), "a" * 40)
        for value in ("a" * 39, "A" * 40, "g" * 40, "a" * 40 + "\n"):
            with self.assertRaises(argparse.ArgumentTypeError):
                acceptance.sha_argument(value)

    def test_cli_reports_retry_and_resolver_failures_on_the_affected_scenarios(self):
        def exercise(_launcher, _owner, _root, fixture, _steps, _retry_steps, progress):
            if fixture == "effective-ipv4":
                progress["phase"] = "retry-restore"
                raise RuntimeError("private detail")
            if fixture == "effective-ipv6":
                progress["phase"] = "resolver-setup"
                raise RuntimeError("private detail")

        with tempfile.TemporaryDirectory() as directory, ExitStack() as stack:
            root = Path(directory)
            launcher = root / "launcher"
            launcher.touch(mode=0o700)
            sha = "a" * 40
            argv = ["acceptance", "--launcher", str(launcher), "--output-dir", str(root),
                    "--sha", sha, "--cycles", "4"]
            stack.enter_context(patch.object(acceptance.sys, "argv", argv))
            stack.enter_context(patch.object(acceptance.shutil, "which", return_value="/tool"))
            stack.enter_context(patch.object(acceptance, "package_owner", return_value=object()))
            stack.enter_context(patch.object(acceptance, "exercise", side_effect=exercise))
            printed = stack.enter_context(patch("builtins.print"))
            self.assertEqual(acceptance.main(), 1)
            report = json.loads((root / "linux-deb-acceptance.json").read_text())

        self.assertEqual((report["schemaVersion"], report["sha"], report["mode"], report["status"]),
                         (1, sha, "installed-deb", "failed"))
        scenarios = report["scenarios"]
        self.assertEqual([(item["name"], item["status"]) for item in scenarios], [
            ("sing-box-lifecycle", "passed"), ("sing-box-lifecycle", "passed"),
            ("ipv4-policy-refusal", "passed"), ("sing-box-retry-ipv4", "failed"),
            ("ipv6-policy-refusal", "failed"), ("sing-box-retry-ipv6", "failed"),
        ])
        self.assertEqual([item.get("iteration") for item in scenarios], [1, 2, None, None, None, None])
        self.assertEqual(scenarios[3]["steps"], [
            {"name": "scenario-failure", "status": "failed", "phase": "retry-restore", "reason": "other"},
        ])
        self.assertEqual(scenarios[4]["steps"], [
            {"name": "scenario-failure", "status": "failed", "phase": "resolver-setup",
             "reason": "resolver-setup-failed"},
        ])
        self.assertEqual(scenarios[5]["steps"], [])
        self.assertIn(call("sing-box-retry-ipv4: retry-restore/other", flush=True), printed.call_args_list)
        self.assertIn(call("ipv6-policy-refusal: resolver-setup/resolver-setup-failed", flush=True),
                      printed.call_args_list)

    def test_refusal_and_retry_share_namespace_and_home(self):
        owner = SimpleNamespace(pw_name="runner")
        with tempfile.TemporaryDirectory() as directory, ExitStack() as stack:
            resolver = self.private_resolver(stack)
            stack.enter_context(patch.object(acceptance.os, "geteuid", return_value=1000))
            stack.enter_context(patch.object(acceptance, "resolver_snapshot", return_value="dns"))
            stack.enter_context(patch.object(acceptance, "namespace_resources", return_value="links"))
            stack.enter_context(patch.object(acceptance, "verify_restored"))
            stack.enter_context(patch.object(acceptance, "remove_policy_fixture"))
            stack.enter_context(patch.object(acceptance.replay, "lease_snapshot", return_value=set()))
            stack.enter_context(patch.object(acceptance.replay, "create_namespace", return_value="isolated"))
            stack.enter_context(patch.object(acceptance.replay, "setup_loopback_namespace"))
            stack.enter_context(patch.object(acceptance.replay, "routing_policy_snapshot", return_value="routes"))
            stack.enter_context(patch.object(acceptance.replay, "install_policy_fixture"))
            cleanup = stack.enter_context(patch.object(acceptance.replay, "cleanup_namespace"))
            phase = stack.enter_context(patch.object(acceptance, "run_phase"))
            root = Path(directory)
            refusal_steps, retry_steps = [], []
            progress = {}
            acceptance.exercise(Path("/launcher"), owner, root, "effective-ipv6", refusal_steps, retry_steps, progress)
            home = root / "home"
            self.assertEqual(phase.call_args_list, [
                call("isolated", Path("/launcher"), owner, home, "effective-ipv6", refusal_steps, resolver),
                call("isolated", Path("/launcher"), owner, home, None, retry_steps, resolver),
            ])
            self.assertIn({"name": "routing-interfaces-ports-processes-restored", "status": "passed"}, refusal_steps)
            self.assertIn({"name": "resolver-and-leases-restored", "status": "passed"}, refusal_steps)
            self.assertIn({"name": "fixture-removed", "status": "passed"}, refusal_steps)
            self.assertIn({"name": "same-namespace-home-restored", "status": "passed"}, retry_steps)
            cleanup.assert_called_once_with("isolated")

    def test_failure_still_cleans_namespace_and_never_retries(self):
        owner = SimpleNamespace(pw_name="runner")
        with tempfile.TemporaryDirectory() as directory, ExitStack() as stack:
            self.private_resolver(stack)
            stack.enter_context(patch.object(acceptance.os, "geteuid", return_value=1000))
            stack.enter_context(patch.object(acceptance, "resolver_snapshot", return_value="dns"))
            stack.enter_context(patch.object(acceptance, "namespace_resources", return_value="links"))
            stack.enter_context(patch.object(acceptance.replay, "lease_snapshot", return_value=set()))
            stack.enter_context(patch.object(acceptance.replay, "create_namespace", return_value="isolated"))
            stack.enter_context(patch.object(acceptance.replay, "setup_loopback_namespace"))
            stack.enter_context(patch.object(acceptance.replay, "routing_policy_snapshot", return_value="routes"))
            stack.enter_context(patch.object(acceptance.replay, "install_policy_fixture"))
            cleanup = stack.enter_context(patch.object(acceptance.replay, "cleanup_namespace"))
            phase = stack.enter_context(patch.object(acceptance, "run_phase", side_effect=RuntimeError))
            with self.assertRaises(RuntimeError):
                acceptance.exercise(Path("/launcher"), owner, Path(directory), "effective-ipv4", [], [], {})
            cleanup.assert_called_once_with("isolated")
            self.assertEqual(phase.call_count, 1)

    def test_failure_diagnostics_are_fixed_labels(self):
        self.assertEqual(acceptance.failure_reason(RuntimeError("Installed app did not capture /private/path")),
                         "diagnostic-missing")
        self.assertEqual(acceptance.failure_reason(RuntimeError("secret=private")), "other")

    def test_disconnect_diagnostics_never_publish_raw_cleanup_failure(self):
        output = "\n".join((
            "OZERO_INSTALLED_LINUX_VPN_STAGE=dns-tcp-through-tunnel-verified",
            "OZERO_INSTALLED_LINUX_VPN_STAGE=disconnect-failed",
            "OZERO_INSTALLED_VPN_CODE DNS_REDIRECT_FAILED",
            "OZERO_INSTALLED_VPN_STOP_KIND io",
            "OZERO_INSTALLED_VPN_STOP_KIND io private-path=/tmp/secret",
        ))
        self.assertEqual(
            acceptance.lifecycle_failure_diagnostics(1, output),
            "exit=nonzero marker=missing stage=disconnect-failed code=DNS_REDIRECT_FAILED stop-kind=io",
        )

    def test_lifecycle_diagnostics_reveal_only_allowlisted_stages(self):
        output = "\n".join((
            "secret=private",
            "OZERO_INSTALLED_LINUX_VPN_STAGE=connect-started",
            "OZERO_INSTALLED_LINUX_VPN_STAGE=private-path",
            "OZERO_INSTALLED_LINUX_VPN_STAGE=connect-failed",
            "OZERO_INSTALLED_LINUX_VPN_STAGE=connect-failed secret=private",
        ))
        self.assertEqual(acceptance.lifecycle_failure_diagnostics(1, output),
                         "exit=nonzero marker=missing stage=connect-failed code=unavailable")
        self.assertEqual(acceptance.lifecycle_failure_diagnostics(0, acceptance.replay.VPN_MARKER),
                         "exit=zero marker=present stage=unavailable code=unavailable")
        self.assertEqual(acceptance.lifecycle_failure_diagnostics(1, "OZERO_INSTALLED_LINUX_VPN_STAGE=secret"),
                         "exit=nonzero marker=missing stage=unavailable code=unavailable")
        for category in ("links", "ipv4-routes", "ipv6-routes", "ipv4-rules", "ipv6-rules"):
            stage = f"network-mismatch-{category}"
            with self.subTest(stage=stage):
                self.assertEqual(
                    acceptance.lifecycle_failure_diagnostics(1, f"OZERO_INSTALLED_LINUX_VPN_STAGE={stage}"),
                    f"exit=nonzero marker=missing stage={stage} code=unavailable",
                )
                self.assertEqual(
                    acceptance.lifecycle_failure_diagnostics(
                        1, f"OZERO_INSTALLED_LINUX_VPN_STAGE={stage} secret=private"
                    ),
                    "exit=nonzero marker=missing stage=unavailable code=unavailable",
                )
        self.assertEqual(
            acceptance.lifecycle_failure_diagnostics(1, "OZERO_INSTALLED_VPN_CODE STATE_UNAVAILABLE"),
            "exit=nonzero marker=missing stage=unavailable code=STATE_UNAVAILABLE",
        )
        self.assertEqual(
            acceptance.lifecycle_failure_diagnostics(1, "OZERO_INSTALLED_VPN_CODE STATE_UNAVAILABLE secret=private"),
            "exit=nonzero marker=missing stage=unavailable code=unavailable",
        )

    def test_resolver_failure_exposes_only_a_fixed_category_from_the_helper_marker(self):
        code = "OZERO_INSTALLED_VPN_CODE RESOLVER_UNAVAILABLE"
        prefix = "OZERO_INSTALLED_LINUX_HELPER_DIAGNOSTIC="
        expected = "exit=nonzero marker=missing stage=unavailable code=RESOLVER_UNAVAILABLE resolver="
        cases = (
            (prefix + "DNS route state could not be inspected: resolvectl returned invalid JSON private.example",
             "invalid-json"),
            (prefix + "Resolver activation retry failed: systemd-resolved/D-Bus timed out on private.example",
             "activation-retry"),
            ("unrelated output says invalid JSON private.example", "unclassified"),
            (prefix + "private.example", "unclassified"),
            (prefix + "failed (resolver status unavailable: device-missing), private.example", "device-missing"),
            (prefix + "failed (resolver status unavailable: global-query), private.example", "global-query"),
            (prefix + "failed (resolver status unavailable: private.example)", "command-failed"),
        )
        for detail, category in cases:
            with self.subTest(category=category):
                self.assertEqual(acceptance.lifecycle_failure_diagnostics(1, code + "\n" + detail), expected + category)

    def test_failed_resolver_operation_names_only_fixed_command_without_private_arguments(self):
        prefix = "OZERO_INSTALLED_LINUX_HELPER_DIAGNOSTIC=DNS: resolvectl "
        for command, label in (
            ("--json=short status", "inspect-json"), ("status", "inspect-text"), ("dns", "apply-dns"),
            ("domain", "apply-domain"), ("default-route", "apply-default"), ("revert", "restore-link"),
        ):
            detail = prefix + command + " exited with status 1 (resolver status unavailable), private.example"
            result = acceptance.lifecycle_failure_diagnostics(1, "OZERO_INSTALLED_VPN_CODE RESOLVER_UNAVAILABLE\n" + detail)
            self.assertTrue(result.endswith("resolver=command-failed resolver-op=" + label), result)
            self.assertNotIn("private", result)
        self.assertIsNone(acceptance.resolver_failed_operation(prefix + "dns private.example exited with status 1"))
        self.assertIsNone(acceptance.resolver_failed_operation("other diagnostic: resolvectl dns exited with status 1"))

    def test_post_failure_resolver_probe_is_read_only_and_does_not_publish_private_data(self):
        private = b"Failed to get link data on private.example: No such device secret=secret"
        results = [
            SimpleNamespace(returncode=1, stderr=private),
            SimpleNamespace(returncode=0, stderr=private),
            SimpleNamespace(returncode=1, stderr=b"private.example"),
            acceptance.subprocess.TimeoutExpired("resolvectl", 5),
            OSError("private.example"),
        ]
        with patch.object(acceptance.subprocess, "run", side_effect=results) as run:
            self.assertEqual(acceptance.resolver_status_probe("my-ns"), "device-missing")
            self.assertEqual(acceptance.resolver_status_probe(), "ok")
            self.assertEqual(acceptance.resolver_status_probe(), "unclassified")
            self.assertEqual(acceptance.resolver_status_probe(), "probe-timeout")
            self.assertEqual(acceptance.resolver_status_probe(), "probe-unavailable")
        expected = ["/usr/bin/env", "LC_ALL=C", "/usr/bin/resolvectl", "status"]
        self.assertEqual(run.call_args_list[0].args[0], acceptance.replay.sudo(
            acceptance.replay.IP, "netns", "exec", "my-ns", *expected))
        self.assertEqual(run.call_args_list[1].args[0], acceptance.replay.sudo(*expected))
        for invocation in run.call_args_list:
            self.assertEqual(invocation.kwargs["stdout"], acceptance.subprocess.DEVNULL)
            self.assertEqual(invocation.kwargs["timeout"], 5)

    def test_retry_failure_is_separate_from_refusal_evidence(self):
        owner = SimpleNamespace(pw_name="runner")
        with tempfile.TemporaryDirectory() as directory, ExitStack() as stack:
            self.private_resolver(stack)
            stack.enter_context(patch.object(acceptance.os, "geteuid", return_value=1000))
            stack.enter_context(patch.object(acceptance, "resolver_snapshot", return_value="dns"))
            stack.enter_context(patch.object(acceptance, "namespace_resources", return_value="links"))
            stack.enter_context(patch.object(acceptance, "verify_restored"))
            stack.enter_context(patch.object(acceptance, "remove_policy_fixture"))
            stack.enter_context(patch.object(acceptance.replay, "lease_snapshot", return_value=set()))
            stack.enter_context(patch.object(acceptance.replay, "create_namespace", return_value="isolated"))
            stack.enter_context(patch.object(acceptance.replay, "setup_loopback_namespace"))
            stack.enter_context(patch.object(acceptance.replay, "routing_policy_snapshot", return_value="routes"))
            stack.enter_context(patch.object(acceptance.replay, "install_policy_fixture"))
            cleanup = stack.enter_context(patch.object(acceptance.replay, "cleanup_namespace"))
            stack.enter_context(patch.object(acceptance, "run_phase", side_effect=[None, RuntimeError("failed")]))
            steps, retry, progress = [], [], {}
            with self.assertRaises(RuntimeError):
                acceptance.exercise(Path("/launcher"), owner, Path(directory), "effective-ipv4", steps, retry, progress)
            self.assertEqual(progress["phase"], "retry-lifecycle")
            self.assertIn({"name": "fixture-removed", "status": "passed"}, steps)
            self.assertEqual(retry, [])
            cleanup.assert_called_once_with("isolated")


if __name__ == "__main__":
    unittest.main()
