import importlib.machinery
import importlib.util
from pathlib import Path
import subprocess
import sys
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
                self.assertIn("Icon=ozero-Ozero", lines)
                self.assertNotIn("Icon=/opt/ozero/lib/Ozero.png", lines)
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

    CANONICAL = (
        "[Desktop Entry]\nName=Ozero\nExec=/opt/ozero/bin/Ozero\n"
        "Icon=/opt/ozero/lib/Ozero.png\nType=Application\nTerminal=false\n"
    )

    @staticmethod
    def run_packaging_cli(root, *, source, installed=None):
        paths = (
            (root / "opt/ozero/lib/ozero-Ozero.desktop", source),
            (root / "usr/share/applications/ozero-Ozero.desktop", installed),
        )
        for path, content in paths:
            if content is not None:
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(content, encoding="utf-8")
        return subprocess.run(
            [sys.executable, "-I", "-B", str(SCRIPT), str(root)],
            capture_output=True, text=True, check=False,
        )

    def test_packaging_cli_accepts_jpackage_source_and_preserves_legitimate_fields(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            extras = (
                "Name[ru]=Озеро\nComment=Generated launcher\nMimeType=application/x-ozero;\nActions=Help;\n"
                "[Desktop Action Help]\nName=Help\nExec=/opt/ozero/bin/Ozero --help\nIcon=help-browser\n"
            )
            result = self.run_packaging_cli(root, source=self.CANONICAL + extras)
            self.assertEqual(0, result.returncode, result.stderr)
            for entry in (root / "opt/ozero/lib/ozero-Ozero.desktop", Path(result.stdout.strip())):
                content = entry.read_text(encoding="utf-8")
                self.assertIn("Name[ru]=Озеро", content)
                self.assertIn("Comment=Generated launcher", content)
                self.assertIn("MimeType=application/x-ozero;", content)
                self.assertIn("Exec=/opt/ozero/bin/Ozero --help\nIcon=help-browser", content)
                self.assertIn("Icon=ozero-Ozero\n", content)
                self.assertIn("StartupWMClass=ru-ozero-desktop-MainKt", content)

    def test_packaging_cli_allows_dual_entries_with_different_nonidentity_fields(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = self.CANONICAL + "Comment=Generated title\nName[ru]=Озеро\n"
            installed = self.CANONICAL.replace(
                "Exec=/opt/ozero/bin/Ozero\n", 'Exec="/opt/ozero/bin/Ozero"\n',
            ) + "Comment=Installed description\nName[es]=Ozero VPN\n"
            result = self.run_packaging_cli(root, source=source, installed=installed)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("Comment=Generated title", (root / "opt/ozero/lib/ozero-Ozero.desktop").read_text())
            self.assertIn("Comment=Installed description", Path(result.stdout.strip()).read_text())

    def test_packaging_cli_rejects_stale_or_missing_actual_maintainer_source(self):
        cases = (
            ("missing", None, "maintainer source is missing"),
            ("wrong Exec", self.CANONICAL.replace("/bin/Ozero", "/bin/OldOzero"), "canonical Exec"),
            ("wrong Icon", self.CANONICAL.replace("/lib/Ozero.png", "/lib/generic.png"), "canonical Icon"),
            ("wrong Type", self.CANONICAL.replace("Type=Application", "Type=Link"), "canonical Type"),
            ("wrong Name", self.CANONICAL.replace("Name=Ozero", "Name=Other"), "different names"),
            ("duplicate Exec", self.CANONICAL + "Exec=/opt/ozero/bin/OldOzero\n", "canonical Exec"),
            (
                "Icon only in action",
                self.CANONICAL.replace("Icon=/opt/ozero/lib/Ozero.png\n", "")
                + "[Desktop Action Help]\nName=Help\nIcon=/opt/ozero/lib/Ozero.png\n",
                "canonical Icon",
            ),
        )
        for label, source, error in cases:
            with self.subTest(label=label), tempfile.TemporaryDirectory() as directory:
                result = self.run_packaging_cli(Path(directory), source=source, installed=self.CANONICAL)
                self.assertNotEqual(0, result.returncode)
                self.assertIn(error, result.stderr)

    def test_packaging_cli_rejects_stale_installed_copy_even_if_source_is_correct(self):
        with tempfile.TemporaryDirectory() as directory:
            result = self.run_packaging_cli(
                Path(directory),
                source=self.CANONICAL,
                installed=self.CANONICAL.replace("/bin/Ozero", "/bin/OldOzero"),
            )
            self.assertNotEqual(0, result.returncode)
            self.assertIn("installed copy must declare the canonical Exec", result.stderr)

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
