import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import smoke_linux_deb_replay as replay


class LinuxDebReplayTest(unittest.TestCase):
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
                {"name": "second", "status": "failed", "details": "expected marker missing"},
            ]

            self.assertFalse(instance.write_summary())
            result = json.loads((output / "summary.json").read_text(encoding="utf-8"))

        self.assertEqual((result["passed"], result["failed"]), (1, 1))
        self.assertTrue(any("Full Karing UI integration" in item for item in result["scope"]))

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
                    side_effect=lambda log, *, policy_conflict: later.append("policy" if policy_conflict else "clean")
                    or "launcher stage completed",
                ),
            ):
                self.assertFalse(instance.run())

        self.assertEqual(later, ["managed", "policy", "clean"])
        self.assertEqual(
            [result["status"] for result in instance.results],
            ["failed", "passed", "passed", "passed"],
        )

    def _write_log(self, line):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        path = Path(temporary.name) / "desktop.log"
        path.write_text(line + "\n", encoding="utf-8")
        return path


if __name__ == "__main__":
    unittest.main()
