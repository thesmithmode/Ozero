from pathlib import Path
from types import SimpleNamespace
import runpy
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch


SCRIPT = Path(__file__).resolve().parents[2] / ".github/scripts/linux-deb-launch-entry.py"
launch = runpy.run_path(str(SCRIPT))["launch"]


class InstalledDesktopEntryTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        self.entry = root / "ozero-Ozero.desktop"
        self.executable = root / "ozero"
        self.receipt = root / "pid"
        self.entry.touch()
        self.executable.touch()
        self.app = Mock()
        self.app.get_executable.return_value = str(self.executable)
        self.app.get_filename.return_value = str(self.entry)
        self.app.get_startup_wm_class.return_value = "ru-ozero-desktop-MainKt"
        self.app.get_icon.return_value = SimpleNamespace(get_names=lambda: ["ozero-Ozero"])
        self.app.get_boolean.return_value = False
        desktop_app_info = Mock()
        desktop_app_info.new_from_filename.return_value = self.app
        desktop_app_info.new.return_value = self.app
        gio = SimpleNamespace(DesktopAppInfo=desktop_app_info, ThemedIcon=SimpleNamespace)
        glib = SimpleNamespace(SpawnFlags=SimpleNamespace(SEARCH_PATH=1, DO_NOT_REAP_CHILD=2))
        modules = patch.dict(sys.modules, {"gi": Mock(), "gi.repository": SimpleNamespace(Gio=gio, GLib=glib)})
        modules.start()
        self.addCleanup(modules.stop)

    def report_spawned_children(self, *pids):
        def spawn(_uris, _context, _flags, _setup, _data, callback, _callback_data):
            for pid in pids:
                callback(self.app, pid, None)
            return True

        self.app.launch_uris_as_manager.side_effect = spawn

    def test_records_and_waits_for_the_attested_child(self):
        self.report_spawned_children(42)
        with patch("os.waitpid", return_value=(42, 0), create=True) as wait, \
                patch("os.WIFEXITED", return_value=True, create=True), \
                patch("os.WEXITSTATUS", return_value=0, create=True):
            launch(self.entry, self.executable, self.receipt)
        self.assertEqual(self.receipt.read_text(encoding="ascii"), "42\n")
        wait.assert_called_once_with(42, 0)

    def test_ambiguous_children_never_get_a_pid_receipt(self):
        self.report_spawned_children(42, 43)
        with patch("os.waitpid", create=True) as wait, self.assertRaisesRegex(RuntimeError, "exactly one"):
            launch(self.entry, self.executable, self.receipt)
        self.assertFalse(self.receipt.exists())
        wait.assert_not_called()

    def test_rejects_delegated_entry_before_launch(self):
        self.app.get_boolean.side_effect = lambda name: name == "DBusActivatable"
        with self.assertRaisesRegex(ValueError, "delegated launcher"):
            launch(self.entry, self.executable, self.receipt)
        self.app.launch_uris_as_manager.assert_not_called()
        self.assertFalse(self.receipt.exists())
