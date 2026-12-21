import inspect
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import smoke_linux_deb_replay as replay


class LinuxDebReplayTest(unittest.TestCase):
    def test_managed_route_plan_requires_explicit_handover_consent(self):
        declined = replay.managed_route_plan(consent=False)
        accepted = replay.managed_route_plan(consent=True)

        self.assertIs(declined["consentHandover"], False)
        self.assertIs(accepted["consentHandover"], True)
        for plan in (declined, accepted):
            self.assertEqual(plan["mode"], "routes")
            self.assertEqual(plan["dnsServers"], ["192.0.2.53"])
            self.assertEqual(plan["tunnelRoutes"], ["198.18.0.0/15"])

    def test_managed_handover_rejects_decline_and_requires_typed_dns_failure(self):
        replay.assert_handover_declined({"ok": False, "error_code": "ROUTE_CONFLICT"})
        replay.assert_dns_handover_failure({"ok": False, "error_code": "RESOLVER_UNAVAILABLE"})

        with self.assertRaisesRegex(RuntimeError, "did not return ROUTE_CONFLICT"):
            replay.assert_handover_declined({"ok": True})
        with self.assertRaisesRegex(RuntimeError, "did not return RESOLVER_UNAVAILABLE"):
            replay.assert_dns_handover_failure({"ok": False, "error_code": "HELPER_FAILED"})

    def test_managed_broker_uses_private_resolver_fixture(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            shim = root / "resolvectl"
            with (
                mock.patch.object(replay.subprocess, "Popen") as popen,
                mock.patch.object(replay.helper_smoke, "BrokerProcess") as broker_type,
            ):
                broker_type.return_value.read_frame.side_effect = [
                    {"event": "authorized", "version": 1, "uid": 1000},
                    {"event": "ready", "version": 1, "uid": 1000},
                ]
                replay.start_managed_broker("test-ns", 1000, shim, root / "overlay", root / "stderr")
            command = popen.call_args.args[0]

        self.assertIn("--mount", command)
        self.assertIn("--propagation", command)
        self.assertEqual(command[command.index("--propagation") + 1], "private")
        script_index = command.index("-c") + 1
        script = command[script_index]
        self.assertIn(replay.helper_smoke.RESOLVER_MOUNT_SCRIPT, script)
        self.assertIn('mount -n --bind "$3" /etc/resolv.conf', script)
        self.assertIn('mount -n --bind "$1" /usr/bin/resolvectl', script)
        self.assertEqual(command[script_index + 2:script_index + 6], [
            str(shim), replay.helper_smoke.HELPER, str(root / "stub-resolv.conf"), str(root / "overlay"),
        ])

    def test_dns_handover_failure_checks_resolver_log_not_nmcli_log(self):
        resolver_calls = [
            ["dns", "ozero-fptn", "192.0.2.53"],
            ["domain", "ozero-fptn", "~."],
            ["revert", "ozero-fptn"],
        ]
        replay.assert_dns_rollback_calls(resolver_calls)
        with self.assertRaisesRegex(RuntimeError, "did not apply, fail, and revert"):
            replay.assert_dns_rollback_calls([["connection", "down", "uuid", replay.MANAGED_UUID]])
        with self.assertRaisesRegex(RuntimeError, "did not revert resolver settings"):
            replay.assert_dns_rollback_calls(list(reversed(resolver_calls)))

    def test_installed_managed_handover_decline_failure_and_retry_are_ordered(self):
        source = inspect.getsource(replay.Replay.managed_handover)
        stages = (
            "managed_route_plan(consent=False)",
            "assert_handover_declined(declined)",
            "fail_domain.touch()",
            "managed_route_plan(consent=True)",
            "assert_dns_handover_failure(failed)",
            "fail_domain.unlink()",
            "Clean retry did not connect after managed handover DNS rollback",
            "managed VPN fixture was not restored after Ozero stopped",
        )
        positions = [source.index(stage) for stage in stages]
        self.assertEqual(positions, sorted(positions))
        self.assertIn('self.record("app-vpn-lifecycle"', inspect.getsource(replay.Replay.run))

    def test_benign_and_ipv6_effective_rpdb_fixtures_are_isolated_and_precise(self):
        with mock.patch.object(replay, "run_privileged") as run_privileged:
            replay.install_policy_fixture("test-ns", "harmless-empty-and-nop")
        commands = [call.args for call in run_privileged.call_args_list]
        prefix = (replay.IP, "netns", "exec", "test-ns", replay.IP)
        for family in ("-4", "-6"):
            self.assertIn(prefix + (family, "rule", "add", "priority", "9000", "table", "2022"), commands)
            self.assertIn(prefix + (family, "rule", "add", "priority", "9010", "nop"), commands)

        with mock.patch.object(replay, "run_privileged") as run_privileged:
            replay.install_policy_fixture("test-ns", "effective-ipv6")
        commands = [call.args for call in run_privileged.call_args_list]
        self.assertEqual(len(commands), 2)
        self.assertIn(prefix + ("-6", "rule", "add", "priority", "9000", "table", "2022"), commands)
        self.assertIn(
            prefix + ("-6", "route", "add", "2001:db8:ffff::/48", "dev", "lo", "table", "2022"),
            commands,
        )

    def test_policy_refusal_requires_helper_diagnostic_and_persistent_typed_error(self):
        output = "\n".join((
            "OZERO_INSTALLED_LINUX_VPN_STAGE=helper-diagnostic-captured",
            replay.POLICY_CODE_MARKER,
            replay.EXPECTED_POLICY_DIAGNOSTIC,
        ))
        raw_error = "2026-01-01 ERROR [Singbox] " + replay.EXPECTED_POLICY_LOG_MESSAGE

        replay.assess_policy_refusal(1, output, [raw_error])
        with self.assertRaisesRegex(RuntimeError, "explicit ROUTING_POLICY_UNVERIFIED code marker"):
            replay.assess_policy_refusal(1, output.replace(replay.POLICY_CODE_MARKER + "\n", ""), [raw_error])
        with self.assertRaisesRegex(RuntimeError, "known localized policy refusal as an ERROR log"):
            replay.assess_policy_refusal(1, output, [])
        ipv6_detail = "No active tunnel was identified for IPv6 priority 9000"
        with self.assertRaisesRegex(RuntimeError, "expected IPv6 effective lookup"):
            replay.assess_policy_refusal(1, output, [raw_error], expected_detail=ipv6_detail)
        replay.assess_policy_refusal(
            1,
            output + "\n" + ipv6_detail,
            [raw_error],
            expected_detail=ipv6_detail,
        )

    def test_localized_policy_error_is_expected_only_with_explicit_code_marker(self):
        line = "2026-01-01 ERROR [Singbox] " + replay.EXPECTED_POLICY_LOG_MESSAGE

        self.assertEqual(replay.classify_policy_errors([line]), [("unexpected", line)])
        self.assertEqual(
            replay.classify_policy_errors([line], typed_policy_marker=True),
            [("expected_policy_refusal", line)],
        )

    def test_app_rpdb_scenarios_are_separate_from_independent_clean_traffic(self):
        source = inspect.getsource(replay.Replay.run)
        names = (
            '"app-harmless-policy-traffic"',
            '"app-ipv6-effective-policy-refusal"',
            '"app-vpn-lifecycle"',
        )
        positions = [source.index(name) for name in names]
        self.assertEqual(positions, sorted(positions))

    def test_sanitized_output_redacts_paths_and_disables_workflow_commands(self):
        value = replay.sanitized(
            "::error::token=private\n/run/user/1000/ozero",
            (("/run/user/1000", "<runtime>"),),
        )

        self.assertEqual(value, "CHILD_OUTPUT ::error::token=<redacted>\n<runtime>/ozero")

    def test_policy_error_classifier_accepts_only_expected_helper_failure_group(self):
        lines = [
            "2026-01-01 ERROR [LinuxHelper] Linux helper reported a failed operation",
            "2026-01-01 ERROR [LinuxHelper] failure: LinuxHelperBrokerException: "
            + replay.EXPECTED_POLICY_DIAGNOSTIC,
            "2026-01-01 ERROR [LinuxHelper]   at ru.ozero.helper.start(helper.py:42)",
            "2026-01-01 ERROR [Singbox] unexpected native engine failure",
        ]

        self.assertEqual(
            replay.classify_policy_errors(lines),
            [
                ("expected_policy_refusal", lines[0]),
                ("expected_policy_refusal", lines[1]),
                ("expected_policy_refusal", lines[2]),
                ("unexpected", lines[3]),
            ],
        )

    def test_policy_refusal_reports_lost_typed_code_explicitly(self):
        output = "\n".join((
            "OZERO_INSTALLED_LINUX_VPN_STAGE=helper-diagnostic-captured",
            replay.POLICY_CODE_MARKER,
            replay.EXPECTED_POLICY_DIAGNOSTIC,
        ))
        lines = [
            "2026-01-01 ERROR [Installed Linux VPN smoke] "
            "failure: outcome=Failed(cleanupComplete=true,errorCode=null)",
        ]

        with self.assertRaisesRegex(
            RuntimeError,
            "Expected ROUTING_POLICY_UNVERIFIED helper refusal reached the app, "
            "but the app surfaced errorCode=null; the typed code was lost",
        ):
            replay.assess_policy_refusal(1, output, lines)

    def test_native_singbox_error_is_reported_as_expected_loopback_baseline(self):
        wrapped = "WARN [sing-box] [31mERROR [0m[0000] network: missing default interface"
        lines = replay.classify_logged_errors([wrapped])

        self.assertEqual(lines, [("expected_loopback_baseline", wrapped)])
        self.assertEqual(replay.error_lines([self._write_log(wrapped)]), [wrapped])

    def test_summary_lists_scope_and_aggregates_failed_scenarios(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            launcher = root / "launcher"
            launcher.write_text("#!/bin/sh\n", encoding="utf-8")
            launcher.chmod(0o755)
            output = root / "output"
            instance = replay.Replay(launcher, output)
            instance.results = [
                {"name": "first", "status": "passed", "details": "done"},
                {"name": "app-harmless-policy-traffic", "status": "passed", "details": "done"},
                {
                    "name": "app-ipv6-effective-policy-refusal",
                    "status": "failed",
                    "details": "expected marker missing",
                },
            ]

            self.assertFalse(instance.write_summary())
            result = json.loads((output / "summary.json").read_text(encoding="utf-8"))

        self.assertEqual((result["passed"], result["failed"]), (2, 1))
        self.assertTrue(any("Full Karing UI integration" in item for item in result["scope"]))
        self.assertIn("app-harmless-policy-traffic", {entry["name"] for entry in result["scenarios"]})
        self.assertIn("app-ipv6-effective-policy-refusal", {entry["name"] for entry in result["scenarios"]})

    def test_failed_scenario_does_not_skip_later_replays(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            launcher = root / "launcher"
            launcher.write_text("#!/bin/sh\n", encoding="utf-8")
            launcher.chmod(0o755)
            instance = replay.Replay(launcher, root / "output")
            later = []

            with (
                mock.patch.object(replay, "lease_snapshot", return_value=set()),
                mock.patch.object(instance, "helper_cleanup", side_effect=RuntimeError("fixture failure")),
                mock.patch.object(
                    instance,
                    "managed_handover",
                    side_effect=lambda log: later.append("managed") or "managed handover completed",
                ),
                mock.patch.object(
                    instance,
                    "launcher_stage",
                    side_effect=lambda log, *, policy_fixture=None: later.append(policy_fixture or "clean")
                    or "launcher stage completed",
                ),
            ):
                self.assertFalse(instance.run())

        self.assertEqual(
            later,
            ["managed", "effective-ipv4", "harmless-empty-and-nop", "effective-ipv6", "clean"],
        )
        self.assertEqual(
            [result["status"] for result in instance.results],
            ["failed", "passed", "passed", "passed", "passed", "passed"],
        )

    def _write_log(self, line):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        path = Path(temporary.name) / "desktop.log"
        path.write_text(line + "\n", encoding="utf-8")
        return path


if __name__ == "__main__":
    unittest.main()
