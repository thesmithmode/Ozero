"""The exact observed nft scope selector may be rendered as a path or its inode."""
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from smoke_singbox_byedpi_policy import canonical_scope_snapshot


class ScopePacketGateSnapshotTest(unittest.TestCase):
    path = "system.slice/ozero-attempt-synthetic.scope"

    def entries(self, right):
        return [
            {"table": {"family": "inet", "name": "scope-lab", "handle": 1}},
            *[
                {"rule": {"chain": "output", "handle": index, "expr": [
                    {"match": {"op": "==", "left": {"socket": {"key": "cgroupv2"}}, "right": right}},
                    {"meta": {"key": "mark", "set": 438}},
                ]}}
                for index in (2, 3)
            ],
        ]

    @staticmethod
    def text(value, level=2):
        return ("table inet scope-lab { # handle 1\n"
                f"  socket cgroupv2 level {level} {value} accept # handle 2\n"
                f"  socket cgroupv2 level {level} {value} accept # handle 3\n"
                "}")

    def test_exact_live_path_and_deleted_scope_numeric_renderings_are_equal(self):
        with TemporaryDirectory() as temporary:
            root = Path(temporary)
            scope = root / self.path
            scope.mkdir(parents=True)
            inode = scope.stat().st_ino
            live = canonical_scope_snapshot(
                self.entries(self.path), self.text(f'"{self.path}"'), self.path, inode, root,
            )
            scope.rmdir()
            retired = canonical_scope_snapshot(
                self.entries(str(inode)), self.text(str(inode)), self.path, inode, root,
            )
            self.assertEqual(live, retired)
            explicit = canonical_scope_snapshot(
                self.entries(str(inode)), self.text(str(inode)).replace("level 2 ", "level 2 == "),
                self.path, inode, root,
            )
            # Do not erase the textual operator representation when comparing.
            self.assertNotEqual(retired, explicit)
            changed = self.entries(str(inode))
            changed[2]["rule"]["expr"][1]["meta"]["set"] = 439
            self.assertNotEqual(
                retired, canonical_scope_snapshot(changed, self.text(str(inode)), self.path, inode, root),
            )

    def test_different_scope_id_level_or_missing_rule_cannot_match(self):
        with TemporaryDirectory() as temporary:
            root = Path(temporary)
            scope = root / self.path
            scope.mkdir(parents=True)
            inode = scope.stat().st_ino
            for entries, text in (
                (self.entries(str(inode + 1)), self.text(str(inode + 1))),
                (self.entries(str(inode)), self.text(str(inode), level=1)),
                (self.entries(str(inode)), self.text(f'"{inode}"')),
                (self.entries(str(inode))[:-1], self.text(str(inode))),
                (self.entries(self.path), self.text(f'"{self.path}"')),
            ):
                expected = inode + 1 if entries[1]["rule"]["expr"][0]["match"]["right"] == self.path else inode
                with self.subTest(entries=entries, text=text):
                    with self.assertRaises(RuntimeError):
                        canonical_scope_snapshot(entries, text, self.path, expected, root)
