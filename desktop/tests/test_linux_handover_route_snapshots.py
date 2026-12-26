import contextlib
import importlib.util
import io
from pathlib import Path
import runpy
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
    def test_private_handover_script_tree_has_all_transitive_imports(self):
        with tempfile.TemporaryDirectory() as temporary:
            destination = Path(temporary) / "staged"
            handover.stage_handover_scripts(destination)
            self.assertTrue(callable(runpy.run_path(str(destination / SCRIPT.name))["exercise"]))
            # The original isolated copy omitted this newly mandatory import.
            (destination / "installed_linux_coverage.py").unlink()
            with self.assertRaises(FileNotFoundError):
                runpy.run_path(str(destination / SCRIPT.name))

    def test_isolated_labs_reset_inherited_signals_before_starting_children(self):
        ipv6 = runpy.run_path(str(SCRIPT.with_name("smoke_linux_deb_ipv6_block.py")))
        descriptors = list(range(len(handover.lab.NS_TYPES)))
        scenarios = (
            (handover.isolated, (1000, descriptors)),
            (handover.lab.isolated, (1000, descriptors)),
            (handover.policy.isolated, (1000, "launcher", descriptors)),
            (ipv6["isolated"], (1000, "launcher", descriptors)),
        )
        expected = [mock.call(handover.signal.SIGTERM, handover.signal.SIG_DFL),
                    mock.call(handover.signal.SIGINT, handover.signal.SIG_DFL)]
        for isolated, args in scenarios:
            output = io.StringIO()
            with self.subTest(scenario=isolated.__module__), \
                    contextlib.redirect_stdout(output), \
                    mock.patch.object(handover.os, "getpid", return_value=2), \
                    mock.patch.object(handover.signal, "signal") as reset, \
                    self.assertRaises(RuntimeError):
                isolated(*args)
            reset.assert_not_called()
            with self.subTest(scenario=isolated.__module__), \
                    contextlib.redirect_stdout(output), \
                    mock.patch.object(handover.os, "getpid", return_value=1), \
                    mock.patch.object(handover.signal, "signal") as reset, \
                    mock.patch.object(handover.os, "fstat", return_value=mock.Mock(st_ino=1)), \
                    mock.patch.object(handover.os, "stat", return_value=mock.Mock(st_ino=1)), \
                    self.assertRaises(RuntimeError):
                isolated(*args)
            reset.assert_not_called()
            with self.subTest(scenario=isolated.__module__), \
                    contextlib.redirect_stdout(output), \
                    mock.patch.object(handover.os, "getpid", return_value=1), \
                    mock.patch.object(handover.signal, "signal") as reset, \
                    mock.patch.object(handover.os, "fstat", return_value=mock.Mock(st_ino=1)), \
                    mock.patch.object(handover.os, "stat", return_value=mock.Mock(st_ino=2)), \
                    mock.patch.object(handover.os, "close"), \
                    mock.patch.object(handover.socket, "if_nameindex", side_effect=RuntimeError("stop")), \
                    self.assertRaisesRegex(RuntimeError, "stop"):
                isolated(*args)
            self.assertEqual(expected, reset.call_args_list)
            if isolated is handover.isolated:
                self.assertEqual("OZERO_HANDOVER_ERROR isolation runtime\n" * 3, output.getvalue())

    def test_teardown_timeout_kills_process_reports_fixed_code_and_continues(self):
        output = io.StringIO()
        process = mock.Mock()
        process.poll.return_value = None
        process.wait.side_effect = [subprocess.TimeoutExpired("private-address", 20), 0]
        completed = []
        with contextlib.redirect_stdout(output), self.assertRaises(subprocess.TimeoutExpired):
            with handover.fixture_stack() as stack:
                stack.callback(completed.append, "peer")
                stack.callback(handover.cleanup_check, "teardown-handler", lambda: handover.close_process(process))
        process.terminate.assert_called_once()
        process.kill.assert_called_once()
        process.stdout.close.assert_called_once()
        self.assertEqual(["peer"], completed)
        self.assertEqual(
            "OZERO_HANDOVER_CLEANUP teardown-handler\nOZERO_HANDOVER_ERROR teardown process\n",
            output.getvalue(),
        )
        forwarded = io.StringIO()
        with contextlib.redirect_stdout(forwarded):
            handover.report_diagnostics(output.getvalue() + "OZERO_HANDOVER_CLEANUP private-address\n")
        self.assertEqual(output.getvalue(), forwarded.getvalue())

    def test_teardown_handles_process_exit_race_and_closes_pipe(self):
        process = mock.Mock()
        process.poll.return_value = None
        process.terminate.side_effect = ProcessLookupError()
        handover.close_process(process)
        process.wait.assert_called_once_with(timeout=20)
        process.stdout.close.assert_called_once()

    def test_failure_in_body_does_not_claim_teardown_failed(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output), self.assertRaises(RuntimeError):
            with handover.fixture_stack():
                raise RuntimeError("private-address")
        self.assertEqual("", output.getvalue())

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

    def test_ipv6_block_lab_waits_for_both_links_and_rejects_failed_dad(self):
        ipv6 = runpy.run_path(str(SCRIPT.with_name("smoke_linux_deb_ipv6_block.py")))
        wait = ipv6["wait_lab_ipv6_ready"]
        policy = wait.__globals__["policy"]
        with (
            mock.patch.object(policy, "wait_ipv6_ready") as ready,
            mock.patch.object(policy.lab.deb, "run_ip", side_effect=["", "scope link", "", "scope link"]),
        ):
            wait("client", "server")
        self.assertEqual([mock.call("client"), mock.call("server")], ready.call_args_list)
        for responses in (("dadfailed",), ("", "")):
            with (
                self.subTest(responses=responses),
                mock.patch.object(policy, "wait_ipv6_ready"),
                mock.patch.object(policy.lab.deb, "run_ip", side_effect=responses),
                self.assertRaises(RuntimeError),
            ):
                wait("client", "server")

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
