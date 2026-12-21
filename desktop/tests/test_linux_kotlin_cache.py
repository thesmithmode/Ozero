import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
INIT = ROOT / ".github/scripts/linux-kotlin-cache.init.gradle"


def job(workflow, name):
    text = (ROOT / f".github/workflows/{workflow}.yml").read_text()
    return re.search(rf"(?ms)^  {name}:\n(.*?)(?=^  [\w-]+:|\Z)", text).group(1)


class LinuxKotlinCacheTest(unittest.TestCase):
    def test_only_requested_jobs_enable_scoped_cache(self):
        for workflow, name, tasks in (
            ("desktop", "desktop-kotlin-tests", 'ktlintCheck detekt'),
        ):
            with self.subTest(workflow=workflow):
                section = job(workflow, name)
                self.assertIn("--build-cache", section)
                self.assertIn("--init-script ../.github/scripts/linux-kotlin-cache.init.gradle", section)
                self.assertIn(tasks, section)
                self.assertIn("setup-gradle@v4", section)
                self.assertNotIn(" -x ", section)
        coverage = (ROOT / ".github/workflows/coverage-only.yml").read_text()
        self.assertNotIn("  linux-tests:", coverage)
        self.assertNotIn("jvmTest", coverage)

    def test_cache_is_limited_and_tests_always_execute(self):
        script = INIT.read_text()
        self.assertIn("allprojects", script)
        self.assertIn("instanceof Test", script)
        self.assertIn("upToDateWhen { false }", script)
        self.assertIn("doNotCacheIf", script)
        self.assertIn("JavaCompile", script)
        self.assertIn("org.jetbrains.kotlin.gradle.tasks.KotlinCompile", script)
        self.assertIn("tasks.configureEach", script)


if __name__ == "__main__":
    unittest.main()
