import importlib.util
import subprocess
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "desktop/scripts/verify-native-artifact-reuse.py"
SPEC = importlib.util.spec_from_file_location("verify_native_artifact_reuse", SCRIPT)
reuse = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(reuse)


class NativeArtifactReuseTest(unittest.TestCase):
    def test_reuse_tag_requires_numeric_run_id_and_label(self):
        self.assertEqual("48542671694", reuse.parse_reuse_tag("deb-build/reuse-48542671694-kotlin-fix"))
        for value in (
            "deb-build/reuse-48542671694",
            "deb-build/reuse-runid-label",
            "deb-build/reuse-48542671694-",
            "deb-build/cold-build",
        ):
            with self.subTest(tag=value), self.assertRaises(reuse.ReuseError):
                reuse.parse_reuse_tag(value)

    def test_source_run_requires_trusted_pc_push_with_desktop_workflow(self):
        run = {
            "repository": {"full_name": "owner/repo"},
            "head_repository": {"full_name": "owner/repo"},
            "path": ".github/workflows/desktop.yml",
            "head_branch": "PC",
            "event": "push",
            "status": "in_progress",
            "head_sha": "a" * 40,
        }
        reuse.validate_run(run, "owner/repo")
        for update in (
            {"head_repository": {"full_name": "fork/repo"}},
            {"path": ".github/workflows/other.yml"},
            {"head_branch": "deb-build/reuse-123-label"},
            {"event": "pull_request"},
            {"status": "queued"},
        ):
            with self.subTest(update=update), self.assertRaises(reuse.ReuseError):
                reuse.validate_run({**run, **update}, "owner/repo")

    def test_only_successful_package_and_all_nine_active_artifacts_are_accepted(self):
        reuse.validate_jobs({"jobs": [{"name": "linux-deb", "conclusion": "success"}]})
        with self.assertRaises(reuse.ReuseError):
            reuse.validate_jobs({"jobs": [{"name": "linux-deb", "conclusion": "failure"}]})

        artifacts = [
            {
                "name": name,
                "expired": False,
                "size_in_bytes": 1,
                "workflow_run": {"id": 123},
            }
            for name in reuse.EXPECTED_ARTIFACTS
        ]
        reuse.validate_artifacts({"artifacts": artifacts}, 123)
        with self.assertRaises(reuse.ReuseError):
            reuse.validate_artifacts({"artifacts": artifacts[:-1]}, 123)

    def test_native_job_definitions_match_verified_source_after_only_reuse_guard_is_removed(self):
        source_sha = "dc8140c6891282f654f4de43b505f0306d874eb8"
        source = subprocess.run(
            ["git", "show", f"{source_sha}:.github/workflows/desktop.yml"],
            cwd=ROOT,
            check=True,
            capture_output=True,
            text=True,
        ).stdout
        current = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        for job in reuse.NATIVE_JOBS:
            with self.subTest(job=job):
                self.assertEqual(reuse.extract_job_block(source, job), reuse.extract_job_block(current, job))


if __name__ == "__main__":
    unittest.main()
