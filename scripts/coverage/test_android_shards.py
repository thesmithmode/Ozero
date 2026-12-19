from pathlib import Path
import tempfile
import unittest

from scripts.coverage.aggregate_coverage import ANDROID_MODULES, class_roots
from scripts.coverage.android_shards import SHARDS, assemble, tasks


class AndroidShardsTest(unittest.TestCase):
    def test_partition_and_tasks(self):
        modules = [module for group in SHARDS.values() for module in group]
        self.assertCountEqual(modules, [*ANDROID_MODULES, "buildSrc"])
        self.assertEqual(SHARDS["app"], ("app",))
        self.assertNotIn("engine-gfvpn", modules)
        for shard, group in SHARDS.items():
            for module in group:
                self.assertIn(f":{module}:jacocoTestCoverageVerification", tasks(shard))
                self.assertIn(f":{module}:jacocoTestReport", tasks(shard))
                test = "test" if module in ("buildSrc", "shared-warp-settings") else "testDebugUnitTest"
                self.assertIn(f":{module}:{test}", tasks(shard))

    def test_rejects_stale_or_missing_shards(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for shard, modules in SHARDS.items():
                source = root / f"coverage-android-{shard}"
                source.mkdir()
                (source / "coverage-origin.txt").write_text("123 abc" if shard == "app" else "124 abc")
                for module in modules:
                    (source / module).mkdir()
            missing = []
            assemble(root, ("124", "abc"), missing)
            self.assertTrue(any("app" in message for message in missing))
            self.assertFalse((root / "coverage-android/coverage-origin.txt").exists())
            self.assertFalse((root / "coverage-android/app").exists())

    def test_assembles_only_owned_modules(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for shard, modules in SHARDS.items():
                source = root / f"coverage-android-{shard}"
                source.mkdir()
                (source / "coverage-origin.txt").write_text("124 abc")
                for module in (*modules, "dependency", "engine-gfvpn"):
                    (source / module / "build/tmp/kotlin-classes/debug").mkdir(parents=True)
                    (source / module / "origin").write_text(shard)
            missing = []
            assemble(root, ("124", "abc"), missing)
            self.assertEqual(missing, [])
            self.assertFalse((root / "coverage-android/dependency").exists())
            self.assertEqual("app", (root / "coverage-android/engine-gfvpn/origin").read_text())
            self.assertEqual(len(ANDROID_MODULES) + 2, len(class_roots(root)))
            self.assertEqual((root / "coverage-android/coverage-origin.txt").read_text(), "124 abc")

    def test_workflow_uses_partition_and_assembly(self):
        workflow = Path(".github/workflows/coverage-only.yml").read_text()
        android = workflow.split("\n  android:\n", 1)[1].split("\n  gfvpn:\n", 1)[0]
        self.assertIn("matrix.shard", android)
        self.assertIn("scripts.coverage.android_shards", android)
        self.assertIn("coverage-android-${{ matrix.shard }}", android)
        self.assertIn("scripts/verify-junit-nonzero.py $modules", android)
        self.assertIn("--android-shards", workflow)
        self.assertIn(":engine-gfvpn:jacocoTestCoverageVerification", workflow)
