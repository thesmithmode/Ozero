import importlib.util
from textwrap import dedent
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

    def test_job_definition_comparison_ignores_only_the_reuse_guard(self):
        source = dedent(f"""\
        jobs:
          native-linux-test-runtimes:
            if: ${{{{ !startsWith(github.ref, 'refs/tags/deb-build/reuse-') }}}}
            runs-on: ubuntu-22.04
            steps:
              - name: Build test runtimes
                run: python3 desktop/scripts/native/test-stage.py --target linux-x86_64
          native-linux:
            if: ${{{{ !startsWith(github.ref, 'refs/tags/deb-build/reuse-') }}}}
            runs-on: ubuntu-22.04
            steps:
              - name: Build native Linux runtime
                run: python3 desktop/scripts/native/stage.py --target linux-x86_64
          native-linux-fptn:
            if: ${{{{ !startsWith(github.ref, 'refs/tags/deb-build/reuse-') }}}}
            runs-on: ubuntu-22.04
            steps:
              - name: Build FPTN runtime
                run: python3 desktop/scripts/native/fptn/stage.py --target linux-x86_64
        """)
        current = source.replace(reuse.REUSE_GUARD + "\n", "")
        build_commands = {
            "native-linux-test-runtimes": "python3 desktop/scripts/native/test-stage.py --target linux-x86_64",
            "native-linux": "python3 desktop/scripts/native/stage.py --target linux-x86_64",
            "native-linux-fptn": "python3 desktop/scripts/native/fptn/stage.py --target linux-x86_64",
        }
        for job in reuse.NATIVE_JOBS:
            with self.subTest(job=job):
                self.assertEqual(reuse.extract_job_block(source, job), reuse.extract_job_block(current, job))
                command = build_commands[job]
                changed = current.replace(command, command + " --changed", 1)
                self.assertNotEqual(reuse.extract_job_block(current, job), reuse.extract_job_block(changed, job))

        old_workflow = current.replace("  native-linux-test-runtimes:", "  old-test-runtimes:")
        with self.assertRaisesRegex(reuse.ReuseError, "native-linux-test-runtimes"):
            reuse.extract_job_block(old_workflow, "native-linux-test-runtimes")

        workflow = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        for job in reuse.NATIVE_JOBS:
            with self.subTest(actual_job=job):
                block = reuse.extract_job_block(workflow, job)
                self.assertIn("runs-on:", block)
                self.assertIn("steps:", block)
                if job == "native-linux":
                    self.assertIn("steps: *native-linux-steps", block)
                elif job == "native-linux-test-runtimes":
                    self.assertIn("steps: &native-linux-steps", block)


if __name__ == "__main__":
    unittest.main()
