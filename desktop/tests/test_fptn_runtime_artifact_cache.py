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
    def test_platform_runtime_cache_keys_include_windows_fixture(self):
        workflow = (SCRIPT.parents[1] / "workflows/desktop.yml").read_text(encoding="utf-8")
        keys = [line for line in workflow.splitlines()
                if "key: ozero-native-" in line and "-fptn-cmake-" in line]
        self.assertEqual(len(keys), 2)
        for platform in ("ubuntu-22.04", "windows-2022"):
            key, = [line for line in keys if platform in line]
            self.assertIn("'desktop/tests/native/fptn/windows_packet_fixture.cpp'", key)
            self.assertIn("hashFiles(", key)

    def test_only_same_repository_pc_push_is_trusted(self):
        run = {
            "repository": {"full_name": "owner/repo"},
            "head_repository": {"full_name": "owner/repo"},
            "event": "push", "head_branch": "PC", "status": "completed",
            "conclusion": "success", "path": cache.WORKFLOW,
        }
        self.assertTrue(cache.eligible_run(run, "owner/repo"))
        active = {**run, "status": "in_progress", "conclusion": None}
        self.assertTrue(cache.eligible_run(active, "owner/repo"))
        self.assertFalse(cache.eligible_run({**active, "event": "pull_request"}, "owner/repo"))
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
                             ("id", "invalid"),
                             ("workflow_run", {"id": 12, "head_sha": "other"}),
                             ("created_at", "2026-01-01T09:59:00Z")]:
            with self.subTest(field=field):
                self.assertFalse(cache.eligible_artifact({**artifact, field: value}, run, [job], key))
        self.assertFalse(cache.eligible_artifact(artifact, run, [], key))
        self.assertFalse(cache.eligible_artifact(artifact, run, [job], "unknown"))
        self.assertFalse(cache.eligible_artifact(artifact, run, [{**job, "started_at": None}, job], key))
        self.assertTrue(cache.eligible_artifact(artifact, run, [{**job, "name": "unrelated",
                                                               "started_at": None}, job], key))

    def test_api_reads_utf8_job_names_on_windows(self):
        response = '{"name":"Windows native — fptn"}'.encode()
        def gh(*args, **kwargs):
            return response.decode("cp1252") if kwargs.get("text") else response
        with patch.object(cache.subprocess, "check_output", side_effect=gh):
            self.assertEqual(cache.api("jobs")["name"], "Windows native — fptn")

    def test_verified_primary_cache_does_not_query_artifacts(self):
        with patch.dict(cache.os.environ, {"FPTN_PRIMARY_HIT": "true"}), \
                patch.object(cache, "verify", return_value=True), patch.object(cache, "api") as api:
            cache.restore(Path("stage"), Path("manifest"), "exact-key")
            api.assert_not_called()

    def test_restore_does_not_request_jobs_for_an_invalid_run_attempt(self):
        key = "ozero-native-Linux-X64-fptn-test"
        listing = f"repos/owner/repo/actions/artifacts?name=fptn-{key}&per_page=100"
        run_path = "repos/owner/repo/actions/runs/12"
        responses = {
            listing: {"artifacts": [{"name": "fptn-" + key, "size_in_bytes": 10,
                                    "workflow_run": {"id": 12}}]},
            run_path: {"run_attempt": "2"},
        }
        with patch.dict(cache.os.environ, {"GITHUB_REPOSITORY": "owner/repo"}, clear=True), \
                patch.object(cache, "eligible_run", return_value=True), \
                patch.object(cache, "api", side_effect=responses.__getitem__) as api:
            cache.restore(Path("stage"), Path("manifest"), key)
        self.assertEqual([listing, run_path], [call.args[0] for call in api.call_args_list])

    def test_wrong_github_digest_is_rejected_before_extraction(self):
        with tempfile.TemporaryDirectory() as temp:
            def gh(*args, stdout, **kwargs):
                stdout.write(b"modified")
            with patch.object(cache.subprocess, "run", side_effect=gh):
                with self.assertRaisesRegex(ValueError, "digest"):
                    cache.download_artifact("owner/repo", 1, Path(temp), "sha256:" + "0" * 64)

    def test_valid_github_digest_extracts_only_expected_members(self):
        import hashlib
        import io
        import zipfile
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, "w") as archive:
            for name in ("key", "manifest", "native.tar"):
                archive.writestr(name, name.encode())
        payload = buffer.getvalue()
        digest = "sha256:" + hashlib.sha256(payload).hexdigest()
        def gh(*args, stdout, **kwargs):
            stdout.write(payload)
        with tempfile.TemporaryDirectory() as temp, patch.object(cache.subprocess, "run", side_effect=gh):
            destination = Path(temp)
            cache.download_artifact("owner/repo", 1, destination, digest)
            self.assertEqual((destination / "key").read_bytes(), b"key")
            with self.assertRaisesRegex(ValueError, "digest"):
                cache.download_artifact("owner/repo", 1, destination, "sha256:" + "0" * 64)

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
            def download(repository, artifact_id, destination, digest):
                import shutil
                if artifact_id == 4:
                    raise cache.zipfile.BadZipFile("broken newer artifact")
                shutil.copytree(stage, destination, dirs_exist_ok=True)
            def api(path):
                if "/attempts/2/jobs" in path:
                    return {"jobs": [job]}
                if "/runs/12" in path:
                    return run
                return {"artifacts": [{**artifact, "id": 4}, artifact]}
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
                with patch.dict(os.environ, {"FPTN_PRIMARY_HIT": "true"}), \
                        patch.object(cache, "verify", side_effect=[False, True]) as verify:
                    cache.restore(stage, root / "restored-manifest", key)
                    self.assertEqual(verify.call_count, 2)
                self.assertEqual((target / "binary").read_bytes(), b"runtime")
                self.assertEqual(output.read_text(encoding="utf-8"), "restored=true\nrun_id=12\n")

    def test_in_progress_run_requires_completed_successful_native_job(self):
        key = "ozero-native-Windows-X64-fptn-test"
        run = {"id": 12, "head_sha": "abc", "run_attempt": 2,
               "repository": {"full_name": "owner/repo"},
               "head_repository": {"full_name": "owner/repo"},
               "event": "push", "head_branch": "PC", "status": "in_progress",
               "conclusion": None, "path": cache.WORKFLOW}
        artifact = {"id": 3, "name": "fptn-" + key, "size_in_bytes": 10,
                    "workflow_run": {"id": 12, "head_sha": "abc"},
                    "created_at": "2026-01-01T10:01:00Z"}
        job = {"name": "Windows native — fptn", "conclusion": "success", "status": "completed",
               "run_id": 12, "run_attempt": 2, "head_sha": "abc",
               "started_at": "2026-01-01T10:00:00Z", "completed_at": "2026-01-01T10:02:00Z"}
        self.assertTrue(cache.eligible_run(run, "owner/repo"))
        self.assertTrue(cache.eligible_artifact(artifact, run, [job], key))
        for change in ({"status": "in_progress"}, {"conclusion": "failure"}, {"run_attempt": 1}):
            with self.subTest(change=change):
                self.assertFalse(cache.eligible_artifact(artifact, run, [{**job, **change}], key))

    def test_summary_reports_source_and_conan(self):
        with tempfile.TemporaryDirectory() as temp:
            summary = Path(temp) / "summary"
            cases = [
                ({"FPTN_PRIMARY_HIT": "true", "FPTN_VALID": "true"}, "exact cache", "skipped"),
                ({"FPTN_PRIMARY_HIT": "true", "FPTN_VALID": "true",
                  "FPTN_ARTIFACT_RUN_ID": "123"}, "verified artifact (run 123)", "skipped"),
                ({"FPTN_PRIMARY_HIT": "true", "FPTN_VALID": "false",
                  "FPTN_CONAN_HIT": "true"}, "rebuild", "hit"),
                ({"FPTN_CONAN_HIT": "false"}, "rebuild", "miss"),
                ({"FPTN_VALID": "false", "FPTN_CONAN_HIT": ""}, "rebuild", "miss"),
            ]
            for env, source, conan in cases:
                with self.subTest(env=env), patch.dict(cache.os.environ,
                        {**env, "GITHUB_STEP_SUMMARY": str(summary)}, clear=True):
                    cache.summarize()
                    self.assertEqual(summary.read_text().splitlines()[-1],
                                     f"FPTN runtime: {source}; Conan cache: {conan}.")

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
