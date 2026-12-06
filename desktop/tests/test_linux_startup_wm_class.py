import importlib.machinery
import importlib.util
from pathlib import Path
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / "scripts/package/set-linux-startup-wm-class.py"
loader = importlib.machinery.SourceFileLoader("set_linux_startup_wm_class", str(SCRIPT))
spec = importlib.util.spec_from_loader(loader.name, loader)
module = importlib.util.module_from_spec(spec)
loader.exec_module(module)


class LinuxStartupWmClassTest(unittest.TestCase):
    def test_deb_repack_updates_generated_desktop_entry_class(self):
        repack = SCRIPT.parent / "repack-linux-deb.sh"
        self.assertIn(
            'python3 "$script_dir/set-linux-startup-wm-class.py" "$package_root"',
            repack.read_text(encoding="utf-8"),
        )

    def test_sets_window_manager_class_for_generated_desktop_entry(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            entry = Path(temporary_directory) / "usr/share/applications/Ozero.desktop"
            entry.parent.mkdir(parents=True)
            entry.write_text(
                "[Desktop Entry]\nName=Ozero\nExec=Ozero\n[Desktop Action Help]\nName=Help\n",
                encoding="utf-8",
            )

            result = module.set_startup_wm_class(Path(temporary_directory))

            self.assertEqual(entry, result)
            contents = entry.read_text(encoding="utf-8")
            self.assertIn("StartupWMClass=ru-ozero-desktop-MainKt\n[Desktop Action Help]", contents)

    def test_replaces_mismatched_window_manager_class_without_duplicate_keys(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            entry = Path(temporary_directory) / "usr/share/applications/Ozero.desktop"
            entry.parent.mkdir(parents=True)
            entry.write_text(
                "[Desktop Entry]\nStartupWMClass=Ozero\nName=Ozero\n",
                encoding="utf-8",
            )

            module.set_startup_wm_class(Path(temporary_directory))

            contents = entry.read_text(encoding="utf-8")
            self.assertEqual(1, contents.count("StartupWMClass="))
            self.assertIn("StartupWMClass=ru-ozero-desktop-MainKt", contents)

    def test_rejects_duplicate_entries_or_duplicate_window_manager_keys(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            applications = Path(temporary_directory) / "usr/share/applications"
            applications.mkdir(parents=True)
            (applications / "Ozero.desktop").write_text("[Desktop Entry]\n", encoding="utf-8")
            (applications / "Other.desktop").write_text("[Desktop Entry]\n", encoding="utf-8")

            with self.assertRaisesRegex(ValueError, "exactly one desktop entry"):
                module.set_startup_wm_class(Path(temporary_directory))

        with tempfile.TemporaryDirectory() as temporary_directory:
            entry = Path(temporary_directory) / "usr/share/applications/Ozero.desktop"
            entry.parent.mkdir(parents=True)
            entry.write_text(
                "[Desktop Entry]\nStartupWMClass=Ozero\nStartupWMClass=MainKt\n",
                encoding="utf-8",
            )

            with self.assertRaisesRegex(ValueError, "duplicate StartupWMClass"):
                module.set_startup_wm_class(Path(temporary_directory))


if __name__ == "__main__":
    unittest.main()
