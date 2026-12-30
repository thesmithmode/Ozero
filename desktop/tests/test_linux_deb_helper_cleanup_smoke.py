import importlib.util
from contextlib import ExitStack
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import tempfile
import subprocess
import socket
import unittest
from unittest import mock


SMOKE_PATH = Path(__file__).with_name("smoke_linux_deb_helper_cleanup.py")
SPEC = importlib.util.spec_from_file_location("linux_deb_helper_cleanup_smoke", SMOKE_PATH)
smoke = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(smoke)


class BarrierBroker:
    def __init__(self, release, response):
        self.release = release
        self.response = response
        self.calls = []

    def send_request(self, operation, lease_id, payload):
        request_id = str(len(self.calls))
        self.calls.append(("send", operation, lease_id, payload, request_id))
        return request_id

    def response_for(self, request_id, timeout):
        self.calls.append(("response", request_id, timeout))
        if self.release.exists():
            raise AssertionError("DNS release was signaled before the cancel barrier response")
        return self.response


class FakeInput:
    def __init__(self):
        self.closed = False

    def close(self):
        self.closed = True


class FakeProcess:
    def __init__(self, release, exit_code=0, required_path=None):
        self.stdin = FakeInput()
        self.release = release
        self.returncode = None
        self.exit_code = exit_code
        self.wait_timeout = None
        self.required_path = required_path

    def poll(self):
        return self.returncode

    def wait(self, timeout):
        if not self.stdin.closed or not self.release.exists():
            raise AssertionError("Broker cleanup must release DNS and close stdin before waiting")
        if self.required_path is not None and not self.required_path.exists():
            raise AssertionError("Broker cleanup ran after its temporary directory was removed")
        self.wait_timeout = timeout
        self.returncode = self.exit_code
        return self.returncode

    def kill(self):
        self.returncode = -9


class LinuxDebHelperCleanupSmokeTest(unittest.TestCase):
    def test_pre_quiescence_probe_sends_actual_payload_not_only_tcp_connect(self):
        actual_run = subprocess.run
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener, ThreadPoolExecutor(1) as executor:
            listener.bind(("127.0.0.1", 0))
            listener.listen(1)
            listener.settimeout(4)

            def receive_request():
                connection, _ = listener.accept()
                with connection:
                    connection.settimeout(2)
                    result = bytearray()
                    while b"\r\n\r\n" not in result:
                        part = connection.recv(1024)
                        if not part:
                            break
                        result.extend(part)
                    return bytes(result)

            received = executor.submit(receive_request)
            with mock.patch.object(smoke.subprocess, "run", side_effect=lambda args, **kw: actual_run(args[4:], **kw)):
                smoke.request_isolated_protected_connection("synthetic", "127.0.0.1", port=listener.getsockname()[1])
            self.assertEqual(received.result(timeout=5), b"GET /ozero-rebind-probe HTTP/1.0\r\nHost: 127.0.0.1\r\n\r\n")

    def test_restart_diagnostic_is_limited_to_the_request_after_unrelated_failures(self):
        with tempfile.TemporaryDirectory() as temporary:
            file = Path(temporary) / "broker-diagnostics.jsonl"
            file.write_text("\n".join((
                "ignored non-JSON line",
                json.dumps({"event": "diagnostic", "requestId": "restart", "message": "IPv6 route changed"}),
                json.dumps({"event": "diagnostic", "requestId": "other", "message": "unrelated"}),
            )), encoding="ascii")
            broker = smoke.BrokerProcess(None, file)
            self.assertEqual("IPv6 route changed", broker.diagnostic_for("restart"))
            self.assertEqual("No correlated diagnostic", broker.diagnostic_for("missing"))

    def test_cancel_barrier_acknowledgement_precedes_dns_release(self):
        with tempfile.TemporaryDirectory() as temporary:
            release = Path(temporary) / "release-dns"
            broker = BarrierBroker(release, {"ok": False})

            stop_request_id = smoke.cancel_pending_start(broker, "lease-id", {"mode": "routes"}, release)

            self.assertEqual("0", stop_request_id)
            self.assertEqual(
                [
                    ("send", "stop", "lease-id", None, "0"),
                    ("send", "start", "lease-id", {"mode": "routes"}, "1"),
                    ("response", "1", smoke.IPC_BARRIER_TIMEOUT_SECONDS),
                ],
                broker.calls,
            )
            self.assertTrue(release.exists())

    def test_cancel_barrier_failure_still_releases_blocked_dns(self):
        with tempfile.TemporaryDirectory() as temporary:
            release = Path(temporary) / "release-dns"
            broker = BarrierBroker(release, {"ok": True})

            with self.assertRaisesRegex(RuntimeError, "duplicate pending lease"):
                smoke.cancel_pending_start(broker, "lease-id", {"mode": "routes"}, release)

            self.assertTrue(release.exists())

    def test_broker_cleanup_releases_dns_before_eof_and_uses_extended_timeout(self):
        with tempfile.TemporaryDirectory() as temporary:
            release = Path(temporary) / "release-dns"
            process = FakeProcess(release)

            smoke.close_broker(type("Broker", (), {"process": process})(), release)

            self.assertTrue(release.exists())
            self.assertTrue(process.stdin.closed)
            self.assertEqual(smoke.BROKER_CLEANUP_TIMEOUT_SECONDS, process.wait_timeout)
            self.assertGreaterEqual(process.wait_timeout, 60)
            self.assertEqual(0, process.returncode)

    def test_exit_stack_reaps_broker_before_removing_dns_shim_directory(self):
        with ExitStack() as cleanup_stack:
            temporary = Path(cleanup_stack.enter_context(tempfile.TemporaryDirectory()))
            release = temporary / "release-dns"
            shim_state = temporary / "simulated-dns-state.json"
            shim_state.touch()
            process = FakeProcess(release, required_path=shim_state)

            smoke.register_broker_cleanup(
                cleanup_stack,
                type("Broker", (), {"process": process})(),
                release,
            )

        self.assertEqual(0, process.returncode)
        self.assertFalse(temporary.exists())

    def test_broker_cleanup_surfaces_nonzero_exit(self):
        with tempfile.TemporaryDirectory() as temporary:
            release = Path(temporary) / "release-dns"
            process = FakeProcess(release, exit_code=1)

            with self.assertRaisesRegex(RuntimeError, "incomplete cleanup"):
                smoke.close_broker(type("Broker", (), {"process": process})(), release)

            self.assertTrue(release.exists())
            self.assertTrue(process.stdin.closed)

    def test_dns_stub_bind_is_private_and_never_creates_a_dangling_link_target(self):
        with tempfile.TemporaryDirectory() as temporary:
            *_, shim = smoke.write_resolvectl_shim(Path(temporary))
            stub = shim.with_name("stub-resolv.conf")
            self.assertEqual("nameserver 127.0.0.53\n", stub.read_text())
            with mock.patch.object(smoke.subprocess, "Popen", side_effect=OSError("capture")) as launch, \
                    self.assertRaisesRegex(OSError, "capture"):
                smoke.start_broker("private", 1000, shim)
            command = launch.call_args.args[0]
            unshare = command.index("/usr/bin/unshare")
            self.assertEqual(["--mount", "--propagation", "private", "--", "/bin/sh", "-eu", "-c"],
                             command[unshare + 1:unshare + 8])
            script = command[unshare + 8]
            self.assertEqual(str(stub), command[-1])
            layer = shim.parent / "resolver-etc"
            self.assertEqual(Path("/run/systemd/resolve/stub-resolv.conf"), (layer / "resolv.conf").readlink())
            self.assertIn('case "$(readlink -f /etc/resolv.conf)"', script)
            self.assertIn('ro,lowerdir=${3%/*}/resolver-etc:/etc', script)
            self.assertIn('test -f /etc/resolv.conf; mount -n --bind "$3" /etc/resolv.conf;', script)
            self.assertNotIn(">", script)
            self.assertNotIn("touch", script)

    def test_resolvectl_shim_answers_json_dns_preflight(self):
        with tempfile.TemporaryDirectory() as temporary:
            _, _, _, _, _, _, shim = smoke.write_resolvectl_shim(Path(temporary))

            result = subprocess.run(
                [str(shim), "--json=short", "status"],
                check=True,
                capture_output=True,
                text=True,
            )

            self.assertEqual({"Interfaces": []}, json.loads(result.stdout))

    def test_resolvectl_shim_tracks_indexed_link_and_rolls_back_partial_dns(self):
        import socket

        with tempfile.TemporaryDirectory() as temporary:
            calls, _, _, _, fail_domain, state, shim = smoke.write_resolvectl_shim(Path(temporary))
            index = str(socket.if_nametoindex("lo"))

            def invoke(*arguments, check=True):
                return subprocess.run([str(shim), *arguments], check=check, capture_output=True, text=True)

            invoke("dns", index, "192.0.2.53")
            self.assertEqual(["lo", "192.0.2.53"], json.loads(state.read_text()))
            fail_domain.touch()
            self.assertNotEqual(0, invoke("domain", index, "~.", check=False).returncode)
            status = json.loads(invoke("--json=short", "status").stdout)
            self.assertEqual([{"Name": "lo", "Domains": []}], status["Interfaces"])
            fail_domain.unlink()
            invoke("domain", index, "~.")
            invoke("default-route", index, "yes")
            status = json.loads(invoke("--json=short", "status").stdout)
            self.assertEqual([{"Name": "lo", "Domains": ["~."]}], status["Interfaces"])
            metadata = state.with_suffix(".metadata")
            details = json.loads(metadata.read_text())
            metadata.write_text(json.dumps({**details, "index": int(index) + 1}))
            self.assertNotEqual(0, invoke("revert", index, check=False).returncode)
            self.assertTrue(state.exists())
            metadata.write_text(json.dumps(details))
            invoke("revert", index)
            self.assertFalse(state.exists())
            self.assertEqual({"Interfaces": []}, json.loads(invoke("--json=short", "status").stdout))
            raw = [json.loads(line) for line in calls.with_suffix(".raw.jsonl").read_text().splitlines()]
            self.assertIn(["revert", index], raw)
            self.assertIn(["revert", "lo"], smoke.read_dns_calls(calls))

    def test_resolvectl_can_expire_removed_links_without_losing_live_dns(self):
        import socket

        with tempfile.TemporaryDirectory() as temporary:
            _, _, _, _, _, state, shim = smoke.write_resolvectl_shim(Path(temporary), expire_removed_links=True)
            index = socket.if_nametoindex("lo")

            def invoke(*arguments):
                return subprocess.run([str(shim), *arguments], check=True, capture_output=True, text=True)

            invoke("dns", str(index), "192.0.2.53")
            self.assertEqual("lo", json.loads(invoke("--json=short", "status").stdout)["Interfaces"][0]["Name"])
            metadata = state.with_suffix(".metadata")
            metadata.write_text(json.dumps({"index": 2147483647}))
            self.assertEqual({"Interfaces": []}, json.loads(invoke("--json=short", "status").stdout))
            self.assertFalse(state.exists())
            self.assertFalse(metadata.exists())
            invoke("dns", str(index), "192.0.2.54")
            self.assertEqual(["lo", "192.0.2.54"], json.loads(state.read_text()))

    @mock.patch.object(smoke.subprocess, "run")
    def test_route_table_query_accepts_only_exact_missing_fib_table_response(self, run):
        for family, diagnostic in smoke.MISSING_ROUTE_TABLE_STDERR.items():
            for table in (smoke.ROUTE_TABLE, smoke.FOREIGN_ROUTE_TABLE):
                for stdout in smoke.MISSING_ROUTE_TABLE_STDOUT:
                    with self.subTest(family=family, table=table, stdout=stdout):
                        run.return_value = subprocess.CompletedProcess([], 2, stdout, diagnostic)

                        self.assertEqual([], smoke.route_table_routes("test-netns", family, table))

                        self.assertEqual(
                            [
                                smoke.IP,
                                "netns",
                                "exec",
                                "test-netns",
                                smoke.IP,
                                "-j",
                                family,
                                "route",
                                "show",
                                "table",
                                str(table),
                            ],
                            run.call_args.args[0],
                        )

        rejected = (
            (1, b"", smoke.MISSING_ROUTE_TABLE_STDERR["-4"]),
            (2, b"", b"Error: ipv4: FIB table does not exist.\\nUnexpected\\n"),
            (2, b"[]", smoke.MISSING_ROUTE_TABLE_STDERR["-4"]),
            (2, b"invalid", smoke.MISSING_ROUTE_TABLE_STDERR["-4"]),
        )
        for response in rejected:
            with self.subTest(response=response):
                run.return_value = subprocess.CompletedProcess([], *response)

                with self.assertRaisesRegex(RuntimeError, "route-table query failed"):
                    smoke.route_table_routes("test-netns", "-4", smoke.ROUTE_TABLE)

    @mock.patch.object(smoke, "route_table_routes")
    @mock.patch.object(smoke, "run_ip", return_value="[]")
    def test_conflict_snapshot_covers_foreign_and_ozero_routes_for_both_families(
        self,
        run_ip,
        route_table_routes,
    ):
        route_table_routes.side_effect = lambda _namespace, _family, table: [{"table": table}]

        state = smoke.network_policy_state("test-netns")

        self.assertEqual({"-4", "-6"}, set(state))
        self.assertEqual(
            [
                ("test-netns", family, table)
                for family in ("-4", "-6")
                for table in (smoke.FOREIGN_ROUTE_TABLE, smoke.ROUTE_TABLE)
            ],
            [call.args for call in route_table_routes.call_args_list],
        )
        self.assertEqual(2, run_ip.call_count)

    @mock.patch.object(smoke, "network_policy_state")
    def test_policy_restore_rejects_changed_rules_or_routes_for_either_family(self, snapshot):
        baseline = {
            family: {"rules": [{"priority": 32766}], "foreignRoutes": [], "ozeroRoutes": []}
            for family in ("-4", "-6")
        }
        snapshot.return_value = baseline
        smoke.assert_policy_restored("test-netns", baseline)
        for family in baseline:
            for field in ("rules", "foreignRoutes", "ozeroRoutes"):
                with self.subTest(family=family, field=field):
                    changed = {key: dict(value) for key, value in baseline.items()}
                    changed[family][field] = [{"unexpected": True}]
                    snapshot.return_value = changed
                    with self.assertRaisesRegex(RuntimeError, "routing policy"):
                        smoke.assert_policy_restored("test-netns", baseline)

    @mock.patch.object(smoke.subprocess, "run")
    def test_interface_absence_accepts_only_stat_enoent(self, run):
        run.return_value.returncode = 0
        self.assertIsNone(smoke.assert_interface_absent("test-netns", "ozero-fptn"))
        command = run.call_args.args[0]
        self.assertIn("errno.ENOENT", command[6])

        run.return_value.returncode = 2
        with self.assertRaisesRegex(RuntimeError, "Could not verify"):
            smoke.assert_interface_absent("test-netns", "ozero-fptn")

        run.return_value.returncode = 1
        with self.assertRaisesRegex(RuntimeError, "left its test TUN"):
            smoke.assert_interface_absent("test-netns", "ozero-fptn")


if __name__ == "__main__":
    unittest.main()
