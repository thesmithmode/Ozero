import importlib.machinery
import importlib.util
import os
from pathlib import Path
import tempfile
import types
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_authorization_rules", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class AuthorizationRulesTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)
        self.real_fstat = os.fstat
        self.real_open = os.open
        self.real_link = os.link
        # Never consult or modify a host authorization store, even in root-run CI.
        legacy = mock.patch.object(helper, "open_legacy_authorization_directory", return_value=None)
        self.legacy_store = legacy.start()
        self.addCleanup(legacy.stop)

    def root_owned_fstat(self, fd):
        info = self.real_fstat(fd)
        return types.SimpleNamespace(st_uid=0, st_mode=info.st_mode, st_nlink=info.st_nlink)

    def open_test_directory(self, create=False):
        return self.real_open(self.directory, os.O_RDONLY | os.O_DIRECTORY)

    def test_only_the_installed_legacy_backend_enables_pkla(self):
        with mock.patch.object(helper.os.path, "exists", return_value=False):
            self.assertFalse(helper.legacy_authorization_required())
        with mock.patch.object(helper.os.path, "exists", return_value=True), \
             mock.patch.object(helper, "validate_installed_file") as validate, \
             mock.patch.object(helper.subprocess, "run") as run:
            for code, version, expected in (
                (0, b"pkaction version 0.105\n", True), (0, b"pkaction version 124\n", False),
                (0, b"fake pkaction version 0.105", False), (1, b"pkaction version 0.105", False),
            ):
                run.return_value = types.SimpleNamespace(returncode=code, stdout=version)
                self.assertEqual(expected, helper.legacy_authorization_required())
            validate.assert_called_with("/usr/bin/pkaction", executable=True)
            self.assertEqual(["/usr/bin/pkaction", "--version"], run.call_args.args[0])
            self.assertEqual(helper.subprocess.DEVNULL, run.call_args.kwargs["stdin"])
            self.assertEqual(3, run.call_args.kwargs["timeout"])
            for failure in (OSError(), helper.subprocess.TimeoutExpired("pkaction", 3)):
                run.side_effect = failure
                with self.assertRaises(helper.HelperError):
                    helper.legacy_authorization_required()

    def test_legacy_rule_grants_only_the_named_local_active_session_action(self):
        account = types.SimpleNamespace(pw_uid=1001, pw_name="alice")
        legacy = self.directory / "legacy"
        legacy.mkdir()
        self.legacy_store.side_effect = lambda: self.real_open(legacy, os.O_RDONLY | os.O_DIRECTORY)
        name, data = helper.legacy_authorization_rule(1001, "alice")
        self.assertRegex(name, r"^49-ozero-vpn-[a-f0-9]{64}\.pkla$")
        self.assertEqual([
            "# Ozero VPN authorization v1 uid=1001", "[Ozero VPN session]", "Identity=unix-user:alice",
            "Action=org.ozero.vpn.session.v2", "ResultAny=no", "ResultInactive=no", "ResultActive=yes",
        ], data.decode("ascii").splitlines())
        for invalid in ("*", "alice?", "alice;unix-user:bob", "alice\nResultAny=yes"):
            with self.assertRaises(helper.HelperError):
                helper.legacy_authorization_rule(1001, invalid)
        with mock.patch.object(helper, "open_authorization_directory", side_effect=self.open_test_directory), \
             mock.patch.object(helper.os, "fstat", side_effect=self.root_owned_fstat), \
             mock.patch.object(helper.pwd, "getpwuid", return_value=account), \
             mock.patch.object(helper, "legacy_authorization_required", return_value=False) as required:
            helper.install_user_authorization(1001)
            self.assertEqual([], list(legacy.iterdir()))
            required.return_value = True
            helper.install_user_authorization(1001)
            self.assertEqual(data, (legacy / name).read_bytes())
            self.assertEqual(0o644, (legacy / name).stat().st_mode & 0o777)
            helper.install_user_authorization(1001)
            self.assertEqual(2, required.call_count)

            account.pw_uid = 1002
            with self.assertRaisesRegex(helper.HelperError, "different contents"):
                helper.install_user_authorization(1002)
            self.assertFalse((self.directory / helper.authorization_rule_name(1002)).exists())
            account.pw_uid, account.pw_name = 1001, "bob"
            with self.assertRaisesRegex(helper.HelperError, "different contents"):
                helper.install_user_authorization(1001)
            self.assertEqual([legacy / name], list(legacy.iterdir()))
            account.pw_uid = 1002
            helper.install_user_authorization(1002)
            second, second_data = helper.legacy_authorization_rule(1002, "bob")
            unrelated = legacy / "unrelated.pkla"
            unrelated.write_bytes(b"unrelated")
            helper.revoke_user_authorizations(1001)
            self.assertFalse((legacy / name).exists())
            self.assertEqual(second_data, (legacy / second).read_bytes())
            for changed in (b"foreign", second_data.replace(b"ResultAny=no", b"ResultAny=yes")):
                (legacy / second).write_bytes(changed)
                with self.assertRaisesRegex(helper.HelperError, "Unrecognized"):
                    helper.revoke_user_authorizations()
                self.assertEqual(changed, (legacy / second).read_bytes())
            (legacy / second).write_bytes(second_data)
            helper.revoke_user_authorizations()
            self.assertEqual([unrelated], list(legacy.iterdir()))

    def test_uid_boundaries_and_supported_account_names(self):
        self.assertEqual("49-ozero-vpn-4294967295.rules", helper.authorization_rule_name(0xFFFFFFFF))
        for uid in (-1, 0, 0x100000000, True, "1001", None):
            with self.subTest(uid=uid), self.assertRaises(helper.HelperError):
                helper.authorization_rule_name(uid)
        self.assertIn('subject.user !== "service-account$"',
                      helper.authorization_rule_text(1001, "service-account$"))
        for name in ("", "1alice", "alice/name", "alice\n", None, "a" * 257):
            with self.subTest(name=name), self.assertRaises(helper.HelperError):
                helper.authorization_rule_text(1001, name)

    def test_only_bookworm_polkitd_can_own_the_private_rules_directory(self):
        def trusted(component="rules.d", uid=995, gid=0, mode=0o700):
            info = types.SimpleNamespace(st_uid=uid, st_gid=gid, st_mode=mode)
            return helper.trusted_authorization_directory(component, info)

        with mock.patch.object(helper.pwd, "getpwnam", return_value=types.SimpleNamespace(pw_uid=995)) as lookup:
            self.assertTrue(trusted())
            lookup.assert_called_once_with("polkitd")
            self.assertFalse(trusted(uid=1000))
            self.assertFalse(trusted(gid=995))
            self.assertFalse(trusted(mode=0o755))
            self.assertFalse(trusted(mode=0o770))
            self.assertFalse(trusted("polkit-1"))
            self.assertFalse(trusted("etc"))
        with mock.patch.object(helper.pwd, "getpwnam", side_effect=KeyError):
            self.assertFalse(trusted())
            self.assertTrue(trusted(uid=0, mode=0o755))
            self.assertFalse(trusted(uid=0, mode=0o777))

    def test_open_directory_creates_rules_and_rejects_unsafe_parent(self):
        (self.directory / "etc" / "polkit-1").mkdir(parents=True)
        def redirected_open(path, flags, *args, **kwargs):
            if path == "/":
                path = self.directory
            return self.real_open(path, flags, *args, **kwargs)
        with mock.patch.object(helper.os, "open", side_effect=redirected_open), \
             mock.patch.object(helper.os, "fstat", side_effect=self.root_owned_fstat):
            fd = helper.open_authorization_directory(create=True)
            os.close(fd)
            self.assertTrue((self.directory / "etc" / "polkit-1" / "rules.d").is_dir())
            (self.directory / "etc" / "polkit-1").chmod(0o777)
            with self.assertRaisesRegex(helper.HelperError, "Unsafe authorization directory: polkit-1"):
                helper.open_authorization_directory()

    def test_read_rejects_unsafe_links_permissions_and_oversized_data(self):
        path = self.directory / "rule"
        path.write_bytes(b"valid")
        directory = self.open_test_directory()
        self.addCleanup(os.close, directory)
        with mock.patch.object(helper.os, "fstat", side_effect=self.root_owned_fstat):
            self.assertEqual(b"valid", helper.read_authorization_rule(directory, "rule"))
            path.chmod(0o666)
            with self.assertRaisesRegex(helper.HelperError, "Unsafe authorization rule"):
                helper.read_authorization_rule(directory, "rule")
            path.chmod(0o644)
            os.link(path, self.directory / "hardlink")
            with self.assertRaisesRegex(helper.HelperError, "Unsafe authorization rule"):
                helper.read_authorization_rule(directory, "rule")
            (self.directory / "hardlink").unlink()
            path.write_bytes(b"x" * 16385)
            with self.assertRaisesRegex(helper.HelperError, "Invalid authorization rule"):
                helper.read_authorization_rule(directory, "rule")
            (self.directory / "symlink").symlink_to(path)
            with self.assertRaises(OSError):
                helper.read_authorization_rule(directory, "symlink")

    def test_install_is_atomic_idempotent_and_rejects_changed_rule(self):
        account = types.SimpleNamespace(pw_uid=1001, pw_name="alice")
        observed = []
        def link_after_complete(source, destination, **kwargs):
            observed.append((self.directory / source).read_bytes())
            self.assertFalse((self.directory / destination).exists())
            return self.real_link(source, destination, **kwargs)
        with mock.patch.object(helper, "open_authorization_directory", side_effect=self.open_test_directory), \
             mock.patch.object(helper.os, "fstat", side_effect=self.root_owned_fstat), \
             mock.patch.object(helper.pwd, "getpwuid", return_value=account), \
             mock.patch.object(helper.os, "link", side_effect=link_after_complete):
            helper.install_user_authorization(1001)
            rule = self.directory / helper.authorization_rule_name(1001)
            expected = helper.authorization_rule_text(1001, "alice").encode("ascii")
            self.assertEqual(expected, rule.read_bytes())
            self.assertEqual([expected], observed)
            self.assertEqual(0o644, rule.stat().st_mode & 0o777)
            helper.install_user_authorization(1001)
            self.assertEqual([expected], observed)
            rule.write_bytes(b"different")
            with self.assertRaisesRegex(helper.HelperError, "different contents"):
                helper.install_user_authorization(1001)
            self.assertEqual(b"different", rule.read_bytes())
            self.assertEqual([rule.name], sorted(p.name for p in self.directory.iterdir()))

    def test_install_cleans_temporary_file_on_link_failure_and_rejects_bad_account(self):
        account = types.SimpleNamespace(pw_uid=1001, pw_name="alice")
        with mock.patch.object(helper, "open_authorization_directory", side_effect=self.open_test_directory), \
             mock.patch.object(helper.os, "fstat", side_effect=self.root_owned_fstat), \
             mock.patch.object(helper.pwd, "getpwuid", return_value=account), \
             mock.patch.object(helper.os, "link", side_effect=FileExistsError):
            with self.assertRaises(FileExistsError):
                helper.install_user_authorization(1001)
            self.assertEqual([], list(self.directory.iterdir()))
        for result in (KeyError(), types.SimpleNamespace(pw_uid=1002, pw_name="alice")):
            with self.subTest(result=result), mock.patch.object(helper.pwd, "getpwuid") as lookup:
                if isinstance(result, Exception):
                    lookup.side_effect = result
                else:
                    lookup.return_value = result
                with self.assertRaises(helper.HelperError):
                    helper.install_user_authorization(1001)

    def test_revoke_one_then_all_preserves_unrelated_and_rejects_unrecognized_rule(self):
        first = self.directory / helper.authorization_rule_name(1001)
        second = self.directory / helper.authorization_rule_name(1002)
        unrelated = self.directory / "other.rules"
        first.write_text(helper.authorization_rule_text(1001, "alice"))
        second.write_text(helper.authorization_rule_text(1002, "bob"))
        unrelated.write_text("unrelated")
        with mock.patch.object(helper, "open_authorization_directory", side_effect=self.open_test_directory), \
             mock.patch.object(helper.os, "fstat", side_effect=self.root_owned_fstat):
            helper.revoke_user_authorizations(1001)
            self.assertFalse(first.exists())
            self.assertTrue(second.exists())
            helper.revoke_user_authorizations(1001)  # already absent
            first.write_text("unrecognized")
            with self.assertRaisesRegex(helper.HelperError, "Unrecognized authorization rule"):
                helper.revoke_user_authorizations(1001)
            first.unlink()
            helper.revoke_user_authorizations()
            self.assertFalse(second.exists())
            self.assertEqual("unrelated", unrelated.read_text())
        with mock.patch.object(helper, "open_authorization_directory", side_effect=FileNotFoundError):
            helper.revoke_user_authorizations()


if __name__ == "__main__":
    unittest.main()
