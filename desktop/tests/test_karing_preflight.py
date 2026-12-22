import importlib.machinery
import importlib.util
import io
import json
import os
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock
import uuid


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_karing_preflight", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class KaringPreflightTest(unittest.TestCase):
    def observe(self, routes, selected, owners, routes6=(), links=None):
        if links is None:
            links = [
                {"ifname": "tun0", "flags": ["UP"], "linkinfo": {"info_kind": "tun"}},
                {"ifname": "eth0", "flags": ["UP"], "linkinfo": {"info_kind": "ether"}},
            ]

        def query(arguments):
            if arguments == ["-d", "link", "show"]:
                return links
            if arguments[1:3] == ["route", "show"]:
                return routes if arguments[0] == "-4" else list(routes6)
            if arguments[1:3] == ["rule", "show"]:
                return []
            if arguments[1:3] == ["route", "get"]:
                return [{"dev": selected.get(arguments[3], "eth0")}]
            raise AssertionError(arguments)

        with (
            mock.patch.object(helper, "query_ip_json", side_effect=query),
            mock.patch.object(helper, "tunnel_fd_owners", return_value=iter(owners)) as scan,
            mock.patch.object(helper, "karing_executable_verified", return_value=True),
        ):
            result = helper.karing_preflight_route(1000)
            return result, scan.call_count

    def test_policy_table_and_physical_ipv6(self):
        routes = [{"dev": "tun0", "table": 2022, "dst": "default"}]
        routes6 = [{"dev": "eth0", "table": "main", "dst": "default"}]
        selected = {"1.1.1.1": "tun0", "149.112.112.112": "tun0"}
        owner = (123, 0, "karingService", 42)
        self.assertEqual(({"interface": "tun0", "owner": "karing"}, 1),
                         self.observe(routes, selected, [owner], routes6))
        self.assertEqual(({}, 1), self.observe(routes, selected, [(123, 1001, "karingService", 42)]))
        self.assertEqual(({}, 1), self.observe(routes, selected, [owner, (124, 0, "other", 43)]))
        self.assertEqual(({}, 1), self.observe(routes, selected, [(123, 1000, "other", 42)]))
        self.assertEqual(({"interface": "tun0", "owner": "karing"}, 1),
                         self.observe(routes, selected, [(123, 1000, "karing", 42)]))
        self.assertEqual(({}, 1), self.observe(routes, selected, [(123, 1000, "karingServiceFake", 42)]))

    def test_no_tunnel_never_scans_processes(self):
        self.assertEqual(({}, 0), self.observe(
            [{"dev": "eth0", "dst": "default"}], {}, [],
        ))

    def test_executable_identity_is_required(self):
        owner = (123, 1000, "karingService", 42)
        with (
            mock.patch.object(helper, "selected_full_tunnel_devices", return_value={"tun0"}),
            mock.patch.object(helper, "tunnel_fd_owners", return_value=[owner]),
            mock.patch.object(helper, "karing_executable_verified", return_value=False) as verify,
        ):
            self.assertEqual({}, helper.karing_preflight_route(1000))
            verify.assert_called_once_with(owner)

    def test_executable_identity_checks_path_permissions_owner_and_start_time(self):
        owner = (123, 1000, "karingService", 42)
        regular = helper.stat.S_IFREG | 0o755
        cases = (
            ("/opt/karing/karingService", regular, 1000, 42, True),
            ("/opt/karing/karingService", regular, 0, 42, True),
            ("karingService", regular, 1000, 42, False),
            ("/opt/karing/other", regular, 1000, 42, False),
            ("/opt/karing/karingService", helper.stat.S_IFDIR | 0o755, 1000, 42, False),
            ("/opt/karing/karingService", helper.stat.S_IFREG | 0o644, 1000, 42, False),
            ("/opt/karing/karingService", helper.stat.S_IFREG | 0o775, 1000, 42, False),
            ("/opt/karing/karingService", regular, 1001, 42, False),
            ("/opt/karing/karingService", regular, 1000, 43, False),
        )
        for target, mode, uid, ticks, expected in cases:
            with (
                self.subTest(target=target, mode=mode, uid=uid, ticks=ticks),
                mock.patch.object(helper.os, "readlink", return_value=target),
                mock.patch.object(helper.os, "stat", return_value=SimpleNamespace(st_mode=mode, st_uid=uid)),
                mock.patch.object(helper, "proc_start_ticks", return_value=ticks),
            ):
                self.assertEqual(expected, helper.karing_executable_verified(owner))
        with mock.patch.object(helper.os, "readlink", side_effect=OSError):
            self.assertFalse(helper.karing_executable_verified(owner))

    def test_preflight_binds_the_selected_tun_to_the_live_executable(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            proc = root / "proc"
            process = proc / "123"
            (process / "fd").mkdir(parents=True)
            (process / "fdinfo").mkdir()
            (process / "fd/8").touch()
            (process / "fdinfo/8").write_text("pos:\t0\niff:\tforeign0\n", encoding="ascii")
            (process / "comm").write_text("karingService\n", encoding="ascii")
            uid = os.getuid()
            (process / "status").write_text(f"Uid:\t{uid}\t{uid}\t{uid}\t{uid}\n", encoding="ascii")
            (process / "stat").write_text("123 (process) " + " ".join(["S"] + ["0"] * 18 + ["42"]))
            executable = root / "karingService"
            executable.touch()
            executable.chmod(0o755)
            (process / "exe").symlink_to(executable)
            scan = helper.tunnel_fd_owners
            verify = helper.karing_executable_verified
            with (
                mock.patch.object(helper, "selected_full_tunnel_devices", return_value={"foreign0"}),
                mock.patch.object(helper, "tunnel_fd_is_device", return_value=True),
                mock.patch.object(helper, "tunnel_fd_owners", side_effect=lambda device: scan(device, str(proc))),
                mock.patch.object(helper, "karing_executable_verified", side_effect=lambda owner: verify(owner, str(proc))),
            ):
                self.assertEqual({"interface": "foreign0", "owner": "karing"}, helper.karing_preflight_route(uid))
                executable.chmod(0o775)
                self.assertEqual({}, helper.karing_preflight_route(uid))
                executable.chmod(0o755)
                (process / "fdinfo/8").write_text("iff:\tother0\n", encoding="ascii")
                self.assertEqual({}, helper.karing_preflight_route(uid))
                (process / "fdinfo/8").write_text("iff:\tforeign0\n", encoding="ascii")
                with mock.patch.object(helper, "proc_start_ticks", side_effect=[42, 42, 43]):
                    self.assertEqual({}, helper.karing_preflight_route(uid))

    def test_split_defaults_require_same_table_and_both_lookups(self):
        selected = {"1.1.1.1": "tun0", "149.112.112.112": "tun0"}
        owner = (123, 1000, "karing", 42)
        routes = [
            {"dev": "tun0", "table": 2022, "dst": "0.0.0.0/1"},
            {"dev": "tun0", "table": 2022, "dst": "128.0.0.0/1"},
        ]
        self.assertEqual(({"interface": "tun0", "owner": "karing"}, 1), self.observe(routes, selected, [owner]))
        with self.assertRaisesRegex(helper.HelperError, "route is ambiguous"):
            self.observe(routes, {"1.1.1.1": "tun0"}, [owner])
        routes[1]["table"] = 254
        self.assertEqual(({}, 0), self.observe(routes, selected, [owner]))

    def test_broker_preflight_is_read_only_and_validates_payload(self):
        output = io.StringIO()
        broker = helper.SessionBroker(1000, 1000, -1, output, error_output=io.StringIO(), persistent_recovery=False)
        request_id, lease_id = str(uuid.uuid4()), str(uuid.uuid4())
        request = {"requestId": request_id, "leaseId": lease_id, "operation": "karing-preflight", "payload": None}
        with (
            mock.patch.object(helper, "karing_preflight_route", return_value={"interface": "tun0", "owner": "karing"}),
            mock.patch.object(broker, "_track_worker", side_effect=lambda target, name: target()),
        ):
            self.assertTrue(broker._handle_request(request))
        response = json.loads(output.getvalue())
        self.assertTrue(response["ok"])
        self.assertEqual("karing", response["result"]["owner"])
        self.assertFalse(broker._leases)
        output.seek(0)
        output.truncate()
        self.assertTrue(broker._handle_request(dict(request, payload={})))
        self.assertFalse(json.loads(output.getvalue())["ok"])

        output.seek(0)
        output.truncate()
        self.assertFalse(broker._handle_request(dict(request, requestId="invalid")))
        self.assertEqual("", output.getvalue())

        with (
            mock.patch.object(helper, "karing_preflight_route", return_value={}),
            mock.patch.object(broker, "_track_worker", side_effect=lambda target, name: target()),
            mock.patch.object(broker, "_handle_start") as start,
            mock.patch.object(broker, "_handle_stop") as stop,
        ):
            self.assertTrue(broker._handle_request(request))
            response = json.loads(output.getvalue())
            self.assertTrue(response["ok"])
            self.assertEqual({}, response["result"])
            start.assert_not_called()
            stop.assert_not_called()

        output.seek(0)
        output.truncate()
        with (
            mock.patch.object(helper, "karing_preflight_route", side_effect=helper.HelperError("inspection failed")),
            mock.patch.object(broker, "_track_worker", side_effect=lambda target, name: target()),
        ):
            self.assertTrue(broker._handle_request(request))
            self.assertFalse(json.loads(output.getvalue())["ok"])


if __name__ == "__main__":
    unittest.main()
