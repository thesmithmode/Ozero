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
    def test_installation_receipt_requires_stable_owner_and_route(self):
        route = {"interface": "tun0", "interfaceIndex": 7, "owner": "karing"}
        owner = (123, 0, "karingService", 42)
        directory = SimpleNamespace(st_mode=helper.stat.S_IFDIR | 0o755, st_dev=4, st_ino=9)
        with (
            mock.patch.object(helper, "karing_preflight_route", return_value=route),
            mock.patch.object(helper, "tunnel_fd_owners", return_value=[owner]),
            mock.patch.object(helper, "karing_executable_verified", return_value=True),
            mock.patch.object(helper.os, "readlink", return_value="/opt/karing/karingService"),
            mock.patch.object(helper.os.path, "realpath", return_value="/opt/karing/karingService"),
            mock.patch.object(helper.os, "stat", return_value=directory),
        ):
            result = helper.karing_installation_receipt(1000)
            self.assertEqual(route, {key: result[key] for key in route})
            self.assertRegex(result["installationFingerprint"], r"^[0-9a-f]{64}$")
            self.assertNotIn("/opt", json.dumps(result))
        for changed in ((124, 0, "karingService", 42), (123, 0, "other", 42)):
            with self.subTest(changed=changed), \
                    mock.patch.object(helper, "karing_preflight_route", return_value=route), \
                    mock.patch.object(helper, "tunnel_fd_owners", side_effect=[[owner], [changed]]), \
                    mock.patch.object(helper, "karing_executable_verified", return_value=True), \
                    mock.patch.object(helper.os, "readlink", return_value="/opt/karing/karingService"), \
                    mock.patch.object(helper.os.path, "realpath", return_value="/opt/karing/karingService"), \
                    mock.patch.object(helper.os, "stat", return_value=directory):
                self.assertEqual({}, helper.karing_installation_receipt(1000))

    def test_installation_receipt_broker_operation_is_read_only(self):
        output = io.StringIO()
        broker = helper.SessionBroker(1000, 1000, -1, output, error_output=io.StringIO(), persistent_recovery=False)
        request = {"requestId": str(uuid.uuid4()), "leaseId": str(uuid.uuid4()),
                   "operation": "karing-identity", "payload": None}
        receipt = {"interface": "tun0", "interfaceIndex": 7, "owner": "karing",
                   "installationFingerprint": "a" * 64}
        with mock.patch.object(helper, "karing_installation_receipt", return_value=receipt), \
                mock.patch.object(broker, "_track_worker", side_effect=lambda target, name: target()):
            self.assertTrue(broker._handle_request(request))
        self.assertEqual(receipt, json.loads(output.getvalue())["result"])
        self.assertFalse(broker._leases)
        output.seek(0)
        output.truncate()
        self.assertTrue(broker._handle_request(dict(request, payload={})))
        self.assertFalse(json.loads(output.getvalue())["ok"])

    def test_preflight_rejects_a_replaced_or_unavailable_interface_identity(self):
        owner = (123, 1000, "karing", 42)
        for indexes in ([7, 8], [7, OSError("gone")], [OSError("gone")], [0]):
            with self.subTest(indexes=indexes), \
                    mock.patch.object(helper, "selected_full_tunnel_devices", return_value={"tun0"}), \
                    mock.patch.object(helper.socket, "if_nametoindex", side_effect=indexes), \
                    mock.patch.object(helper, "tunnel_fd_owners", return_value=[owner]), \
                    mock.patch.object(helper, "karing_executable_verified", return_value=True):
                self.assertEqual({}, helper.karing_preflight_route(1000))

    def observe(self, routes, selected, owners, routes6=(), links=None):
        if links is None:
            links = [
                {"ifname": "tun0", "flags": ["UP"], "linkinfo": {"info_kind": "tun"}},
                {"ifname": "eth0", "flags": ["UP"], "linkinfo": {"info_kind": "ether"}},
            ]

        def query(arguments):
            if arguments == ["-d", "link", "show"]:
                return links
            self.assertEqual("-N", arguments[0])
            arguments = arguments[1:]
            if arguments[1:3] == ["route", "show"]:
                return routes if arguments[0] == "-4" else list(routes6)
            if arguments[1:3] == ["rule", "show"]:
                return []
            if arguments[1:3] == ["route", "get"]:
                device = selected.get(arguments[3], "eth0")
                if device is None:
                    raise helper.UnreachableIpv6Observation("Network is unreachable")
                return [{"dev": device}]
            raise AssertionError(arguments)

        with (
            mock.patch.object(helper, "query_ip_json", side_effect=query),
            mock.patch.object(helper, "tunnel_fd_owners", return_value=iter(owners)) as scan,
            mock.patch.object(helper, "karing_executable_verified", return_value=True),
            mock.patch.object(helper.socket, "if_nametoindex", return_value=7),
        ):
            result = helper.karing_preflight_route(1000)
            return result, scan.call_count

    def test_policy_table_and_physical_ipv6(self):
        routes = [{"dev": "tun0", "table": 2022, "dst": "default"}]
        routes6 = [{"dev": "eth0", "table": "main", "dst": "default"}]
        selected = {"1.1.1.1": "tun0", "149.112.112.112": "tun0"}
        owner = (123, 0, "karingService", 42)
        self.assertEqual(({"interface": "tun0", "interfaceIndex": 7, "owner": "karing"}, 1),
                         self.observe(routes, selected, [owner], routes6))
        self.assertEqual(({}, 1), self.observe(routes, selected, [(123, 1001, "karingService", 42)]))
        self.assertEqual(({}, 1), self.observe(routes, selected, [owner, (124, 0, "other", 43)]))
        self.assertEqual(({}, 1), self.observe(routes, selected, [(123, 1000, "other", 42)]))
        self.assertEqual(({"interface": "tun0", "interfaceIndex": 7, "owner": "karing"}, 1),
                         self.observe(routes, selected, [(123, 1000, "karing", 42)]))
        self.assertEqual(({}, 1), self.observe(routes, selected, [(123, 1000, "karingServiceFake", 42)]))

    def test_foreign_ozero_prefixed_tunnel_is_not_ignored(self):
        name = "ozero-vpn"
        links = [{"ifname": name, "flags": ["UP"], "linkinfo": {"info_kind": "tun"}}]
        routes = [{"dev": name, "dst": "default"}]
        selected = {"1.1.1.1": name, "149.112.112.112": name}
        owner = (123, 1000, "karing", 42)
        self.assertEqual(({"interface": name, "interfaceIndex": 7, "owner": "karing"}, 1),
                         self.observe(routes, selected, [owner], links=links))

    def test_ipv6_unreachable_does_not_prevent_exact_ipv4_observation(self):
        routes = [{"dev": "tun0", "table": 2022, "dst": "default"}]
        selected = {"1.1.1.1": "tun0", "149.112.112.112": "tun0",
                    "2606:4700:4700::1111": None, "2620:fe::fe": None}
        owners = [(123, 1000, "karing", 42)]
        self.assertEqual(({"interface": "tun0", "interfaceIndex": 7, "owner": "karing"}, 1),
                         self.observe(routes, selected, owners, routes))
        selected["2620:fe::fe"] = "tun0"
        self.assertEqual(({}, 0), self.observe(routes, selected, owners, routes))

    def test_no_tunnel_never_scans_processes(self):
        self.assertEqual(({}, 0), self.observe(
            [{"dev": "eth0", "dst": "default"}], {}, [],
        ))

    def test_only_exact_unmarked_ipv6_probes_can_report_an_absent_route(self):
        result = SimpleNamespace(returncode=2, stdout=b"", stderr=b"RTNETLINK answers: Network is unreachable\n")
        with mock.patch.object(helper.subprocess, "run", return_value=result):
            for options in (["-j"], ["-j", "-N"]):
                for address in ("2606:4700:4700::1111", "2620:fe::fe"):
                    command = [*options, "-6", "route", "get", address]
                    with self.assertRaises(helper.UnreachableIpv6Observation):
                        helper.run_ip([*command, "uid", "1000"])
                    self.assert_invalid_ipv6_probe_tails(command)

    def assert_invalid_ipv6_probe_tails(self, command):
        for tail in (["mark", "0x2023", "uid", "1000"], ["uid", "-1"], ["oif", "tun0"]):
            with self.assertRaises(helper.HelperError) as failure:
                helper.run_ip([*command, *tail])
            self.assertNotIsInstance(failure.exception, helper.UnreachableIpv6Observation)

    def test_executable_identity_is_required(self):
        owner = (123, 1000, "karingService", 42)
        with (
            mock.patch.object(helper, "selected_full_tunnel_devices", return_value={"tun0"}),
            mock.patch.object(helper, "tunnel_fd_owners", return_value=[owner]),
            mock.patch.object(helper, "karing_executable_verified", return_value=False) as verify,
            mock.patch.object(helper.socket, "if_nametoindex", return_value=7),
        ):
            self.assertEqual({}, helper.karing_preflight_route(1000))
            verify.assert_called_once_with(owner)

    def test_executable_identity_checks_path_permissions_owner_and_start_time(self):
        owner = (123, 1000, "karingService", 42)
        regular = helper.stat.S_IFREG | 0o755
        cases = (
            ("/opt/karing/karingService", regular, 1000, 42, False),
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
                mock.patch.object(helper, "karing_packaged_executable_matches", side_effect=lambda _exe, _target, identity: identity.st_uid == 0),
            ):
                self.assertEqual(expected, helper.karing_executable_verified(owner))
        with mock.patch.object(helper.os, "readlink", side_effect=OSError):
            self.assertFalse(helper.karing_executable_verified(owner))

    def test_root_package_requires_live_inode_and_exact_dpkg_ownership(self):
        target = "/opt/karing/karingService"
        proc = "/proc/123/exe"
        def identity(inode=9, mode=helper.stat.S_IFREG | 0o755):
            return SimpleNamespace(st_dev=10, st_ino=inode, st_uid=0, st_gid=0, st_mode=mode)

        for case in ("valid", "not_installed", "foreign", "bad_bytes", "replaced", "proc_changed",
                     "writable", "missing", "query_failed", "wrong_name", "unsafe_mode"):
            paths = {
                proc: identity(11 if case == "proc_changed" else 9),
                target: identity(11 if case == "replaced" else 9),
                "/opt/karing": identity(1, helper.stat.S_IFDIR | (0o777 if case == "writable" else 0o755)),
            }
            package = b"install ok installed\n" if case != "not_installed" else b"deinstall ok config-files\n"
            owner = {"foreign": b"other: /opt/karing/karingService\n", "bad_bytes": b"\xff"}.get(
                case, b"karing: /opt/karing/karingService\n"
            )
            answers = [SimpleNamespace(returncode=0, stdout=out) for out in (package, owner)]
            with (
                self.subTest(case=case),
                mock.patch.object(helper.os, "stat", side_effect=OSError() if case == "missing"
                                  else lambda path, **kwargs: paths[path]),
                mock.patch.object(helper.os, "readlink", return_value=target),
                mock.patch.object(helper.os.path, "realpath", return_value=target),
                mock.patch.object(helper.subprocess, "run", side_effect=OSError() if case == "query_failed"
                                  else answers) as run,
            ):
                valid = helper.karing_packaged_executable_matches(
                    proc, "/tmp/karing" if case == "wrong_name" else target,
                    identity(mode=helper.stat.S_IFREG | 0o777) if case == "unsafe_mode" else identity(),
                )
                self.assertEqual(case == "valid", valid)
                if valid:
                    self.assertEqual(2, run.call_count)
                    self.assertEqual(["/usr/bin/dpkg-query", "-S", target], run.call_args.args[0])
                    self.assertEqual(helper.SAFE_ENVIRONMENT, run.call_args.kwargs["env"])

    def test_packaged_nobody_owned_executable_is_pinned_and_bounded(self):
        fixtures = (
            ("karing", 24640, "88f5f71dbd1573e3b288ffaa38b8520c8cfc10091c39513581d83bb49c7f13f6"),
            ("karingService", 73728248, "d3943acf7684995c9f4655c396fb5cc0c98e0c985d23cba8b054a7b0be185e12"),
        )

        class BoundedSource:
            def __init__(self, size):
                self.remaining = size
                self.read_bytes = 0

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def fileno(self):
                return 8

            def read(self, size):
                self.assert_bounded(size)
                length = min(size, self.remaining)
                self.remaining -= length
                self.read_bytes += length
                return b"x" * length

            @staticmethod
            def assert_bounded(size):
                if size > 1024 * 1024:
                    raise AssertionError("unbounded read")

        for name, size, digest in fixtures:
            for case in ("valid", "path", "permissions", "owner", "size", "hash", "inode", "start", "short"):
                with self.subTest(name=name, case=case):
                    target = "/opt/karing/" + name
                    if case == "path":
                        target = "/tmp/" + name
                    identity = SimpleNamespace(st_mode=helper.stat.S_IFREG | (0o775 if case == "permissions" else 0o755),
                                               st_uid=1234 if case == "owner" else 65534,
                                               st_gid=65534,
                                               st_size=size + (1 if case == "size" else 0), st_dev=1, st_ino=2,
                                               st_mtime_ns=3, st_ctime_ns=4)
                    opened = SimpleNamespace(**vars(identity))
                    if case == "inode":
                        opened.st_ino = 9
                    source = BoundedSource(size - (1 if case == "short" else 0))
                    digest_state = SimpleNamespace(
                        update=lambda _: None,
                        hexdigest=lambda: "0" * 64 if case == "hash" else digest,
                    )
                    with (
                        mock.patch.object(helper.os, "readlink", return_value=target),
                        mock.patch.object(helper.os, "stat", side_effect=lambda path, follow_symlinks=True: (
                            SimpleNamespace(st_uid=0, st_gid=0, st_mode=helper.stat.S_IFDIR | 0o755, st_dev=1, st_ino=1)
                            if path == "/opt/karing" else identity
                        )),
                        mock.patch.object(helper.os.path, "realpath", return_value=target),
                        mock.patch.object(helper.os, "fstat", return_value=opened),
                        mock.patch.object(helper, "proc_start_ticks", return_value=43 if case == "start" else 42),
                        mock.patch.object(helper.hashlib, "sha256", return_value=digest_state),
                        mock.patch("builtins.open", return_value=source),
                    ):
                        self.assertEqual(case == "valid", helper.karing_executable_verified((123, 1000, name, 42)))
                    self.assertLessEqual(source.read_bytes, size)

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
                mock.patch.object(helper.socket, "if_nametoindex", return_value=7),
            ):
                self.assertEqual({"interface": "foreign0", "interfaceIndex": 7, "owner": "karing"},
                                 helper.karing_preflight_route(uid))
                executable.chmod(0o775)
                self.assertEqual({}, helper.karing_preflight_route(uid))
                executable.chmod(0o755)
                (process / "fdinfo/8").write_text("iff:\tother0\n", encoding="ascii")
                self.assertEqual({}, helper.karing_preflight_route(uid))
                (process / "fdinfo/8").write_text("iff:\tforeign0\n", encoding="ascii")
                with mock.patch.object(helper, "proc_start_ticks", side_effect=[42, 42, 42, 42, 43]):
                    self.assertEqual({}, helper.karing_preflight_route(uid))

    def test_split_defaults_require_same_table_and_both_lookups(self):
        selected = {"1.1.1.1": "tun0", "149.112.112.112": "tun0"}
        owner = (123, 1000, "karing", 42)
        routes = [
            {"dev": "tun0", "table": 2022, "dst": "0.0.0.0/1"},
            {"dev": "tun0", "table": 2022, "dst": "128.0.0.0/1"},
        ]
        self.assertEqual(({"interface": "tun0", "interfaceIndex": 7, "owner": "karing"}, 1),
                         self.observe(routes, selected, [owner]))
        self.assertEqual(({}, 0), self.observe(routes, {"1.1.1.1": "tun0"}, [owner]))
        routes[1]["table"] = 254
        self.assertEqual(({}, 0), self.observe(routes, selected, [owner]))

    def test_broker_preflight_is_read_only_and_validates_payload(self):
        output = io.StringIO()
        broker = helper.SessionBroker(1000, 1000, -1, output, error_output=io.StringIO(), persistent_recovery=False)
        request_id, lease_id = str(uuid.uuid4()), str(uuid.uuid4())
        request = {"requestId": request_id, "leaseId": lease_id, "operation": "karing-preflight", "payload": None}
        with (
            mock.patch.object(helper, "karing_preflight_route", return_value={"interface": "tun0",
                                                                           "interfaceIndex": 7, "owner": "karing"}),
            mock.patch.object(broker, "_track_worker", side_effect=lambda target, name: target()),
        ):
            self.assertTrue(broker._handle_request(request))
        response = json.loads(output.getvalue())
        self.assertTrue(response["ok"])
        self.assertEqual("karing", response["result"]["owner"])
        self.assertEqual(7, response["result"]["interfaceIndex"])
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
