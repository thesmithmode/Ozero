import contextlib
import importlib.util
import io
from pathlib import Path
import unittest
from unittest import mock


SCRIPT = Path(__file__).with_name("smoke_linux_deb_handover.py")
SPEC = importlib.util.spec_from_file_location("linux_handover_smoke", SCRIPT)
handover = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(handover)


class HandoverRouteSnapshotTest(unittest.TestCase):
    def test_ipv6_dad_must_finish_before_snapshot(self):
        policy = handover.policy
        with (
            mock.patch.object(policy.lab.deb, "run_ip", side_effect=["tentative", "tentative", ""]) as query,
            mock.patch.object(policy.time, "monotonic", side_effect=[0, 1, 2]),
            mock.patch.object(policy.time, "sleep") as sleep,
        ):
            policy.wait_ipv6_ready("client")
            self.assertEqual(3, query.call_count)
            query.assert_called_with("client", "-6", "addr", "show", "tentative")
            self.assertEqual(2, sleep.call_count)

    def test_ipv6_dad_timeout_fails_without_taking_snapshot(self):
        policy = handover.policy
        with (
            mock.patch.object(policy.lab.deb, "run_ip", return_value="tentative"),
            mock.patch.object(policy.time, "monotonic", side_effect=[0, 10]),
            mock.patch.object(policy.time, "sleep") as sleep,
            self.assertRaises(RuntimeError),
        ):
            policy.wait_ipv6_ready("client")
        sleep.assert_not_called()

    def test_order_does_not_change_the_snapshot_but_duplicates_do(self):
        routes = [{"dst": "default", "dev": "lab0"}, {"dst": "fe80::/64", "dev": "lab0"}]
        reordered = [{"dev": "lab0", "dst": "fe80::/64"}, {"dev": "lab0", "dst": "default"}]
        handover.require_routes_restored("v6", routes, reordered)
        with self.assertRaises(RuntimeError):
            handover.require_routes_restored("v6", routes + routes[:1], reordered)

    def test_changed_route_reports_only_fixed_codes(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output), self.assertRaises(RuntimeError):
            handover.require_routes_restored(
                "v6", [{"dst": "2001:db8::1", "dev": "private0"}],
                [{"dst": "2001:db8::2", "dev": "other0"}],
            )
        self.assertEqual(
            "OZERO_HANDOVER_CLEANUP routes-v6-missing\nOZERO_HANDOVER_CLEANUP routes-v6-extra\n",
            output.getvalue(),
        )
        forwarded = io.StringIO()
        with contextlib.redirect_stdout(forwarded):
            handover.report_diagnostics(output.getvalue() + "OZERO_HANDOVER_CLEANUP private0\n")
        self.assertEqual(output.getvalue(), forwarded.getvalue())

    def test_invalid_snapshots_and_family_are_rejected(self):
        for baseline, current in (({}, []), ([], [None]), ([1], [])):
            with self.subTest(baseline=baseline, current=current), self.assertRaises(RuntimeError):
                handover.require_routes_restored("v4", baseline, current)
        with self.assertRaises(RuntimeError):
            handover.require_routes_restored("other", [], [])
