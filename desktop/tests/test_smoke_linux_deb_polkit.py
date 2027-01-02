"""Pure safety checks for the authentic installed Polkit fixture.
Real PAM, TUN and packet routing are exercised separately in the installed CI lane.
"""
from contextlib import nullcontext
import io
import os
import stat
import subprocess
import unittest
from types import SimpleNamespace
from unittest.mock import call, patch

import smoke_linux_deb_polkit as lab


class PolkitFixtureTest(unittest.TestCase):
    def test_lifecycle_failure_categories_do_not_disclose_unknown_details(self):
        self.assertEqual(lab.lifecycle_failure_category("Stored authorization unexpectedly prompted again"),
                         "STORED_AUTHORIZATION_PROMPTED")
        self.assertEqual(lab.lifecycle_failure_category("Authentic Polkit VPN lifecycle did not finish"),
                         "LIFECYCLE_TIMEOUT")
        self.assertEqual(lab.lifecycle_failure_category("More than one authentication window is visible"),
                         "MULTIPLE_AUTH_WINDOWS")
        self.assertEqual(lab.lifecycle_failure_category("The packaged launcher has already exited"),
                         "LAUNCHER_EXITED")
        self.assertIsNone(lab.lifecycle_failure_category("private process or credential"))

    def test_only_categorical_markers_are_forwarded(self):
        raw = "\n".join([
            "a private token or password",
            "OZERO_POLKIT_AGENT_EXIT_BEFORE_PROMPT=84",
            "OZERO_POLKIT_PASSWORD_SUBMITTED raw-private-data",
            "OZERO_INSTALLED_LINUX_HELPER_DIAGNOSTIC=private token",
            "OZERO_INSTALLED_VPN_CODE AUTH_AGENT_REQUEST_REJECTED",
            "OZERO_INSTALLED_LINUX_VPN_STAGE=real-polkit-agent-required",
        ])
        self.assertEqual(lab.fixed_markers(raw), [
            "OZERO_POLKIT_AGENT_EXIT_BEFORE_PROMPT=84",
            "OZERO_INSTALLED_VPN_CODE AUTH_AGENT_REQUEST_REJECTED",
            "OZERO_INSTALLED_LINUX_VPN_STAGE=real-polkit-agent-required",
        ])

    def test_helper_diagnostic_only_exposes_allowlisted_frame(self):
        raw = ("OZERO_INSTALLED_LINUX_HELPER_DIAGNOSTIC=private credentials\n"
               "  at validate_tun_device_access(ozero-net-helper:11234)\n"
               "  at unknown_name(ozero-net-helper:123)\n"
               "  at ensure_tun_interface(/tmp/private:456)\n"
               "  at create_hev_lease(ozero-net-helper:999)\n"
               "OZERO_POLKIT_REAL_PROMPT_VISIBLE")
        self.assertEqual(lab.fixed_markers(raw), [
            "OZERO_POLKIT_HELPER_FRAME_VALIDATE_TUN_DEVICE_ACCESS=11234",
            "OZERO_POLKIT_REAL_PROMPT_VISIBLE",
        ])

    def test_synthetic_group_only_matches_required_nonroot_tun_group(self):
        for mode, device_gid, runner_gid, expected in (
            (0o666, 1001, 1001, 65534), (0o660, 1001, 1001, 1001),
            (0o660, 0, 0, 65534), (0o660, 1001, 1002, 65534),
            (0o640, 1001, 1001, 65534), (0o600, 1001, 1001, 65534),
        ):
            info = SimpleNamespace(st_mode=mode, st_gid=device_gid)
            self.assertEqual(lab.fixture_primary_gid(info, 65534, runner_gid), expected)
        self.assertEqual(lab.fixture_primary_gid(None, 65534, 1001), 65534)

    def test_window_search_requires_both_exact_title_and_owner(self):
        result = SimpleNamespace(stdout="123\n", returncode=0)
        with patch.object(lab.subprocess, "run", return_value=result) as command:
            self.assertEqual(lab.output_windows(42), ["123"])
            self.assertEqual(command.call_args.args[0], [
                "xdotool", "search", "--onlyvisible", "--all", "--pid", "42", "--name", "^Ozero$",
            ])
            result.stdout = "123\n456\n"
            with self.assertRaises(RuntimeError):
                lab.output_windows(42)

    def test_displayfd_requires_complete_bounded_server_reply(self):
        server = SimpleNamespace(stdout=SimpleNamespace(fileno=lambda: 10))
        with patch.object(lab.select, "select", return_value=([server.stdout], [], [])):
            for chunks, expected in (([b"0\n"], ":0"), ([b"11", b"2", b"\n"], ":112")):
                with patch.object(lab.os, "read", side_effect=chunks):
                    self.assertEqual(lab.display_number(server), expected)
            for chunks in ([b""], [b"11", b""], [b"65535\n"], [b":11\n"], [b"host\n"], [b"123456"]):
                with patch.object(lab.os, "read", side_effect=chunks), self.assertRaises(RuntimeError):
                    lab.display_number(server)
        with patch.object(lab.select, "select", return_value=([], [], [])), \
             self.assertRaisesRegex(RuntimeError, "timed out"):
            lab.display_number(server)

    def test_xvfb_is_isolated_and_reaped_even_after_failed_probe(self):
        with patch.object(lab.subprocess, "Popen") as launch, \
             patch.object(lab, "write_authority") as authority, \
             patch.object(lab, "display_number", return_value=":112"), \
             patch.object(lab, "display_accessible", side_effect=[False, True]) as access, \
             patch.object(lab, "stage"):
            server = launch.return_value.__enter__.return_value
            server.poll.return_value = None
            with self.assertRaisesRegex(RuntimeError, "probe failed"), lab.private_display() as env:
                args = launch.call_args.args[0]
                self.assertIn("-noreset", args)
                self.assertEqual(args[args.index("-nolisten") + 1], "tcp")
                self.assertNotIn("-ac", args)
                self.assertEqual(args[args.index("-auth") + 1], str(authority.call_args_list[0].args[0]))
                self.assertEqual(env["DISPLAY"], ":112")
                self.assertEqual(env["XAUTHORITY"], str(authority.call_args_list[1].args[0]))
                self.assertEqual(access.call_args_list[0].args[0]["XAUTHORITY"], os.devnull)
                self.assertEqual(access.call_args_list[1].args[0], env)
                server.terminate.assert_not_called()
                raise RuntimeError("probe failed")
            server.terminate.assert_called_once()
            server.wait.assert_called_once_with(timeout=5)

    def test_inaccessible_or_unprotected_display_never_reaches_agent(self):
        for checks in ([True], [False, False]):
            with patch.object(lab.subprocess, "Popen") as launch, \
                 patch.object(lab, "write_authority"), patch.object(lab, "stage"), \
                 patch.object(lab, "display_number", return_value=":112"), \
                 patch.object(lab, "display_accessible", side_effect=checks):
                server = launch.return_value.__enter__.return_value
                server.poll.return_value = None
                with self.assertRaisesRegex(RuntimeError, "Private X server"), lab.private_display():
                    self.fail("unverified display used")
                server.wait.assert_called_once_with(timeout=5)

    def test_exit_80_is_never_service_denial_and_never_retries_authentication(self):
        for service in (True, False):
            with patch.object(lab.subprocess, "Popen") as launch, \
                 patch.object(lab, "require_active_session"), patch.object(lab, "wait_prompt", return_value=None), \
                 patch.object(lab, "display_accessible", return_value=False), patch.object(lab, "stage") as stage:
                process = launch.return_value.__enter__.return_value
                process.returncode = 80
                with self.assertRaisesRegex(RuntimeError, "GTK initialization"):
                    lab.check_prompt(None, service=service)
                launch.assert_called_once()
                self.assertEqual(stage.call_args_list, [call("OZERO_POLKIT_AGENT_EXIT_BEFORE_PROMPT=80"),
                                                        call("OZERO_POLKIT_DISPLAY_UNREACHABLE")])

    def test_only_active_probe_gets_credential_via_stdin(self):
        payload = b"x" * 32 + b"\n"
        for service in (True, False):
            stream = io.BytesIO(b"go\n" + payload)
            with patch.dict(os.environ, {}, clear=True), patch.object(lab, "require_private_network"), \
                 patch.object(lab, "require_active_session"), patch.object(lab, "session_for_pid", return_value=None), \
                 patch.object(lab.sys, "stdin", SimpleNamespace(buffer=stream)), patch.object(lab, "run_menu"), \
                 patch.object(lab, "stage"), patch.object(lab, "private_display", return_value=nullcontext({})), \
                 patch.object(lab.subprocess, "run", return_value=SimpleNamespace(returncode=0)) as probe:
                lab.worker(service, "namespace", "launcher", "menu")
                self.assertEqual(probe.call_args.kwargs["input"], b"" if service else payload)
                self.assertNotIn("x" * 32, str(probe.call_args.args))
                self.assertNotIn("x" * 32, str(probe.call_args.kwargs["env"]))
                if service:
                    self.assertEqual(stream.tell(), 0)
        for invalid in (b"", b"x" * 32, b"x" * 33 + b"\n", b"x" * 31 + b" \n"):
            with self.assertRaisesRegex(RuntimeError, "^Invalid synthetic credential pipe$"):
                lab.read_fixture_password(io.BytesIO(invalid))


class PolkitRetainedProcessDiagnosticTest(unittest.TestCase):
    def test_retained_fixture_identity_is_exact_and_anonymized(self):
        cases = (
            ((1234, 1234, 1234, 1234), "0::/user.slice/user-1234.slice/session-7.scope\n", 1234, "MATCH", "MATCH"),
            ((12345, 12345, 12345, 12345), "0::/user.slice/user-12345.slice/session-7.scope\n", 1234, "OTHER", "OTHER"),
            ((1234, 1234, 1234, 1234), "0::/user.slice/user-12345.slice/session-7.scope\n", 1234, "MATCH", "OTHER"),
            (FileNotFoundError(), FileNotFoundError(), 1234, "UNKNOWN", "UNKNOWN"),
            ((1234, 1234, 1234, 1234), "0::/user.slice/user-1234.slice\n", None, "UNKNOWN", "UNKNOWN"),
        )
        for uids, groups, fixture_uid, uid_result, slice_result in cases:
            with self.subTest(uid_result=uid_result, slice_result=slice_result), \
                 patch.object(lab, "process_identity", side_effect=uids if isinstance(uids, Exception) else None,
                              return_value=("private", 1, uids)), \
                 patch.object(lab.Path, "read_text", side_effect=groups if isinstance(groups, Exception) else None,
                              return_value=groups), patch.object(lab, "stage") as stage:
                lab.report_retained_fixture_identity("123", fixture_uid)
            self.assertEqual(stage.call_args_list, [call("OZERO_POLKIT_RETAINED_FIXTURE_UID_" + uid_result),
                                                    call("OZERO_POLKIT_RETAINED_FIXTURE_SLICE_" + slice_result)])

    def test_retained_process_diagnostics_never_emit_names_or_pids(self):
        with patch.object(lab.Path, "read_bytes", side_effect=[b"Xvfb\n", b"java\n", b"private-data\n", FileNotFoundError]), \
             patch.object(lab, "report_retained_process_state") as state, \
             patch.object(lab, "report_retained_process_origin") as origin, \
             patch.object(lab, "report_retained_executable_and_uid") as details, \
             patch.object(lab, "report_retained_user_context") as user_context, \
             patch.object(lab, "report_retained_resource_location") as resource, \
             patch.object(lab, "report_retained_fixture_identity") as fixture_identity, \
             patch.object(lab, "stage") as stage:
            lab.report_retained_processes("123\n456\n789\n101\n", "service.service", "login.service", 1234)
        self.assertEqual(stage.call_args_list, [call("OZERO_POLKIT_RETAINED_XVFB"),
                                                call("OZERO_POLKIT_RETAINED_JAVA"),
                                                call("OZERO_POLKIT_RETAINED_OTHER")])
        self.assertEqual(state.call_args_list, [call("123"), call("456"), call("789")])
        self.assertEqual(origin.call_args_list, [call("123", "service.service", "login.service"),
                                                 call("456", "service.service", "login.service"),
                                                 call("789", "service.service", "login.service")])
        self.assertEqual(details.call_args_list, [call("123"), call("456"), call("789")])
        self.assertEqual(user_context.call_args_list, [call("123"), call("456"), call("789")])
        self.assertEqual(resource.call_args_list, [call("123"), call("456"), call("789")])
        self.assertEqual(fixture_identity.call_args_list, [call("123", 1234), call("456", 1234), call("789", 1234)])

    def test_retained_resource_location_reports_only_fixed_categories(self):
        for path, group, expected in (
            ("/usr/bin/private", "0::/system.slice/private.service\n", ("SYSTEM_BIN", "SYSTEM_SERVICE")),
            ("/home/private-user/file", "0::/user.slice/private.scope\n", ("OTHER", "USER_SCOPE")),
            ("/usr/bin/private", "0::/user.slice/user-1000.slice/user@1000.service/app.slice/private.scope\n",
             ("SYSTEM_BIN", "USER_SCOPE")),
            (FileNotFoundError(), FileNotFoundError(), ("UNKNOWN", "UNKNOWN")),
        ):
            with self.subTest(expected=expected), \
                 patch.object(lab.os, "readlink", side_effect=path if isinstance(path, Exception) else None,
                              return_value=path), \
                 patch.object(lab.Path, "read_text", side_effect=group if isinstance(group, Exception) else None,
                              return_value=group), patch.object(lab, "stage") as stage:
                lab.report_retained_resource_location("123")
            self.assertEqual(stage.call_args_list, [call("OZERO_POLKIT_RETAINED_LOCATION_" + expected[0]),
                                                    call("OZERO_POLKIT_RETAINED_UNIT_" + expected[1])])

    def test_retained_origin_only_reports_fixed_cgroup_and_parent_categories(self):
        for cgroup, parent, expected in (
            ("0::/system.slice/login.service\n", ("systemd", 1, (0,)), ("LOGIN", "SYSTEMD")),
            ("0::/system.slice/service.service\n", ("private-name", 1, (0,)), ("SERVICE", "OTHER")),
            ("0::/system.slice/login.service-extra\n", FileNotFoundError(), ("OTHER", "UNKNOWN")),
            (FileNotFoundError(), FileNotFoundError(), ("UNKNOWN", "UNKNOWN")),
        ):
            with self.subTest(expected=expected), \
                 patch.object(lab.Path, "read_text", side_effect=cgroup if isinstance(cgroup, Exception) else None,
                              return_value=cgroup), \
                 patch.object(lab, "process_identity", side_effect=[("private", 42, (0,)), parent]), \
                 patch.object(lab, "stage") as stage:
                lab.report_retained_process_origin("123", "service.service", "login.service")
            self.assertEqual(stage.call_args_list, [call("OZERO_POLKIT_RETAINED_CGROUP_" + expected[0]),
                                                    call("OZERO_POLKIT_RETAINED_PARENT_" + expected[1])])

    def test_retained_process_state_diagnostics_are_fixed_and_fail_closed(self):
        for status, expected in (("State:\tZ (zombie)\n", "ZOMBIE"),
                                 ("State:\tS (sleeping)\n", "SLEEPING"),
                                 ("State:\tR (running)\n", "RUNNING"),
                                 ("State:\tT (stopped)\n", "STOPPED"),
                                 ("State:\tprivate\n", "OTHER"),
                                 ("private data", "UNKNOWN"),
                                 (FileNotFoundError(), "UNKNOWN")):
            with self.subTest(expected=expected), \
                 patch.object(lab.Path, "read_text", side_effect=status if isinstance(status, Exception) else None,
                              return_value=status), patch.object(lab, "stage") as stage:
                lab.report_retained_process_state("123")
                stage.assert_called_once_with("OZERO_POLKIT_RETAINED_STATE_" + expected)

    def test_retained_executable_and_uid_diagnostics_are_fixed_and_fail_closed(self):
        for executable, identity, expected in (
            ("/usr/lib/systemd/systemd", ("private", 1, (1000,)), ("SYSTEMD", "NONROOT")),
            ("/usr/bin/dbus-broker", ("private", 1, (0,)), ("DBUS_BROKER", "ROOT")),
            ("/private/name", ("private", 1, ()), ("OTHER", "UNKNOWN")),
            (FileNotFoundError(), FileNotFoundError(), ("UNKNOWN", "UNKNOWN")),
        ):
            with self.subTest(expected=expected), \
                 patch.object(lab.os, "readlink", side_effect=executable if isinstance(executable, Exception) else None,
                              return_value=executable), \
                 patch.object(lab, "process_identity", side_effect=identity if isinstance(identity, Exception) else None,
                              return_value=identity), patch.object(lab, "stage") as stage:
                lab.report_retained_executable_and_uid("123")
            self.assertEqual(stage.call_args_list, [call("OZERO_POLKIT_RETAINED_EXE_" + expected[0]),
                                                    call("OZERO_POLKIT_RETAINED_UID_" + expected[1])])

    def test_busy_account_diagnostics_only_report_fixture_uid_and_fixed_roles(self):
        entries = [lab.Path("/proc/123"), lab.Path("/proc/456"), lab.Path("/proc/789"),
                   lab.Path("/proc/private")]
        identities = [("python3", 1, (1234, 1234, 1234, 1234)),
                      ("private-name", 1, (1234, 1234, 1234, 1234)),
                      ("systemd", 1, (999, 999, 999, 999))]
        with patch.object(lab.Path, "iterdir", return_value=entries), \
             patch.object(lab, "process_identity", side_effect=identities), \
             patch.object(lab, "stage") as stage:
            lab.report_busy_account_processes(1234)
        self.assertEqual(stage.call_args_list, [call("OZERO_POLKIT_ACCOUNT_PROCESS_PYTHON"),
                                                call("OZERO_POLKIT_ACCOUNT_PROCESS_OTHER")])


class PolkitFixtureLifecycleTest(unittest.TestCase):
    def test_session_env_alone_never_proves_actual_local_seat(self):
        actual = {"Active": "yes", "Remote": "no", "User": str(os.getuid()), "Seat": "seat0", "VTNr": "0"}
        seat = {"ActiveSession": "fixture", "CanTTY": "no"}
        with patch.dict(os.environ, {"XDG_SESSION_ID": "fixture"}), \
             patch.object(lab, "fields", side_effect=[seat, actual]), \
             patch.object(lab, "session_for_pid", return_value="fixture"):
            lab.require_active_session(42)
        for wrong, actual_id in ((dict(actual, Seat=""), "fixture"), (actual, None)):
            with patch.dict(os.environ, {"XDG_SESSION_ID": "fixture"}), \
                 patch.object(lab, "fields", side_effect=[seat, wrong]), \
                 patch.object(lab, "session_for_pid", return_value=actual_id):
                with self.assertRaises(RuntimeError):
                    lab.require_active_session(42)

    def test_namespace_identity_and_no_external_interface_are_mandatory(self):
        a = SimpleNamespace(st_dev=1, st_ino=2)
        b = SimpleNamespace(st_dev=1, st_ino=3)
        name = "ozero-polkit-0123456789"
        with patch.object(lab.os, "stat", side_effect=[a, a]), \
             patch.object(lab.socket, "if_nameindex", return_value=[(1, "lo")]), \
             patch.object(lab, "require_matching_net_sysfs") as matching:
            lab.require_private_network(name)
        matching.assert_called_once_with([(1, "lo")])
        for identities, links in (([a, b], [(1, "lo")]), ([a, a], [(1, "lo"), (2, "eth0")])):
            with patch.object(lab.os, "stat", side_effect=identities), \
                 patch.object(lab.socket, "if_nameindex", return_value=links):
                with self.assertRaises(RuntimeError):
                    lab.require_private_network(name)

    def test_target_sysfs_matches_netlink_identity_and_no_host_devices(self):
        import tempfile
        with tempfile.TemporaryDirectory() as directory:
            class_net = lab.Path(directory)
            loopback = class_net / "lo"
            loopback.mkdir()
            (loopback / "ifindex").write_text("1\n")
            lab.require_matching_net_sysfs([(1, "lo")], class_net)
            with self.assertRaisesRegex(RuntimeError, "differs from netlink"):
                lab.require_matching_net_sysfs([(2, "lo")], class_net)
            host_eth = class_net / "eth0"
            host_eth.mkdir()
            (host_eth / "ifindex").write_text("2\n")
            with self.assertRaisesRegex(RuntimeError, "differs from netlink"):
                lab.require_matching_net_sysfs([(1, "lo")], class_net)
            (host_eth / "ifindex").unlink()
            with self.assertRaisesRegex(RuntimeError, "cannot inspect"):
                lab.require_matching_net_sysfs([(1, "lo")], class_net)

    def test_sysfs_bind_preserves_real_parent_cgroup_and_seat(self):
        target = lab.Path("/isolated/net-sysfs")
        value = lab.bind_private_net_sysfs(target)
        self.assertEqual(value, "--property=BindReadOnlyPaths="
                         "/isolated/net-sysfs/class/net:/sys/class/net "
                         "/isolated/net-sysfs/devices/virtual/net:/sys/devices/virtual/net")
        self.assertNotIn(":/sys ", value)
        self.assertNotIn("cgroup", value)
        self.assertNotIn("tty", value)

    def test_password_window_is_the_live_exact_installed_agent_child(self):
        launcher = SimpleNamespace(pid=100, poll=lambda: None)
        uid = os.getuid()
        verified = (lab.Path(lab.AGENT).name[:15], 100, (uid, uid, uid, uid))
        with patch.object(lab, "run", return_value=SimpleNamespace(stdout="200\n")), \
             patch.object(lab, "process_identity", return_value=verified), \
             patch.object(lab, "require_active_session") as check, \
             patch.object(lab.os, "readlink", side_effect=PermissionError):
            self.assertEqual(lab.verify_lifecycle_agent("123", launcher), 200)
            check.assert_called_once_with(200)
        for bad in (("foreign", 100, (uid,) * 4), (verified[0], 300, (uid,) * 4),
                    (verified[0], 100, (uid + 1,) * 4), (verified[0], 100, (uid,))):
            with patch.object(lab, "run", return_value=SimpleNamespace(stdout="200\n")), \
                 patch.object(lab, "process_identity", return_value=bad):
                with self.assertRaises(RuntimeError):
                    lab.verify_lifecycle_agent("123", launcher)

    def test_success_requires_saved_authorization_and_complete_lifecycle(self):
        mode = "OZERO_INSTALLED_LINUX_VPN_STAGE=real-polkit-agent-required"
        complete = "OZERO_INSTALLED_LINUX_VPN_LIFECYCLE_OK"
        lab.require_lifecycle_evidence(0, {}, {mode, complete})
        for result, prompts, markers in [
            (1, {42: "100"}, {mode, complete}),
            (0, {42: "100"}, {mode, complete}),
            (0, {}, {complete}),
            (0, {}, {mode}),
        ]:
            with self.assertRaises(RuntimeError):
                lab.require_lifecycle_evidence(result, prompts, markers)

    def test_legacy_requires_real_prompt_and_complete_lifecycle(self):
        mode = "OZERO_INSTALLED_LINUX_VPN_STAGE=real-polkit-agent-required"
        complete = "OZERO_INSTALLED_LINUX_VPN_LIFECYCLE_OK"
        lab.require_lifecycle_evidence(0, {42: "100"}, {mode, complete}, legacy=True)
        for result, prompts, markers in [
            (1, {42: "100"}, {mode, complete}),
            (0, {}, {mode, complete}),
            (0, {42: "100"}, {complete}),
            (0, {42: "100"}, {mode}),
        ]:
            with self.assertRaises(RuntimeError):
                lab.require_lifecycle_evidence(result, prompts, markers, legacy=True)

    def test_legacy_only_responds_once_to_each_verified_lifecycle_agent(self):
        submitted = {}
        application = unittest.mock.Mock()
        with patch.object(lab, "verify_lifecycle_agent", return_value=200) as verify, \
             patch.object(lab, "respond_to_prompt") as respond, \
             patch.object(lab, "reject_unexpected_prompt") as reject, patch.object(lab, "stage"):
            self.assertTrue(lab.inspect_lifecycle_window("123", application, submitted, b"fixture", legacy=True))
            self.assertTrue(lab.inspect_lifecycle_window("123", application, submitted, b"fixture", legacy=True))
            with self.assertRaisesRegex(RuntimeError, "authentication attempt was rejected"):
                lab.inspect_lifecycle_window("456", application, submitted, b"fixture", legacy=True)
        self.assertEqual(submitted, {200: "123"})
        self.assertEqual(verify.call_count, 3)
        respond.assert_called_once_with("123", b"fixture")
        reject.assert_not_called()

    def test_expected_backend_never_silently_downgrades_modern_acceptance(self):
        for requested, observed, legacy in (("LOCAL", "LOCAL", True), ("JS", "JS", False),
                                             ("JS", "LOCAL", None), ("LOCAL", "JS", None),
                                             ("LOCAL", "UNKNOWN", None), ("other", "LOCAL", None)):
            with self.subTest(requested=requested, observed=observed), \
                 patch.dict(lab.os.environ, {"OZERO_POLKIT_EXPECT_BACKEND": requested}), \
                 patch.object(lab, "report_active_polkit_backend", return_value=observed):
                if legacy is None:
                    with self.assertRaises(RuntimeError):
                        lab.require_expected_backend()
                else:
                    self.assertEqual(lab.require_expected_backend(), legacy)

    def test_legacy_requires_no_persistent_grant_and_actual_verifier_rejection(self):
        with patch.object(lab, "report_current_grant", return_value=("MISSING", "REJECTED")), \
             patch.object(lab, "stage") as stage:
            lab.require_no_legacy_grant()
            stage.assert_called_once_with("OZERO_POLKIT_LEGACY_NO_PERSISTENT_GRANT")
        for observed in (("SAFE", "VALID"), ("MISSING", "VALID"), ("MISSING", "UNKNOWN"),
                         ("UNSAFE", "REJECTED")):
            with self.subTest(observed=observed), patch.object(lab, "report_current_grant", return_value=observed):
                with self.assertRaises(RuntimeError):
                    lab.require_no_legacy_grant()

    def test_unexpected_verified_prompt_is_cancelled_and_still_fails(self):
        application = unittest.mock.Mock()
        with patch.object(lab, "focus_window") as focus, patch.object(lab, "run") as command, \
             patch.object(lab, "report_polkit_package_version") as diagnostic, \
             patch.object(lab, "report_polkit_backend_and_rule") as backend, \
             patch.object(lab, "report_polkit_backend_packages") as packages, \
             patch.object(lab, "report_active_polkit_backend") as active_backend, \
             patch.object(lab, "report_current_grant") as grant:
            with self.assertRaisesRegex(RuntimeError, "Stored authorization unexpectedly prompted again"):
                lab.reject_unexpected_prompt("123", application)
        focus.assert_called_once_with("123")
        command.assert_called_once_with(["xdotool", "key", "Escape"])
        application.wait.assert_called_once_with(timeout=10)
        diagnostic.assert_called_once_with()
        backend.assert_called_once_with()
        packages.assert_called_once_with()
        active_backend.assert_called_once_with()
        grant.assert_called_once_with()

    def test_running_authority_reports_only_known_backend_names(self):
        for result, marker in (
            (SimpleNamespace(returncode=0, stdout=b's "local"\n'), "LOCAL"),
            (SimpleNamespace(returncode=0, stdout=b's "js"\n'), "JS"),
            (SimpleNamespace(returncode=1, stdout=b's "js"\n'), "UNKNOWN"),
            (SimpleNamespace(returncode=0, stdout=b's "private"\n'), "UNKNOWN"),
            (lab.subprocess.TimeoutExpired("private", 3), "UNKNOWN"),
        ):
            with patch.object(lab.subprocess, "run", side_effect=[result]) as query, \
                 patch.object(lab, "stage") as stage:
                lab.report_active_polkit_backend()
            self.assertEqual(query.call_args.args[0][-1], "BackendName")
            stage.assert_called_once_with("OZERO_POLKIT_ACTIVE_BACKEND_" + marker)

    def test_current_grant_diagnostic_reports_fixed_file_and_verifier_states(self):
        for metadata, result, expected in (
            (SimpleNamespace(st_mode=stat.S_IFREG | 0o644, st_uid=0, st_nlink=1), 0, ("SAFE", "VALID")),
            (SimpleNamespace(st_mode=stat.S_IFREG | 0o666, st_uid=0, st_nlink=1), 1, ("UNSAFE", "REJECTED")),
            (FileNotFoundError(), subprocess.TimeoutExpired("verifier", 5), ("MISSING", "UNKNOWN")),
        ):
            with self.subTest(expected=expected), patch.object(lab.os, "getuid", return_value=1234), \
                 patch.object(lab.pwd, "getpwuid", return_value=SimpleNamespace(pw_name="synthetic")), \
                 patch.object(lab.os, "lstat", side_effect=metadata if isinstance(metadata, Exception) else None,
                              return_value=metadata), \
                 patch.object(lab.subprocess, "run", side_effect=result if isinstance(result, Exception) else None,
                              return_value=SimpleNamespace(returncode=result)), patch.object(lab, "stage") as stage:
                lab.report_current_grant()
            self.assertEqual(stage.call_args_list, [call("OZERO_POLKIT_GRANT_FILE_" + expected[0]),
                                                    call("OZERO_POLKIT_GRANT_CALLER_" + expected[1])])

    def test_backend_package_markers_report_only_installed_state(self):
        status = ("Package: polkitd-pkla\nStatus: install ok installed\n\n"
                  "Package: libpolkit-backend-1-0\nStatus: deinstall ok config-files\n")
        with patch.object(lab.Path, "read_text", return_value=status), patch.object(lab, "stage") as stage:
            lab.report_polkit_backend_packages()
        self.assertEqual(stage.call_args_list, [call("OZERO_POLKIT_PKLA_PACKAGE_INSTALLED"),
                                                call("OZERO_POLKIT_BACKEND_LIBRARY_ABSENT")])

    def test_polkit_package_diagnostic_only_emits_fixed_version_categories(self):
        for result, expected in (
            (SimpleNamespace(returncode=0, stdout="0.105-33ubuntu0.1"), "OZERO_POLKIT_PACKAGE_VERSION_0_105"),
            (SimpleNamespace(returncode=0, stdout="124-2"), "OZERO_POLKIT_PACKAGE_VERSION_OTHER"),
            (SimpleNamespace(returncode=1, stdout="private account"), "OZERO_POLKIT_PACKAGE_VERSION_UNKNOWN"),
            (SimpleNamespace(returncode=0, stdout="0.105-private account"), "OZERO_POLKIT_PACKAGE_VERSION_UNKNOWN"),
        ):
            with self.subTest(expected=expected), patch.object(lab.subprocess, "run", return_value=result), \
                 patch.object(lab, "stage") as stage:
                lab.report_polkit_package_version()
                stage.assert_called_once_with(expected)

    def test_grant_diagnostic_uses_unprivileged_polkit_account_and_fixed_output(self):
        for result, marker in ((0, "OZERO_POLKIT_GRANT_POLKITD_READABLE"),
                               (1, "OZERO_POLKIT_GRANT_POLKITD_UNREADABLE")):
            with self.subTest(result=result), \
                 patch.object(lab.pwd, "getpwnam", return_value=SimpleNamespace(pw_uid=999)), \
                 patch.object(lab.subprocess, "run", return_value=SimpleNamespace(returncode=result)) as run, \
                 patch.object(lab, "stage") as stage:
                lab.report_polkit_grant_access("synthetic")
                run.assert_called_once_with(
                    ["/usr/sbin/runuser", "-u", "polkitd", "--", "/usr/libexec/ozero/ozero-auth-verify", "synthetic"],
                    capture_output=True, timeout=5, check=False)
                stage.assert_called_once_with(marker)

    def test_busy_synthetic_account_is_retried_without_forced_deletion(self):
        account = SimpleNamespace(pw_uid=1234)
        with patch.object(lab, "synthetic_account", side_effect=[account, account, account, None]), \
             patch.object(lab.subprocess, "run", side_effect=[
                 SimpleNamespace(returncode=8), SimpleNamespace(returncode=0),
             ]) as command, patch.object(lab.time, "sleep") as sleep, patch.object(lab, "stage"):
            lab.retire_fixture_account("synthetic", lab.Path("/fixture/home"), 1234, account)
        self.assertEqual([call.args[0] for call in command.call_args_list],
                         [["userdel", "--remove", "synthetic"]] * 2)
        sleep.assert_called_once_with(.25)

    def test_namespace_cleanup_signals_only_verified_fixture_processes(self):
        account = SimpleNamespace(pw_uid=1234)
        namespace = "ozero-polkit-0123456789"
        identity = SimpleNamespace(st_dev=1, st_ino=2)
        other = SimpleNamespace(st_dev=1, st_ino=3)
        with patch.object(lab, "synthetic_account", return_value=account), \
             patch.object(lab, "run", return_value=SimpleNamespace(stdout="101 102 103 104")), \
             patch.object(lab.os, "pidfd_open", side_effect=[11, 12, 13, 14]), \
             patch.object(lab.os, "stat", side_effect=[identity, identity, identity, other, identity]), \
             patch.object(lab, "process_identity", side_effect=[
                 ("private", 1, (1234,) * 4), ("private", 1, (1234, 0, 1234, 1234)),
                 ("private", 1, (1234,) * 4), ("private", 1, (999,) * 4)]), \
             patch.object(lab.signal, "pidfd_send_signal") as send, patch.object(lab.os, "close") as close:
            lab.terminate_fixture_namespace_processes("ozeroauth0123456789", lab.Path("/fixture/home"), 1234,
                                                      account, namespace, "/run/netns/" + namespace)
        send.assert_called_once_with(11, lab.signal.SIGKILL)
        self.assertEqual(close.call_count, 4)

    def test_userdel_rejects_replaced_identity_and_unconfirmed_removal(self):
        account = SimpleNamespace(pw_uid=1234)
        replacement = SimpleNamespace(pw_uid=4321)
        for sequence, result in (
            ([replacement], 0), ([account, replacement], 8), ([account, account], 0),
            ([account, account], 12), ([account, None], 12),
        ):
            with self.subTest(sequence=sequence, result=result), \
                 patch.object(lab, "synthetic_account", side_effect=sequence), \
                 patch.object(lab.subprocess, "run", return_value=SimpleNamespace(returncode=result)) as command, \
                 patch.object(lab, "stage"), self.assertRaises(lab.FixtureAccountCleanupError):
                lab.retire_fixture_account("synthetic", lab.Path("/fixture/home"), 1234, account)
            self.assertLessEqual(command.call_count, 1)

    def test_namespace_cleanup_precedes_account_retirement_only_for_created_uid(self):
        account = SimpleNamespace(pw_uid=1234)
        home = lab.Path("/fixture/home")
        for fixture_uid in (1234, None, 4321):
            calls = []
            with self.subTest(fixture_uid=fixture_uid), \
                 patch.object(lab, "synthetic_account", return_value=account), \
                 patch.object(lab.subprocess, "run", return_value=SimpleNamespace(returncode=0)), \
                 patch.object(lab, "revoke_fixture_authorization"), \
                 patch.object(lab, "terminate_fixture_namespace_processes", side_effect=lambda *args: calls.append("namespace")), \
                 patch.object(lab, "retire_fixture_account", side_effect=lambda *args: calls.append("account")), \
                 patch.object(lab, "stage"):
                lab.cleanup_account("synthetic", "service", "login", home, 1234,
                                    "namespace", "path", fixture_uid)
            self.assertEqual(calls, ["namespace", "account"] if fixture_uid == 1234 else ["account"])

    def test_persistent_busy_account_does_not_succeed_or_spin(self):
        account = SimpleNamespace(pw_uid=1234)
        with patch.object(lab, "synthetic_account", return_value=account), \
             patch.object(lab.subprocess, "run", return_value=SimpleNamespace(returncode=8)) as command, \
             patch.object(lab.time, "monotonic", side_effect=[0, 21]), patch.object(lab.time, "sleep") as sleep, \
             patch.object(lab, "report_busy_account_processes") as diagnostic, \
             patch.object(lab, "stage"), self.assertRaisesRegex(lab.FixtureAccountCleanupError, "USERDEL_BUSY"):
            lab.retire_fixture_account("synthetic", lab.Path("/fixture/home"), 1234, account)
        command.assert_called_once()
        diagnostic.assert_called_once_with(1234)
        sleep.assert_not_called()

    def test_final_account_retirement_attempted_after_unit_stop_timeout(self):
        account = SimpleNamespace(pw_uid=1234)
        with patch.object(lab, "synthetic_account", return_value=account), \
             patch.object(lab.subprocess, "run", side_effect=[
                 lab.subprocess.TimeoutExpired("private", 15), SimpleNamespace(returncode=1),
             ]), patch.object(lab, "revoke_fixture_authorization"), \
             patch.object(lab, "retire_fixture_account") as retire, patch.object(lab, "stage") as stage, \
             self.assertRaisesRegex(lab.FixtureAccountCleanupError, "ACCOUNT_CLEANUP_FAILED"):
            lab.cleanup_account("synthetic", "service", "login", lab.Path("/fixture/home"), 1234)
        retire.assert_called_once_with("synthetic", lab.Path("/fixture/home"), 1234, account)
        self.assertIn("OZERO_POLKIT_ACCOUNT_CLEANUP_UNIT_STOP_TIMEOUT",
                      [call.args[0] for call in stage.call_args_list])

    def test_fixture_grant_is_revoked_only_after_identity_and_content_verification(self):
        account = SimpleNamespace(pw_uid=1234)
        with patch.object(lab, "synthetic_account", return_value=account), \
             patch.object(lab, "report_polkit_grant_access") as diagnostic, \
             patch.object(lab.os.path, "lexists", side_effect=[False, True, False]), \
             patch.object(lab.subprocess, "run", side_effect=[SimpleNamespace(returncode=code)
                                                             for code in (0, 0, 1)]) as command, \
             patch.object(lab, "stage") as stage:
            lab.revoke_fixture_authorization("synthetic", lab.Path("/fixture/home"), 1234, account)
        diagnostic.assert_called_once_with("synthetic")
        stage.assert_called_once_with("OZERO_POLKIT_REVOKED_GRANT_REJECTED")
        self.assertEqual([entry.args[0] for entry in command.call_args_list], [
            ["/usr/libexec/ozero/ozero-auth-verify", "synthetic"],
            ["/usr/libexec/ozero/ozero-net-helper", "revoke-authorization", "1234"],
            ["/usr/libexec/ozero/ozero-auth-verify", "synthetic"],
        ])

    def test_missing_grant_file_does_not_prove_verifier_rejection(self):
        account = SimpleNamespace(pw_uid=1234)
        for result in (0, 2, -9):
            with patch.object(lab, "synthetic_account", return_value=account), \
                 patch.object(lab, "report_polkit_grant_access"), \
                 patch.object(lab.os.path, "lexists", side_effect=[False, True, False]), \
                 patch.object(lab.subprocess, "run", side_effect=[SimpleNamespace(returncode=code)
                                                                 for code in (0, 0, result)]), \
                 self.assertRaisesRegex(lab.FixtureAccountCleanupError, "GRANT_REVOCATION_UNCONFIRMED"):
                lab.revoke_fixture_authorization("synthetic", lab.Path("/fixture/home"), 1234, account)

    def test_fixture_does_not_revoke_foreign_or_unverifiable_grants(self):
        account = SimpleNamespace(pw_uid=1234)
        for paths, result, identity in (([True], 0, account), ([False, True], 1, account),
                                        ([], 0, SimpleNamespace(pw_uid=4321))):
            with self.subTest(paths=paths, result=result), \
                 patch.object(lab, "synthetic_account", return_value=identity), \
                 patch.object(lab.os.path, "lexists", side_effect=paths), \
                 patch.object(lab.subprocess, "run", return_value=SimpleNamespace(returncode=result)) as command, \
                 self.assertRaises(lab.FixtureAccountCleanupError):
                lab.revoke_fixture_authorization("synthetic", lab.Path("/fixture/home"), 1234, account)
            self.assertFalse(any("revoke-authorization" in entry.args[0] for entry in command.call_args_list))


class PolkitDiagnosticTest(unittest.TestCase):
    def test_retained_user_context_reports_only_exact_fixed_categories(self):
        cases = (
            ("0::/user.slice/user-1234.slice/user@1234.service/app.slice/app.service\n",
             ("systemd", 1, (1234,)), "/usr/libexec/dconf-service", ("USER_MANAGER", "USER_SYSTEMD", "DCONF")),
            ("0::/user.slice/user-1234.slice/user@12345.service\n",
             ("systemd", 1, (999,)), "/private/executable", ("OTHER", "OTHER", "OTHER")),
            ("0::/user.slice/user@1234.service\n", FileNotFoundError(), "/usr/bin/dbus-daemon",
             ("USER_MANAGER", "UNKNOWN", "DBUS")),
            (FileNotFoundError(), None, FileNotFoundError(), ("UNKNOWN", "PID1", "UNKNOWN")),
        )
        for groups, parent, executable, expected in cases:
            with self.subTest(expected=expected), \
                 patch.object(lab.Path, "read_text", side_effect=groups if isinstance(groups, Exception) else None,
                              return_value=groups), \
                 patch.object(lab, "process_identity", side_effect=[("private", 1 if parent is None else 42, (1234,)), parent]), \
                 patch.object(lab.os, "readlink", side_effect=executable if isinstance(executable, Exception) else None,
                              return_value=executable), patch.object(lab, "stage") as stage:
                lab.report_retained_user_context("123")
            self.assertEqual(stage.call_args_list, [call("OZERO_POLKIT_RETAINED_USER_CGROUP_" + expected[0]),
                                                    call("OZERO_POLKIT_RETAINED_USER_PARENT_" + expected[1]),
                                                    call("OZERO_POLKIT_RETAINED_USER_EXE_" + expected[2])])

    def test_installed_backend_and_rule_diagnostics_use_fixed_categories(self):
        status = ("Package: policykit-1\nStatus: install ok installed\nVersion: 0.105-33ubuntu0.1\n\n"
                  "Package: polkitd\nStatus: install ok installed\nVersion: 124-2\n")
        for content, metadata, expected in (
            (status, SimpleNamespace(st_mode=stat.S_IFREG | 0o644, st_uid=0), ("OTHER", "SAFE")),
            (status.replace("Version: 124-2", "Version: 0.105-33"),
             SimpleNamespace(st_mode=stat.S_IFREG | 0o666, st_uid=0), ("0_105", "UNSAFE")),
            ("Package: polkitd\nStatus: deinstall ok config-files\n", FileNotFoundError(), ("ABSENT", "MISSING")),
            (PermissionError(), PermissionError(), ("UNKNOWN", "UNKNOWN")),
        ):
            with self.subTest(expected=expected), \
                 patch.object(lab.Path, "read_text", side_effect=content if isinstance(content, Exception) else None,
                              return_value=content), \
                 patch.object(lab.os, "lstat", side_effect=metadata if isinstance(metadata, Exception) else None,
                              return_value=metadata), patch.object(lab, "stage") as stage:
                lab.report_polkit_backend_and_rule()
            self.assertEqual(stage.call_args_list, [call("OZERO_POLKIT_POLKITD_PACKAGE_" + expected[0]),
                                                    call("OZERO_POLKIT_VENDOR_RULE_" + expected[1])])


if __name__ == "__main__":
    unittest.main()
