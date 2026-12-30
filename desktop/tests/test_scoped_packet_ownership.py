from types import SimpleNamespace
import unittest
from unittest import mock

if __package__:
    from . import scoped_packet_identity as scope
else:
    import scoped_packet_identity as scope


class ScopedPacketOwnershipTest(unittest.TestCase):
    def test_scope_accepts_only_the_receipt_process_as_member(self):
        relative = "system.slice/ozero-synthetic.scope"
        receipt = f"42\t/{relative}"
        proc_scope = mock.Mock()
        proc_scope.read_text.return_value = f"0::/{relative}\n"
        members = mock.Mock()
        directory = mock.MagicMock()
        directory.__truediv__.return_value = members
        for path in (directory, members):
            path.is_symlink.return_value = False
            path.stat.return_value = SimpleNamespace(st_uid=0, st_mode=0o755, st_ino=51)
        root = mock.MagicMock()
        root.__truediv__.return_value = directory
        paths = {"/proc/42/cgroup": proc_scope, "/sys/fs/cgroup": root}
        invocation = "00000000000000000000000000000001"

        with (
            mock.patch.object(scope, "Path", side_effect=paths.__getitem__),
            mock.patch.object(scope.os, "stat", return_value=SimpleNamespace(st_ino=7)),
            mock.patch.object(scope, "scope_metadata", return_value={
                "ControlGroup": f"/{relative}", "InvocationID": invocation,
            }) as metadata,
        ):
            members.read_text.return_value = "42\n"
            self.assertEqual((42, relative, invocation, 51),
                             scope.require_owned_scope(receipt, 42, "ozero-synthetic.scope", 7))
            metadata.reset_mock()
            members.read_text.return_value = "42\n43\n"
            with self.assertRaisesRegex(RuntimeError, "Unexpected member"):
                scope.require_owned_scope(receipt, 42, "ozero-synthetic.scope", 7)
            metadata.assert_not_called()
