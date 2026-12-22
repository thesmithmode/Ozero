import contextlib
import importlib.util
import io
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock


SCRIPT = Path(__file__).with_name("smoke_linux_deb_handover.py")
SPEC = importlib.util.spec_from_file_location("linux_handover_smoke", SCRIPT)
handover = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(handover)
FIXTURE_SPEC = importlib.util.spec_from_file_location(
    "linux_handover_fixture", SCRIPT.with_name("smoke_linux_handover_fixture.py")
)
fixture = importlib.util.module_from_spec(FIXTURE_SPEC)
FIXTURE_SPEC.loader.exec_module(fixture)


class HandoverRouteSnapshotTest(unittest.TestCase):
    def test_handler_build_failure_cannot_leave_a_script_fallback(self):
        with tempfile.TemporaryDirectory() as temporary, \
                mock.patch.object(handover, "ROOT", Path(temporary)), \
                mock.patch.object(handover.subprocess, "run", side_effect=subprocess.CalledProcessError(1, "cc")):
            with self.assertRaises(subprocess.CalledProcessError):
                handover.install_handler()
            self.assertFalse((Path(temporary) / "handler/karing").exists())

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

    def test_stage_reporting_validates_sequence_and_never_forwards_private_lines(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            stages = handover.report_stages(
                "private output\nOZERO_HANDOVER_STAGE competitor-active\nOZERO_HANDOVER_STAGE handover\n"
            )
        self.assertEqual(["competitor-active", "handover"], stages)
        self.assertNotIn("private", output.getvalue())
        with self.assertRaises(RuntimeError):
            handover.report_stages("OZERO_HANDOVER_STAGE handover\n")

    def test_restored_dns_only_answers_the_controlled_question(self):
        header = bytes.fromhex("123401000001000000000000")
        question = fixture.RESTORED_NAME + bytes.fromhex("00010001")
        answer = fixture.restored_dns_answer(header + question)
        self.assertEqual(bytes.fromhex("123481800001000100000000"), answer[:12])
        self.assertEqual(bytes.fromhex("c0000202"), answer[-4:])
        for query in (header, header + question[:-1], header + question[:-4] + bytes.fromhex("001c0001"),
                      header + b"\x05other\x04ozero\x04test\x00\x00\x01\x00\x01"):
            with self.subTest(query=query):
                self.assertIsNone(fixture.restored_dns_answer(query))

    def test_dns_reply_is_discarded_when_tunnel_changes_during_forwarding(self):
        query = bytes.fromhex("123401000001000000000000") + b"\x05ozero\x04test\0\x00\x01\x00\x01"
        for after in (None, fixture.INVALID_DNS_STATE, (1, 2, 4)):
            with (
                self.subTest(after=after),
                mock.patch.object(fixture, "dns_state", side_effect=[(1, 2, 3), after]),
            ):
                self.assertIsNone(fixture.answer_dns_query(query, Path("unused"), lambda _: query))
        with mock.patch.object(fixture, "dns_state", side_effect=[(1, 2, 3), (1, 2, 3)]):
            self.assertEqual(query, fixture.answer_dns_query(query, Path("unused"), lambda _: query))

    def test_dns_reply_rejects_wrong_transaction_and_unavailable_upstream(self):
        query = bytes.fromhex("123401000001000000000000") + b"\x05ozero\x04test\0\x00\x01\x00\x01"
        with mock.patch.object(fixture, "dns_state", return_value=(1, 2, 3)):
            self.assertIsNone(fixture.answer_dns_query(query, Path("unused"), lambda _: b"wrong"))
            def unavailable(_):
                raise TimeoutError()
            self.assertIsNone(fixture.answer_dns_query(query, Path("unused"), unavailable))

    def test_restored_dns_reply_is_discarded_if_tunnel_reappears(self):
        query = bytes.fromhex("123401000001000000000000") + fixture.RESTORED_NAME + bytes.fromhex("00010001")
        with mock.patch.object(fixture, "dns_state", side_effect=[None, (1, 2, 3)]):
            self.assertIsNone(fixture.answer_restored_query(query, Path("unused")))
        with mock.patch.object(fixture, "dns_state", return_value=None):
            self.assertEqual(bytes.fromhex("c0000202"), fixture.answer_restored_query(query, Path("unused"))[-4:])

    def test_traffic_diagnostics_forward_only_fixed_codes(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            handover.report_diagnostics(
                "OZERO_HANDOVER_APP_ERROR traffic-ipv6\n"
                "OZERO_HANDOVER_APP_ERROR final-owner\n"
                "OZERO_HANDOVER_APP_ERROR private-address\n"
                "OZERO_HANDOVER_APP_ERROR traffic-dns secret\n"
                "OZERO_HANDOVER_CODE DNS_REVERSE_MAPPING_INVALID\n"
                "OZERO_HANDOVER_CODE private-error\n"
                "OZERO_HANDOVER_CODE DNS_SETUP_FAILED secret\n"
            )
        self.assertEqual(
            "OZERO_HANDOVER_APP_ERROR traffic-ipv6\nOZERO_HANDOVER_APP_ERROR final-owner\n"
            "OZERO_HANDOVER_CODE DNS_REVERSE_MAPPING_INVALID\n",
            output.getvalue(),
        )
