import contextlib
import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_process_privileges", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperProcessPrivilegesTest(unittest.TestCase):
    uid = 1000
    gid = 1001
    pid = 4242
    start_ticks = 25

    def test_verifiers_accept_only_the_expected_runtime_and_restricted_identity(self):
        for mode in ("tunnel", "byedpi"):
            with self.subTest(mode=mode), self.patches(mode) as patches:
                self.assertTrue(self.verify(mode))
                patches.status.assert_called_once_with(self.pid)

    def test_stale_process_and_setpriv_intermediate_are_not_ready(self):
        with self.patches("tunnel") as patches:
            patches.proc_start_ticks.return_value = self.start_ticks + 1
            self.assertFalse(self.verify("tunnel"))
            patches.readlink.assert_not_called()

        for mode in ("tunnel", "byedpi"):
            with self.subTest(mode=mode), self.patches(mode) as patches:
                patches.realpath.return_value = helper.SETPRIV_PATH
                self.assertFalse(self.verify(mode))
                patches.status.assert_not_called()

    def test_missing_exited_or_wrong_runtime_is_rejected(self):
        with self.patches("tunnel") as patches:
            patches.readlink.side_effect = FileNotFoundError()
            self.assertFalse(self.verify("tunnel"))

        with self.patches("byedpi") as patches:
            patches.realpath.side_effect = OSError()
            self.assertFalse(self.verify("byedpi"))

        for mode in ("tunnel", "byedpi"):
            with self.subTest(mode=mode), self.patches(mode) as patches:
                patches.realpath.return_value = "/usr/bin/unexpected"
                with self.assertRaisesRegex(helper.HelperError, "did not execute|execute the packaged"):
                    self.verify(mode)

    def test_unavailable_status_is_unverified_and_identity_must_match(self):
        for mode in ("tunnel", "byedpi"):
            with self.subTest(mode=mode), self.patches(mode) as patches:
                patches.status.return_value = None
                self.assertFalse(self.verify(mode))

            for field, value, expected in (
                ("Uid", [str(self.uid + 1)] * 4, "did not drop"),
                ("Gid", [str(self.gid + 1)] * 4, "did not drop"),
                ("Groups", ["27"], "supplementary groups"),
                ("CapEff", None, "could not be verified"),
                ("CapEff", ["invalid"], "capability state is invalid"),
                ("CapEff", ["0"], "unexpected Linux capabilities"),
                ("NoNewPrivs", ["0"], "no-new-privileges"),
            ):
                fields = process_status(self.uid, self.gid)
                if value is None:
                    fields.pop(field)
                else:
                    fields[field] = value
                with self.subTest(mode=mode, field=field, value=value), self.patches(mode, fields) as _:
                    with self.assertRaisesRegex(helper.HelperError, expected):
                        self.verify(mode)

    def verify(self, mode):
        if mode == "byedpi":
            return helper.verify_bydpi_process_privileges(self.pid, self.start_ticks, self.uid, self.gid)
        return helper.verify_tunnel_process_privileges(
            self.pid,
            self.start_ticks,
            self.uid,
            self.gid,
            helper.AWG_GO_PATH,
            "AmneziaWG",
        )

    def patches(self, mode, fields=None):
        stack = _Patches()
        stack.proc_start_ticks = stack.enter_context(
            mock.patch.object(helper, "proc_start_ticks", return_value=self.start_ticks)
        )
        stack.readlink = stack.enter_context(mock.patch.object(helper.os, "readlink", return_value="/runtime"))
        stack.realpath = stack.enter_context(
            mock.patch.object(
                helper.os.path,
                "realpath",
                return_value=helper.BYEDPI_PATH if mode == "byedpi" else helper.AWG_GO_PATH,
            )
        )
        stack.status = stack.enter_context(
            mock.patch.object(helper, "proc_status_fields", return_value=fields or process_status(self.uid, self.gid))
        )
        return stack


class _Patches(contextlib.ExitStack):
    pass


def process_status(uid, gid):
    capability = format(helper.CAP_NET_ADMIN_MASK, "x")
    return {
        "Uid": [str(uid)] * 4,
        "Gid": [str(gid)] * 4,
        "Groups": [],
        "CapInh": [capability],
        "CapPrm": [capability],
        "CapEff": [capability],
        "CapBnd": [capability],
        "CapAmb": [capability],
        "NoNewPrivs": ["1"],
    }


if __name__ == "__main__":
    unittest.main()
