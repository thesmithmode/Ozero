import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch


SCRIPT = Path(__file__).resolve().parents[2] / ".github/scripts/fptn-runtime-cache.py"
SPEC = importlib.util.spec_from_file_location("fptn_runtime_artifact_cache", SCRIPT)
cache = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(cache)


class RuntimeArtifactCacheTests(unittest.TestCase):
    def test_only_successful_same_repository_pc_push_is_trusted(self):
        run = {
            "repository": {"full_name": "owner/repo"},
            "head_repository": {"full_name": "owner/repo"},
            "event": "push", "head_branch": "PC", "status": "completed",
            "conclusion": "success", "path": cache.WORKFLOW,
        }
        self.assertTrue(cache.eligible_run(run, "owner/repo"))
        for field, value in [
            ("head_repository", {"full_name": "fork/repo"}),
            ("repository", {"full_name": "other/repo"}),
            ("event", "pull_request"), ("head_branch", "dev"),
            ("status", "in_progress"), ("conclusion", "failure"),
            ("path", ".github/workflows/other.yml"),
        ]:
            with self.subTest(field=field):
                self.assertFalse(cache.eligible_run({**run, field: value}, "owner/repo"))

    def test_prepare_requires_verified_runtime_and_records_exact_key(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / "source"
            source.mkdir()
            (source / "binary").write_bytes(b"runtime")
            (source / "binary").chmod(0o755)
            manifest = root / "manifest"
            stage = root / "stage"
            with patch.object(cache, "ROOT", source), patch.object(cache, "verify", return_value=False):
                with self.assertRaises(RuntimeError):
                    cache.prepare(stage, manifest, "key")
            self.assertFalse(stage.exists())
            manifest.write_text("manifest", encoding="utf-8")
            with patch.object(cache, "ROOT", source), patch.object(cache, "verify", return_value=True):
                cache.prepare(stage, manifest, "exact-key")
            self.assertEqual((stage / "key").read_text(encoding="utf-8"), "exact-key")
            restored = root / "restored"
            restored.mkdir()
            cache.unpack(stage / "native.tar", restored)
            self.assertEqual((restored / "native/binary").read_bytes(), b"runtime")
            import os
            if os.name != "nt":
                self.assertTrue((restored / "native/binary").stat().st_mode & 0o100)

    def test_archive_rejects_traversal(self):
        import io
        import tarfile
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            with tarfile.open(root / "bad.tar", "w") as archive:
                entry = tarfile.TarInfo("native/../../escape")
                entry.size = 1
                archive.addfile(entry, io.BytesIO(b"x"))
            with self.assertRaises(ValueError):
                cache.unpack(root / "bad.tar", root)
