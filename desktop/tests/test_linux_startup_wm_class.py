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

    def test_copies_generated_entry_and_keeps_maintainer_script_source(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            package_root = Path(temporary_directory)
            generated_entry = package_root / "opt/Ozero/share/applications/Ozero.desktop"
            generated_entry.parent.mkdir(parents=True)
            generated_entry.write_text("[Desktop Entry]\nName=Ozero\n", encoding="utf-8")

            result = module.set_startup_wm_class(package_root)

            expected = package_root / "usr/share/applications/Ozero.desktop"
            self.assertEqual(expected, result)
            self.assertTrue(generated_entry.is_file())
            self.assertIn("StartupWMClass=ru-ozero-desktop-MainKt", expected.read_text(encoding="utf-8"))
            self.assertIn("StartupWMClass=ru-ozero-desktop-MainKt", generated_entry.read_text(encoding="utf-8"))

    def test_normalizes_jpackage_menu_entries_for_desktop_launch(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            generated = root / "opt/ozero/lib/ozero-Ozero.desktop"
            generated.parent.mkdir(parents=True)
            generated.write_text(
                "[Desktop Entry]\nName=Ozero\nExec=/opt/ozero/bin/Ozero\n"
                "Icon=/opt/ozero/lib/Ozero.png\nType=Application\nCategories=Unknown\nMimeType=\n",
                encoding="utf-8",
            )

            installed = module.set_startup_wm_class(root)

            for entry in (generated, installed):
                lines = entry.read_text(encoding="utf-8").splitlines()
                self.assertIn("Categories=Network;", lines)
                self.assertFalse(any(line.startswith("MimeType=") for line in lines))
                self.assertIn("Exec=/opt/ozero/bin/Ozero", lines)
                self.assertIn("Icon=/opt/ozero/lib/Ozero.png", lines)
                self.assertIn("StartupWMClass=ru-ozero-desktop-MainKt", lines)

    def test_normalizes_both_entries_when_package_already_has_an_installed_copy(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            entries = (
                root / "usr/share/applications/ozero-Ozero.desktop",
                root / "opt/ozero/lib/ozero-Ozero.desktop",
            )
            for entry in entries:
                entry.parent.mkdir(parents=True)
                entry.write_text(
                    "[Desktop Entry]\nName=Ozero\nType=Application\nCategories=Unknown\nMimeType=\n",
                    encoding="utf-8",
                )

            self.assertEqual(entries[0], module.set_startup_wm_class(root))

            for entry in entries:
                lines = entry.read_text(encoding="utf-8").splitlines()
                self.assertIn("Categories=Network;", lines)
                self.assertFalse(any(line.startswith("MimeType=") for line in lines))

    def test_rejects_symlinked_trusted_applications_directory(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            package_root = Path(temporary_directory)
            outside = package_root / "outside"
            outside.mkdir()
            applications = package_root / "usr/share/applications"
            applications.parent.mkdir(parents=True)
            applications.symlink_to(outside, target_is_directory=True)

            with self.assertRaisesRegex(ValueError, "trusted applications directory"):
                module.set_startup_wm_class(package_root)

    def test_rejects_package_without_a_desktop_entry(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            package_root = Path(temporary_directory)

            with self.assertRaisesRegex(ValueError, "exactly one desktop entry"):
                module.set_startup_wm_class(package_root)

            self.assertTrue((package_root / "usr/share/applications").is_dir())


if __name__ == "__main__":
    unittest.main()
