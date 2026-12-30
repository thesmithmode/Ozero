import ast
import base64
import importlib.util
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

SOURCE = Path(__file__).resolve().parents[1] / "linux/ozero-tray.py"
SPEC = importlib.util.spec_from_file_location("ozero_tray_test_source", SOURCE)
TRAY = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(TRAY)


def line(action, enabled, labels):
    fields = [base64.b64encode(label.encode()).decode() for label in labels]
    return "\t".join([action, enabled, *fields]).encode("ascii")


class LinuxNativeTrayTest(unittest.TestCase):
    def test_gi_versions_are_requested_before_repository_import(self):
        tree = ast.parse(SOURCE.read_text(encoding="utf-8"))
        main = next(node for node in tree.body if isinstance(node, ast.FunctionDef) and node.name == "main")
        guarded = next(node for node in main.body if isinstance(node, ast.Try))
        calls = {
            (node.value.args[0].value, node.value.args[1].value): node.lineno
            for node in guarded.body
            if isinstance(node, ast.Expr)
            and isinstance(node.value, ast.Call)
            and isinstance(node.value.func, ast.Attribute)
            and node.value.func.attr == "require_version"
        }
        repository = next(
            node for node in guarded.body if isinstance(node, ast.ImportFrom) and node.module == "gi.repository"
        )
        for namespace, version in (("GdkPixbuf", "2.0"), ("Gtk", "3.0"), ("XApp", "1.0")):
            with self.subTest(namespace=namespace):
                self.assertLess(calls[(namespace, version)], repository.lineno)

    def test_localized_labels_and_disabled_actions(self):
        labels = ["Показать", "取消", "Quit\tLabel", "Ozero VPN · attente"]
        for action in TRAY.POWER_ACTIONS:
            with self.subTest(action=action):
                self.assertEqual(
                    (action, action not in {"BUSY", "UNAVAILABLE"}, labels),
                    TRAY.parse_update(line(action, "1", labels)),
                )
                self.assertEqual((action, False, labels), TRAY.parse_update(line(action, "0", labels)))

    def test_invalid_events_cannot_become_menu_actions(self):
        for payload in (b"RUN\t1", b"START\t2", b"START\t1\t%%%%\tYQ==\tYQ==\tYQ==",
                        b"START\t1\t/w==\tYQ==\tYQ==\tYQ==", b"START"):
            with self.subTest(payload=payload), self.assertRaises(ValueError):
                TRAY.parse_update(payload)

    def test_pipe_reassembles_fragmented_update_and_retires_on_oversized_input(self):
        menu_labels = ["Show", "Cancel", "Quit"]
        prefix = line("CANCEL", "1", [*menu_labels, ""])
        tooltip = "x" * (3 * ((TRAY.MAX_UPDATE - len(prefix)) // 4))
        update = line("CANCEL", "1", [*menu_labels, tooltip])
        oversized = line("CANCEL", "1", [*menu_labels, tooltip + "xxx"])
        self.assertLessEqual(len(update), TRAY.MAX_UPDATE)
        self.assertGreater(len(oversized), TRAY.MAX_UPDATE)
        gtk = Mock(init_check=Mock(return_value=(True, [])))
        icon = Mock()
        glib = Mock(IOCondition=SimpleNamespace(IN=1, HUP=2, ERR=4))
        repository = SimpleNamespace(GdkPixbuf=Mock(), Gtk=gtk, GLib=glib, XApp=Mock())
        repository.XApp.StatusIcon.return_value = icon

        def dispatch():
            receive = glib.io_add_watch.call_args.args[-1]
            self.assertTrue(receive(None, glib.IOCondition.IN))
            icon.set_tooltip_text.assert_not_called()
            self.assertTrue(receive(None, glib.IOCondition.IN))
            self.assertTrue(receive(None, glib.IOCondition.IN))
            self.assertFalse(receive(None, glib.IOCondition.IN))
            icon.set_tooltip_text.assert_called_once_with(tooltip)

        gtk.main.side_effect = dispatch
        modules = {"gi": Mock(), "gi.repository": repository}
        chunks = [
            update[:13], update[13:] + b"\n",
            oversized[:TRAY.MAX_UPDATE], oversized[TRAY.MAX_UPDATE:] + b"\n",
        ]
        with patch.dict(sys.modules, modules), patch.object(TRAY.signal, "alarm"), \
                patch.object(TRAY.os, "read", side_effect=chunks):
            self.assertEqual(0, TRAY.main())
        gtk.main_quit.assert_called_once_with()
        icon.set_visible.assert_called_with(False)


if __name__ == "__main__":
    unittest.main()
