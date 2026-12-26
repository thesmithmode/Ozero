import importlib.machinery
import importlib.util
import io
import json
import os
from pathlib import Path
import stat
import types
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
PROTOCOL_PATH = Path(__file__).resolve().parents[1] / "linux" / "helper-src" / "protocol.py"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_protocol", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)

protocol_source = PROTOCOL_PATH.read_text(encoding="utf-8")
protocol_namespace = {"json": json, "HelperError": helper.HelperError}
exec(compile(protocol_source, str(PROTOCOL_PATH), "exec"), protocol_namespace)


def info(mode, uid=0, nlink=1, size=0):
    return types.SimpleNamespace(st_mode=mode, st_uid=uid, st_nlink=nlink, st_size=size)


class HelperProtocolTest(unittest.TestCase):
    def setUp(self):
        self.stdin = mock.Mock()
        self.stdin.fileno.return_value = 17

    def read_request_line(self, chunks, plan_bytes=None):
        with mock.patch.object(helper.sys, "stdin", self.stdin), \
                mock.patch.object(helper.os, "read", side_effect=chunks), \
                mock.patch.object(helper, "MAX_PLAN_BYTES", plan_bytes or helper.MAX_PLAN_BYTES):
            return helper.read_request_line()

    def test_reads_single_line_and_rejects_empty_unterminated_oversized_or_unreadable_input(self):
        self.assertEqual(b"{}", self.read_request_line([b"{", b"}", b"\n"]))
        cases = (
            ([b""], "input is empty"),
            ([b"{" , b""], "must end with a newline"),
            ([b"1", b"2", b"3", b"4"], "input is too large"),
            ([OSError("read failed")], "could not be read"),
        )
        for chunks, message in cases:
            with self.subTest(message=message), \
                    self.assertRaisesRegex(helper.HelperError, message):
                self.read_request_line(chunks, plan_bytes=3)

    def test_reads_trailing_input_and_rejects_non_whitespace_or_excess_data(self):
        for chunks in ([b""], [b" \n\t", b""]):
            with mock.patch.object(helper.sys, "stdin", self.stdin), \
                    mock.patch.object(helper.os, "read", side_effect=chunks):
                helper.read_trailing_input()

        cases = (
            ([b"x", b""], "trailing data"),
            ([b"1234"], "input is too large"),
            ([OSError("read failed")], "could not be read"),
        )
        for chunks, message in cases:
            with self.subTest(message=message), \
                    mock.patch.object(helper.sys, "stdin", self.stdin), \
                    mock.patch.object(helper.os, "read", side_effect=chunks), \
                    mock.patch.object(helper, "MAX_PLAN_BYTES", 3), \
                    self.assertRaisesRegex(helper.HelperError, message):
                helper.read_trailing_input()

    def test_json_decoder_rejects_constants_duplicate_fields_invalid_utf8_and_large_input(self):
        with self.assertRaisesRegex(helper.HelperError, "unsupported value"):
            helper.reject_json_constant("NaN")
        for raw in (b"{\"a\":1,\"a\":2}", b"NaN", b"\xff", b"["):
            with self.subTest(raw=raw), self.assertRaises(helper.HelperError):
                helper.parse_json_bytes(raw, 100)
        with self.assertRaisesRegex(helper.HelperError, "too large"):
            helper.parse_json_bytes(b"{}", 1)

    def test_extracted_protocol_source_matches_payload_for_bounded_json_cases(self):
        extracted_parse = protocol_namespace["parse_json_bytes"]
        valid = b'{"mode":"unsupported"}'
        self.assertEqual({"mode": "unsupported"}, helper.parse_json_bytes(valid, 100))
        self.assertEqual(helper.parse_json_bytes(valid, 100), extracted_parse(valid, 100))
        self.assertEqual({"mode": "unsupported"}, extracted_parse(valid, 100))

        invalid_cases = (
            (b"{}", 1, "too large"),
            (b'{"mode":"x","mode":"y"}', 100, "duplicate fields"),
            (b"not-json", 100, "input is invalid"),
            (b"\xff", 100, "input is invalid"),
            (b"NaN", 100, "unsupported value"),
        )
        for raw, limit, message in invalid_cases:
            for parse in (helper.parse_json_bytes, extracted_parse):
                with self.subTest(raw=raw, parse=parse.__module__), self.assertRaisesRegex(
                    helper.HelperError, message,
                ):
                    parse(raw, limit)

        raw_request = valid + b"\n"
        with mock.patch.object(helper.sys, "stdin", self.stdin), \
                mock.patch.object(
                    helper.os,
                    "read",
                    side_effect=[raw_request[index:index + 1] for index in range(len(raw_request))] + [b""],
                ), \
                self.assertRaisesRegex(helper.HelperError, "unsupported"):
            helper.read_request()

    def test_request_dispatches_each_supported_mode_and_rejects_unknown_schema(self):
        cases = (
            ("routes", mock.sentinel.routes),
            ("hev", mock.sentinel.hev),
            ("warp", mock.sentinel.warp),
            ("byedpi", mock.sentinel.byedpi),
        )
        for mode, result in cases:
            raw = json.dumps({"mode": mode}).encode() + b"\n"
            with self.subTest(mode=mode), \
                    mock.patch.object(helper.sys, "stdin", self.stdin), \
                    mock.patch.object(helper.os, "read", side_effect=[raw[index:index + 1] for index in range(len(raw))] + [b""]), \
                    mock.patch.object(helper, "read_trailing_input") as trailing, \
                    mock.patch.object(helper, "validate_routes_request", return_value=result), \
                    mock.patch.object(helper, "parse_hev_request", return_value=result), \
                    mock.patch.object(helper, "validate_warp_request", return_value=result), \
                    mock.patch.object(helper, "parse_bydpi_request", return_value=result):
                self.assertIs(helper.read_request(), result)
            self.assertEqual(mode == "routes", trailing.called)

        for mode in ("tgwss-underlay", "tgwss-warp-egress"):
            raw_value = {"mode": mode, "sentinel": True}
            raw = json.dumps(raw_value).encode() + b"\n"
            with mock.patch.object(helper.sys, "stdin", self.stdin), \
                    mock.patch.object(helper.os, "read", side_effect=[raw[index:index + 1] for index in range(len(raw))] + [b""]):
                with self.assertRaisesRegex(helper.HelperError, "unsupported"):
                    helper.read_request()

        for raw_value, message in (([1], "must be an object"), ({"mode": "unknown"}, "unsupported")):
            raw = json.dumps(raw_value).encode() + b"\n"
            with self.subTest(message=message), \
                    mock.patch.object(helper.sys, "stdin", self.stdin), \
                    mock.patch.object(helper.os, "read", side_effect=[raw[index:index + 1] for index in range(len(raw))] + [b""]), \
                    self.assertRaisesRegex(helper.HelperError, message):
                helper.read_request()

    def test_bydpi_request_pins_runtime_and_validates_port_and_arguments(self):
        request = {
            "version": helper.PLAN_VERSION,
            "mode": "byedpi",
            "runtimeVersion": helper.BYEDPI_VERSION,
            "sourceCommit": helper.BYEDPI_SOURCE_COMMIT,
            "patchSha256": helper.BYEDPI_PATCH_SHA256,
            "socketMark": helper.FWMARK,
            "listenPort": 1080,
            "arguments": ["--split", "1"] if "--split" in helper.BYEDPI_LONG_OPTIONS else [],
        }
        self.assertEqual(1080, helper.parse_bydpi_request(request)["listenPort"])
        cases = (
            (dict(request, extra=True), "schema is invalid"),
            (dict(request, runtimeVersion="other"), "runtime, or mark"),
            (dict(request, listenPort=True), "listen port is invalid"),
            (dict(request, listenPort=80), "listen port is invalid"),
            (dict(request, arguments=["--unsupported"]), "arguments are unsupported"),
        )
        for invalid, message in cases:
            with self.subTest(message=message), self.assertRaisesRegex(helper.HelperError, message):
                helper.parse_bydpi_request(invalid)


class HelperIdentityAndFilesystemValidationTest(unittest.TestCase):
    def test_package_maintenance_rejects_pkexec_even_without_argv1_support(self):
        for operation in ("shutdown", "resume"):
            for uid in ("1001", ""):
                with self.subTest(operation=operation, uid=uid), \
                        mock.patch.object(helper.os, "geteuid", return_value=0), \
                        mock.patch.dict(helper.os.environ, {"PKEXEC_UID": uid}), \
                        mock.patch.object(helper.sys, "stderr", io.StringIO()), \
                        mock.patch.object(helper, "validate_installation") as validate, \
                        mock.patch.object(helper, "shutdown_package_sessions") as shutdown, \
                        mock.patch.object(helper, "resume_package_sessions") as resume:
                    self.assertEqual(1, helper.main(["ozero-net-helper", operation]))
                    validate.assert_not_called()
                    shutdown.assert_not_called()
                    resume.assert_not_called()

    def test_package_maintenance_runs_for_root_without_pkexec(self):
        for operation in ("shutdown", "resume"):
            with self.subTest(operation=operation), \
                    mock.patch.object(helper.os, "geteuid", return_value=0), \
                    mock.patch.dict(helper.os.environ, {}, clear=True), \
                    mock.patch.object(helper, "validate_installation") as validate, \
                    mock.patch.object(helper, "shutdown_package_sessions") as shutdown, \
                    mock.patch.object(helper, "resume_package_sessions") as resume:
                self.assertEqual(0, helper.main(["ozero-net-helper", operation]))
                validate.assert_called_once_with()
                (shutdown if operation == "shutdown" else resume).assert_called_once_with()
                (resume if operation == "shutdown" else shutdown).assert_not_called()

    def test_authorization_rule_is_limited_to_local_active_user_and_fixed_action(self):
        rule = helper.authorization_rule_text(1001, "alice")
        for required in ('org.ozero.vpn.session.v2', '/usr/libexec/ozero/ozero-net-helper',
                         'action.lookup("user") !== "root"', '!subject.local', '!subject.active',
                         'subject.user !== "alice"', 'uid === "1001"'):
            self.assertIn(required, rule)
        for uid, name in ((0, "alice"), (1001, 'alice";evil()'), (True, "alice")):
            with self.subTest(uid=uid, name=name), self.assertRaises(helper.HelperError):
                helper.authorization_rule_text(uid, name)

    def test_authorization_maintenance_rejects_pkexec_and_invalid_uid(self):
        for arguments, env in ((["revoke-authorizations"], {"PKEXEC_UID": "1001"}),
                               (["revoke-authorization", "0"], {}),
                               (["revoke-authorization", "1001", "extra"], {})):
            with self.subTest(arguments=arguments), \
                    mock.patch.object(helper.os, "geteuid", return_value=0), \
                    mock.patch.dict(helper.os.environ, env, clear=True), \
                    mock.patch.object(helper.sys, "stderr", io.StringIO()), \
                    mock.patch.object(helper, "revoke_user_authorizations") as revoke:
                self.assertEqual(1, helper.main(["ozero-net-helper", *arguments]))
                revoke.assert_not_called()

    def test_authorization_maintenance_accepts_only_root_commands(self):
        for arguments, uid in ((["revoke-authorizations"], None), (["revoke-authorization", "1001"], 1001)):
            with self.subTest(arguments=arguments), \
                    mock.patch.object(helper.os, "geteuid", return_value=0), \
                    mock.patch.dict(helper.os.environ, {}, clear=True), \
                    mock.patch.object(helper, "validate_installation"), \
                    mock.patch.object(helper, "revoke_user_authorizations") as revoke:
                self.assertEqual(0, helper.main(["ozero-net-helper", *arguments]))
                revoke.assert_called_once_with(uid)

    def test_caller_identity_requires_root_valid_pkexec_user_and_group(self):
        with mock.patch.object(helper.os, "geteuid", return_value=1000):
            with self.assertRaisesRegex(helper.HelperError, "must run through pkexec"):
                helper.validate_caller_identity()

        valid_account = types.SimpleNamespace(pw_uid=1001, pw_gid=100)
        for raw_uid in ("", "0", "01", "1001x", "4294967296"):
            with self.subTest(uid=raw_uid), \
                    mock.patch.object(helper.os, "geteuid", return_value=0), \
                    mock.patch.dict(helper.os.environ, {"PKEXEC_UID": raw_uid}), \
                    self.assertRaisesRegex(helper.HelperError, "caller is invalid"):
                helper.validate_caller_identity()

        with mock.patch.object(helper.os, "geteuid", return_value=0), \
                mock.patch.dict(helper.os.environ, {"PKEXEC_UID": "1001"}), \
                mock.patch.object(helper.pwd, "getpwuid", return_value=valid_account):
            self.assertEqual((1001, 100), helper.validate_caller_identity())

        for account in (
            KeyError(1001),
            types.SimpleNamespace(pw_uid=2, pw_gid=100),
            types.SimpleNamespace(pw_uid=1001, pw_gid=True),
            types.SimpleNamespace(pw_uid=1001, pw_gid=-1),
            types.SimpleNamespace(pw_uid=1001, pw_gid=0x100000000),
        ):
            with self.subTest(account=account), \
                    mock.patch.object(helper.os, "geteuid", return_value=0), \
                    mock.patch.dict(helper.os.environ, {"PKEXEC_UID": "1001"}), \
                    mock.patch.object(helper.pwd, "getpwuid", side_effect=account if isinstance(account, Exception) else None,
                                      return_value=None if isinstance(account, Exception) else account), \
                    self.assertRaisesRegex(helper.HelperError, "caller is invalid"):
                helper.validate_caller_identity()

    def test_root_directory_and_usr_sbin_symlink_are_checked(self):
        root_dir = info(stat.S_IFDIR | 0o755)
        with mock.patch.object(helper.os, "lstat", return_value=root_dir):
            helper.validate_root_directory("/usr", exact_mode=0o755)
        invalid = (
            info(stat.S_IFREG | 0o755),
            info(stat.S_IFDIR | 0o777),
            info(stat.S_IFDIR | 0o755, uid=1000),
        )
        for value in invalid:
            with self.subTest(value=value), \
                    mock.patch.object(helper.os, "lstat", return_value=value), \
                    self.assertRaisesRegex(helper.HelperError, "not trusted"):
                helper.validate_root_directory("/usr")
        with mock.patch.object(helper.os, "lstat", side_effect=OSError("missing")), \
                self.assertRaisesRegex(helper.HelperError, "unavailable"):
            helper.validate_root_directory("/usr")

        symlink = info(stat.S_IFLNK | 0o777)
        with mock.patch.object(helper.os, "lstat", return_value=symlink), \
                mock.patch.object(helper.os.path, "realpath", return_value="/usr/bin"), \
                mock.patch.object(helper, "validate_root_directory") as validate_root:
            helper.validate_sbin_directory()
        validate_root.assert_called_once_with("/usr/bin")

        for value, target in ((info(stat.S_IFLNK | 0o777, uid=1000), "/usr/bin"),
                              (symlink, "/tmp/bin")):
            with mock.patch.object(helper.os, "lstat", return_value=value), \
                    mock.patch.object(helper.os.path, "realpath", return_value=target), \
                    self.assertRaisesRegex(helper.HelperError, "not trusted"):
                helper.validate_sbin_directory()

    def test_file_capability_validation_distinguishes_absence_from_failure(self):
        for absent in (helper.errno.ENODATA, helper.errno.EOPNOTSUPP, helper.errno.ENOTSUP):
            with self.subTest(absent=absent), \
                    mock.patch.object(helper.os, "getxattr", side_effect=OSError(absent, "none")):
                helper.validate_no_file_capabilities("/usr/bin/ip")
        with mock.patch.object(helper.os, "getxattr", return_value=b""):
            helper.validate_no_file_capabilities("/usr/bin/ip")
        cases = (
            (b"capability", "unexpected file capabilities"),
            (OSError(helper.errno.EACCES, "denied"), "could not be checked"),
            (OSError(helper.errno.EPERM, "denied"), "could not be checked"),
            (OSError(helper.errno.EIO, "read failed"), "could not be checked"),
        )
        for result, message in cases:
            with self.subTest(message=message), \
                    mock.patch.object(helper.os, "getxattr", side_effect=result), \
                    self.assertRaisesRegex(helper.HelperError, message):
                helper.validate_no_file_capabilities("/usr/bin/ip")

    def test_state_directory_creation_handles_existing_and_unavailable_paths(self):
        with mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os, "mkdir") as mkdir:
            helper.ensure_state_directory()
        mkdir.assert_called_once_with(helper.STATE_DIRECTORY, 0o700)

        with mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os, "mkdir", side_effect=FileExistsError):
            helper.ensure_state_directory()
        with mock.patch.object(helper, "validate_root_directory"), \
                mock.patch.object(helper.os, "mkdir", side_effect=OSError("denied")), \
                self.assertRaisesRegex(helper.HelperError, "state directory is unavailable"):
            helper.ensure_state_directory()


if __name__ == "__main__":
    unittest.main()
