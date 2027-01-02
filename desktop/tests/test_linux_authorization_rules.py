import importlib.machinery
import importlib.util
import io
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

    def root_owned_fstat(self, fd):
        info = self.real_fstat(fd)
        return types.SimpleNamespace(st_uid=0, st_mode=info.st_mode, st_nlink=info.st_nlink)

    def open_test_directory(self, create=False):
        return self.real_open(self.directory, os.O_RDONLY | os.O_DIRECTORY)

    def test_vendor_rule_is_fixed_and_verifier_checks_identity(self):
        linux = HELPER_PATH.parent
        rule = (linux / "49-ozero-vpn.rules").read_text()
        for expected in ('org.ozero.vpn.session.v2', '/usr/libexec/ozero/ozero-net-helper',
                         '/usr/libexec/ozero/ozero-auth-verify', '!subject.local',
                         '!subject.active', 'subject.user', '"root"'):
            self.assertIn(expected, rule)
        verifier_loader = importlib.machinery.SourceFileLoader(
            'ozero_auth_verify', str(linux / 'ozero-auth-verify'))
        verifier = types.ModuleType(verifier_loader.name)
        verifier_loader.exec_module(verifier)
        account = types.SimpleNamespace(pw_uid=1001, pw_name='alice')
        grant = self.directory / helper.authorization_rule_name(1001)
        grant.write_text(helper.authorization_rule_text(1001, 'alice'))
        with mock.patch.object(verifier, 'open_directory', side_effect=self.open_test_directory), \
             mock.patch.object(verifier.os, 'fstat', side_effect=self.root_owned_fstat), \
             mock.patch.object(verifier.pwd, 'getpwnam', return_value=account):
            self.assertTrue(verifier.verify('alice'))
            grant.chmod(0o666)
            self.assertFalse(verifier.verify('alice'))
            grant.chmod(0o644)
            account.pw_uid = 1002
            self.assertFalse(verifier.verify('alice'))
            account.pw_uid = 1001
            grant.write_text('modified')
            self.assertFalse(verifier.verify('alice'))
            grant.unlink()
            self.assertFalse(verifier.verify('alice'))
            grant.symlink_to(self.directory / 'missing')
            self.assertFalse(verifier.verify('alice'))
        self.assertFalse(verifier.verify('../alice'))

    def test_legacy_foreign_directory_is_only_accepted_when_no_matching_files(self):
        legacy = self.directory / 'legacy'
        legacy.mkdir()
        fd = self.real_open(legacy, os.O_RDONLY | os.O_DIRECTORY)
        self.addCleanup(os.close, fd)
        with mock.patch.object(helper, 'open_legacy_authorization_directory',
                               side_effect=lambda: (os.dup(fd), False)):
            helper.revoke_legacy_authorizations(1001)
            (legacy / helper.authorization_rule_name(1001)).write_text('unexpected')
            with self.assertRaises(helper.HelperError):
                helper.revoke_legacy_authorizations(1001)
            self.assertTrue((legacy / helper.authorization_rule_name(1001)).exists())
            with self.assertRaises(helper.HelperError):
                helper.revoke_legacy_authorizations()

    def test_root_owned_legacy_grants_are_revoked_without_touching_other_rules(self):
        legacy = self.directory / 'legacy'
        legacy.mkdir()
        first = legacy / helper.authorization_rule_name(1001)
        second = legacy / helper.authorization_rule_name(1002)
        other = legacy / 'other.rules'
        first.write_text(helper.authorization_rule_text(1001, 'alice'))
        second.write_text(helper.authorization_rule_text(1002, 'bob'))
        other.write_text('other')
        fd = self.real_open(legacy, os.O_RDONLY | os.O_DIRECTORY)
        self.addCleanup(os.close, fd)
        with mock.patch.object(helper, 'open_legacy_authorization_directory',
                               side_effect=lambda: (os.dup(fd), True)), \
             mock.patch.object(helper.os, 'fstat', side_effect=self.root_owned_fstat):
            helper.revoke_legacy_authorizations(1001)
            self.assertFalse(first.exists())
            self.assertTrue(second.exists())
            helper.revoke_legacy_authorizations()
            self.assertFalse(second.exists())
            self.assertEqual('other', other.read_text())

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

    def test_open_directory_creates_rules_and_rejects_unsafe_parent(self):
        (self.directory / "var" / "lib").mkdir(parents=True)
        def redirected_open(path, flags, *args, **kwargs):
            if path == "/":
                path = self.directory
            return self.real_open(path, flags, *args, **kwargs)
        with mock.patch.object(helper.os, "open", side_effect=redirected_open), \
             mock.patch.object(helper.os, "fstat", side_effect=self.root_owned_fstat):
            fd = helper.open_authorization_directory(create=True)
            os.close(fd)
            self.assertTrue((self.directory / "var" / "lib" / "ozero" / "authorizations").is_dir())
            (self.directory / "var" / "lib").chmod(0o777)
            with self.assertRaisesRegex(helper.HelperError, "Unsafe authorization directory"):
                helper.open_authorization_directory()

    def test_created_directories_are_traversable_despite_restrictive_umask(self):
        (self.directory / "var" / "lib").mkdir(parents=True)
        real_mkdir = os.mkdir
        def masked_mkdir(path, mode=0o777, **kwargs):
            return real_mkdir(path, mode & ~0o077, **kwargs)
        def redirected_open(path, flags, *args, **kwargs):
            if path == "/":
                path = self.directory
            return self.real_open(path, flags, *args, **kwargs)
        with mock.patch.object(helper.os, "open", side_effect=redirected_open), \
             mock.patch.object(helper.os, "mkdir", side_effect=masked_mkdir), \
             mock.patch.object(helper.os, "fstat", side_effect=self.root_owned_fstat):
            fd = helper.open_authorization_directory(create=True)
            os.close(fd)
            base = self.directory / "var" / "lib" / "ozero"
            self.assertEqual(0o755, base.stat().st_mode & 0o777)
            self.assertEqual(0o755, (base / "authorizations").stat().st_mode & 0o777)
            (base / "authorizations").chmod(0o700)
            fd = helper.open_authorization_directory(create=True)
            os.close(fd)
            self.assertEqual(0o700, (base / "authorizations").stat().st_mode & 0o777)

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

    def test_interactive_session_persists_only_on_verified_javascript_backend(self):
        account = types.SimpleNamespace(pw_uid=1001, pw_name="alice")
        for raw, status, expected in ((b's "local"\n', 0, False), (b's "unknown"\n', 0, False),
                                      (b'', 0, False), (b's "js"\n', 1, False), (b's "js"\n', 0, True)):
            with self.subTest(raw=raw, status=status), \
                 mock.patch.object(helper, "validate_caller_identity", return_value=(1001, 1001)), \
                 mock.patch.object(helper, "validate_installation"), \
                 mock.patch.object(helper, "validate_installed_executable"), \
                 mock.patch.object(helper.subprocess, "run", return_value=types.SimpleNamespace(
                     returncode=status, stdout=raw,
                 )) as inspect_backend, \
                 mock.patch.object(helper, "open_authorization_directory", side_effect=self.open_test_directory), \
                 mock.patch.object(helper.os, "fstat", side_effect=self.root_owned_fstat), \
                 mock.patch.object(helper.pwd, "getpwuid", return_value=account), \
                 mock.patch.object(helper.signal, "signal"), \
                 mock.patch.object(helper, "SessionBroker") as broker, \
                 mock.patch.object(helper.sys, "stdout", io.StringIO()):
                broker.return_value.run.return_value = 0
                self.assertEqual(0, helper.main(["helper", "session"]))
            rule = self.directory / helper.authorization_rule_name(1001)
            self.assertEqual(expected, rule.exists())
            self.assertEqual(helper.SAFE_ENVIRONMENT, inspect_backend.call_args.kwargs["env"])
            if rule.exists():
                rule.unlink()

    def test_backend_query_failure_does_not_enable_remembered_authorization(self):
        for failure in (OSError("fixture"), helper.subprocess.TimeoutExpired("fixture", 1)):
            with mock.patch.object(helper, "validate_installed_executable"), \
                 mock.patch.object(helper.subprocess, "run", side_effect=failure):
                self.assertFalse(helper.remember_authorization_supported())
        with mock.patch.object(helper, "validate_installed_executable",
                               side_effect=helper.HelperError("fixture")):
            self.assertFalse(helper.remember_authorization_supported())

    def test_invalid_caller_still_prevents_backend_lookup_or_new_grant(self):
        with mock.patch.object(helper, "validate_caller_identity", side_effect=helper.HelperError("fixture")), \
             mock.patch.object(helper, "validate_installation"), \
             mock.patch.object(helper.subprocess, "run") as inspect_backend, \
             mock.patch.object(helper, "install_user_authorization") as install, \
             mock.patch.object(helper, "log_session_startup_failure"), \
             mock.patch.object(helper.sys, "stderr", io.StringIO()):
            self.assertEqual(1, helper.main(["helper", "session"]))
        inspect_backend.assert_not_called()
        install.assert_not_called()
        self.assertEqual([], list(self.directory.iterdir()))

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
             mock.patch.object(helper, "revoke_legacy_authorizations"), \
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
        with mock.patch.object(helper, "open_authorization_directory", side_effect=FileNotFoundError), \
             mock.patch.object(helper, "revoke_legacy_authorizations"):
            helper.revoke_user_authorizations()


if __name__ == "__main__":
    unittest.main()
