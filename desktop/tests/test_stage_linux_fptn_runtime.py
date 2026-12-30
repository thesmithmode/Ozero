"""Verify installed FPTN runtime staging against actual bundled ZIP members."""
import hashlib
import importlib.util
from pathlib import Path
import stat
import tempfile
import unittest
import zipfile


SCRIPT = Path(__file__).resolve().parents[1] / "scripts/package/stage-linux-fptn-runtime.py"
SPEC = importlib.util.spec_from_file_location("stage_linux_fptn_runtime", SCRIPT)
stage = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(stage)


class StageLinuxFptnRuntimeTest(unittest.TestCase):
    def fixture(self, directory):
        source, package = directory / "native", directory / "package"
        (source / "licenses").mkdir(parents=True)
        app = package / "opt/ozero/lib/app"
        app.mkdir(parents=True)
        (package / "usr/libexec/ozero").mkdir(parents=True)
        for name in stage.FILES:
            (source / name).write_bytes(("synthetic-" + name).encode())
        (source / stage.MANIFEST).write_text("".join(
            f"{hashlib.sha256((source / name).read_bytes()).hexdigest()}  {name}\n"
            for name in sorted(stage.FILES)), encoding="ascii")
        (source / stage.PROVENANCE).write_text('{"source":"synthetic fixture"}')
        jar = app / "Ozero Desktop-test.jar"
        with zipfile.ZipFile(jar, "w") as archive:
            for name in stage.FILES | {stage.MANIFEST, stage.PROVENANCE}:
                archive.write(source / name, stage.PREFIX + name)
        return source, package, jar

    def test_exact_bundle_bytes_are_staged_as_executable_and_readonly_data_modes(self):
        with tempfile.TemporaryDirectory() as temporary:
            source, package, _ = self.fixture(Path(temporary))
            destination = stage.stage(source, package)
            self.assertEqual(destination, package / "usr/libexec/ozero/fptn")
            for name in stage.FILES | {stage.MANIFEST, stage.PROVENANCE}:
                installed = destination / name
                self.assertEqual(installed.read_bytes(), (source / name).read_bytes())
                self.assertEqual(stat.S_IMODE(installed.stat().st_mode), 0o755 if name == stage.RUNNER else 0o644)
            with self.assertRaisesRegex(RuntimeError, "already exists"):
                stage.stage(source, package)

    def test_changed_source_or_bundled_checksum_never_produces_trusted_staging(self):
        for variant in ("changed-source", "wrong-bundled", "duplicate-manifest", "unrelated-member", "symlink"):
            with self.subTest(variant=variant), tempfile.TemporaryDirectory() as temporary:
                source, package, jar = self.fixture(Path(temporary))
                if variant == "changed-source":
                    (source / stage.RUNNER).write_bytes(b"changed")
                elif variant == "wrong-bundled":
                    self.write_wrong_bundle(source, jar)
                elif variant == "duplicate-manifest":
                    manifest = source / stage.MANIFEST
                    manifest.write_text(manifest.read_text() + manifest.read_text().splitlines()[0] + "\n")
                elif variant == "unrelated-member":
                    manifest = source / stage.MANIFEST
                    manifest.write_text(manifest.read_text() + "a" * 64 + "  ../../outside\n")
                else:
                    (source / stage.LIBRARY).unlink()
                    (source / stage.LIBRARY).symlink_to(source / stage.RUNNER)
                with self.assertRaises(RuntimeError):
                    stage.stage(source, package)
                self.assertFalse((package / "usr/libexec/ozero/fptn").exists())

    def write_wrong_bundle(self, source, jar):
        with zipfile.ZipFile(jar, "w") as replacement:
            for name in stage.FILES | {stage.MANIFEST, stage.PROVENANCE}:
                payload = b"changed" if name == stage.LIBRARY else (source / name).read_bytes()
                replacement.writestr(stage.PREFIX + name, payload)

    def test_existing_destination_symlink_is_never_followed(self):
        with tempfile.TemporaryDirectory() as temporary:
            source, package, _ = self.fixture(Path(temporary))
            external = Path(temporary) / "untouched"
            external.mkdir()
            (package / "usr/libexec/ozero/fptn").symlink_to(external, target_is_directory=True)
            with self.assertRaisesRegex(RuntimeError, "already exists"):
                stage.stage(source, package)
            self.assertEqual(list(external.iterdir()), [])
