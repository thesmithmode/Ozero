from pathlib import Path
import tempfile
import unittest

from scripts.coverage.aggregate_coverage import ANDROID_MODULES, class_roots
from scripts.coverage.android_shards import JOBS, assemble


def artifacts(root: Path) -> None:
    for job, modules in JOBS.items():
        source = root / f"coverage-ci-android-{job}"
        source.mkdir()
        (source / "coverage-origin.txt").write_text("124 abc")
        for module in modules:
            (source / module / "build/tmp/kotlin-classes/debug").mkdir(parents=True)
            (source / module / "data").write_text(job)


class AndroidShardsTest(unittest.TestCase):
    def test_app_ci_has_time_for_tests_and_reports_without_changing_other_modules(self):
        root = Path(__file__).resolve().parents[2]
        init = (root / '.github/scripts/android-coverage.init.gradle').read_text()
        self.assertIn("if (project.path == ':app' && tests.name == 'testDebugUnitTest')", init)
        self.assertIn('tests.timeout.set(java.time.Duration.ofMinutes(35))', init)
        workflow = (root / '.github/workflows/ci.yml').read_text()
        app = workflow.split('  test-app:\n', 1)[1].split('  test-common-vpn:\n', 1)[0]
        self.assertIn('timeout-minutes: 50', app)
        self.assertIn('python3 -m unittest scripts.coverage.test_android_shards', app)
        self.assertIn(':app:testDebugUnitTest :app:jacocoTestReport :app:jacocoTestCoverageVerification', app)
        self.assertIn('app/build/reports/tests/**', app)
        self.assertIn('app/build/reports/ui-screens/**', app)

    def test_partition_has_one_producer_per_module(self):
        modules = [module for group in JOBS.values() for module in group]
        self.assertCountEqual(modules, [*ANDROID_MODULES, "buildSrc"])
        self.assertNotIn("engine-gfvpn", modules)

    def test_assembles_only_owned_modules_and_excludes_downloads_from_class_roots(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            artifacts(root)
            missing = []
            assemble(root, ("124", "abc"), missing)
            assemble(root, ("124", "abc"), missing)
            self.assertEqual(missing, [])
            self.assertEqual((root / "coverage-android/app/data").read_text(), "test-app")
            self.assertEqual((root / "coverage-android/coverage-origin.txt").read_text(), "124 abc")
            self.assertTrue((root / "coverage-ci-android-test-app/app/data").is_file())
            roots = class_roots(root)
            self.assertTrue(roots)
            self.assertTrue(all(path.relative_to(root).parts[0] == "coverage-android" for path in roots))

    def test_rejects_stale_or_missing_artifacts_and_clears_owned_output(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            artifacts(root)
            assemble(root, ("124", "abc"), [])
            (root / "coverage-ci-android-test-app/coverage-origin.txt").write_text("123 abc")
            missing = []
            assemble(root, ("124", "abc"), missing)
            self.assertTrue(any("test-app" in error for error in missing))
            self.assertFalse((root / "coverage-android").exists())

    def test_rejects_foreign_destination_and_symlinks(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            destination = root / "coverage-android"
            destination.mkdir()
            (destination / "foreign").write_text("keep")
            missing = []
            assemble(root, ("124", "abc"), missing)
            self.assertTrue(missing)
            self.assertEqual((destination / "foreign").read_text(), "keep")
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            artifacts(root)
            (root / "coverage-ci-android-test-app/app/link").symlink_to(root)
            missing = []
            assemble(root, ("124", "abc"), missing)
            self.assertTrue(any("test-app" in error for error in missing))
            self.assertFalse((root / "coverage-android").exists())
