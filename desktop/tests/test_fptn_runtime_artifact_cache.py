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
    def test_only_completed_same_repository_pc_push_is_trusted(self):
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
            ("status", "in_progress"), ("conclusion", "timed_out"),
            ("path", ".github/workflows/other.yml"),
        ]:
            with self.subTest(field=field):
                self.assertFalse(cache.eligible_run({**run, field: value}, "owner/repo"))

    def test_failed_or_cancelled_run_requires_matching_successful_native_job(self):
        key = "ozero-native-Linux-X64-fptn-test"
        run = {"id": 12, "head_sha": "abc", "run_attempt": 2,
               "repository": {"full_name": "owner/repo"},
               "head_repository": {"full_name": "owner/repo"},
               "event": "push", "head_branch": "PC", "status": "completed",
               "path": cache.WORKFLOW}
        artifact = {"id": 3, "name": "fptn-" + key, "expired": False, "size_in_bytes": 10,
                    "workflow_run": {"id": 12, "head_sha": "abc"},
                    "created_at": "2026-01-01T10:01:00Z"}
        job = {"name": "Linux native — fptn", "conclusion": "success", "status": "completed",
               "run_id": 12, "run_attempt": 2, "head_sha": "abc",
               "started_at": "2026-01-01T10:00:00Z", "completed_at": "2026-01-01T10:02:00Z"}
        for conclusion in ("success", "failure", "cancelled"):
            with self.subTest(conclusion=conclusion):
                self.assertTrue(cache.eligible_run({**run, "conclusion": conclusion}, "owner/repo"))
                self.assertTrue(cache.eligible_artifact(artifact, run, [job], key))
        for field, value in [("name", "Windows native — fptn"), ("conclusion", "failure"),
                             ("status", "in_progress"), ("run_id", 13), ("run_attempt", 1),
                             ("head_sha", "other"), ("completed_at", "2026-01-01T10:00:30Z"),
                             ("started_at", None)]:
            with self.subTest(field=field):
                self.assertFalse(cache.eligible_artifact(artifact, run, [{**job, field: value}], key))
        for field, value in [("name", "other"), ("expired", True), ("size_in_bytes", 0),
                             ("workflow_run", {"id": 12, "head_sha": "other"}),
                             ("created_at", "2026-01-01T09:59:00Z")]:
            with self.subTest(field=field):
                self.assertFalse(cache.eligible_artifact({**artifact, field: value}, run, [job], key))
        self.assertFalse(cache.eligible_artifact(artifact, run, [], key))
        self.assertFalse(cache.eligible_artifact(artifact, run, [job], "unknown"))

    def test_restore_requires_exact_key_and_integrity(self):
        import os
        key = "ozero-native-Linux-X64-fptn-test"
        run = {"id": 12, "head_sha": "abc", "run_attempt": 2,
               "repository": {"full_name": "owner/repo"},
               "head_repository": {"full_name": "owner/repo"},
               "event": "push", "head_branch": "PC", "status": "completed",
               "conclusion": "failure", "path": cache.WORKFLOW}
        artifact = {"id": 3, "name": "fptn-" + key, "size_in_bytes": 10,
                    "workflow_run": {"id": 12, "head_sha": "abc"},
                    "created_at": "2026-01-01T10:01:00Z"}
        job = {"name": "Linux native — fptn", "conclusion": "success", "status": "completed",
               "run_id": 12, "run_attempt": 2, "head_sha": "abc",
               "started_at": "2026-01-01T10:00:00Z", "completed_at": "2026-01-01T10:02:00Z"}
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / "source"
            source.mkdir()
            (source / "binary").write_bytes(b"runtime")
            manifest = root / "manifest"
            manifest.write_text("manifest", encoding="utf-8")
            stage = root / "stage"
            with patch.object(cache, "ROOT", source), patch.object(cache, "verify", return_value=True):
                cache.prepare(stage, manifest, key)
            def download(repository, artifact_id, destination):
                import shutil
                shutil.copytree(stage, destination, dirs_exist_ok=True)
            def api(path):
                if "/attempts/2/jobs" in path:
                    return {"jobs": [job]}
                if "/runs/12" in path:
                    return run
                return {"artifacts": [artifact]}
            output = root / "output"
            target = root / "target"
            with patch.dict(os.environ, {"GITHUB_REPOSITORY": "owner/repo", "GITHUB_OUTPUT": str(output)}), \
                    patch.object(cache, "ROOT", target), patch.object(cache, "api", side_effect=api), \
                    patch.object(cache, "download_artifact", side_effect=download):
                with patch.object(cache, "verify", return_value=False):
                    cache.restore(stage, root / "restored-manifest", key)
                self.assertFalse(target.exists())
                (stage / "key").write_text("wrong", encoding="utf-8")
                with patch.object(cache, "verify", return_value=True):
                    cache.restore(stage, root / "restored-manifest", key)
                self.assertFalse(target.exists())
                (stage / "key").write_text(key, encoding="utf-8")
                with patch.object(cache, "verify", return_value=True):
                    cache.restore(stage, root / "restored-manifest", key)
                self.assertEqual((target / "binary").read_bytes(), b"runtime")
                self.assertEqual(output.read_text(encoding="utf-8"), "restored=true\n")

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
