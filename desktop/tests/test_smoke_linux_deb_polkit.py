"""Pure safety checks for the authentic installed Polkit fixture.
Real PAM, TUN and packet routing are exercised separately in the installed CI lane.
"""
import os
import unittest
from types import SimpleNamespace
from unittest.mock import patch

import smoke_linux_deb_polkit as lab


class PolkitFixtureTest(unittest.TestCase):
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
             patch.object(lab.socket, "if_nameindex", return_value=[(1, "lo")]):
            lab.require_private_network(name)
        for identities, links in (([a, b], [(1, "lo")]), ([a, a], [(1, "lo"), (2, "eth0")])):
            with patch.object(lab.os, "stat", side_effect=identities), \
                 patch.object(lab.socket, "if_nameindex", return_value=links):
                with self.assertRaises(RuntimeError):
                    lab.require_private_network(name)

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

    def test_success_requires_actual_prompt_and_complete_lifecycle_not_sudo_marker(self):
        mode = "OZERO_INSTALLED_LINUX_VPN_STAGE=real-polkit-agent-required"
        complete = "OZERO_INSTALLED_LINUX_VPN_LIFECYCLE_OK"
        lab.require_lifecycle_evidence(0, {42: "100"}, {mode, complete})
        for result, prompts, markers in [
            (1, {42: "100"}, {mode, complete}),
            (0, {}, {mode, complete}),
            (0, {42: "100"}, {complete}),
            (0, {42: "100"}, {mode}),
        ]:
            with self.assertRaises(RuntimeError):
                lab.require_lifecycle_evidence(result, prompts, markers)


if __name__ == "__main__":
    unittest.main()
