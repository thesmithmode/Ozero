import hashlib
import importlib.machinery
import importlib.util
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
KEY_PATH = ROOT / ".github/scripts/fptn-conan-cache-key.py"
loader = importlib.machinery.SourceFileLoader("fptn_conan_key", str(KEY_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
cache_key = importlib.util.module_from_spec(spec)
loader.exec_module(cache_key)


class FptnConanCacheKeyTest(unittest.TestCase):
    def test_only_fixed_time_patch_contents_are_ignored(self):
        source = (ROOT / "desktop/scripts/native/fptn/stage.py").read_text(encoding="utf-8")
        original = cache_key.stage_fingerprint(source)
        changed_time_patch = source.replace("pool.ntp.org", "other.example")
        self.assertNotEqual(source, changed_time_patch)
        self.assertEqual(original, cache_key.stage_fingerprint(changed_time_patch))

        changed_path = source.replace('root / "time_provider.h"', 'root / "conanfile.py"')
        self.assertNotEqual(source, changed_path)
        self.assertNotEqual(original, cache_key.stage_fingerprint(changed_path))

        changed_install = source.replace('"--build=missing"', '"--build=never"')
        self.assertNotEqual(source, changed_install)
        self.assertNotEqual(original, cache_key.stage_fingerprint(changed_install))

    def test_adding_cpp_patch_and_its_call_preserves_dependency_key(self):
        source = (ROOT / "desktop/scripts/native/fptn/stage.py").read_text(encoding="utf-8")
        start = source.index("def patch_local_time_source(")
        end = source.index("def copy_overlay(", start)
        without_patch = source[:start] + source[end:]
        without_patch = without_patch.replace("        patch_local_time_source(source)\n", "")
        self.assertNotEqual(source, without_patch)
        self.assertEqual(cache_key.stage_fingerprint(source), cache_key.stage_fingerprint(without_patch))

        changed_call = source.replace("        patch_local_time_source(source)", "        patch_local_time_source(dependencies)")
        self.assertNotEqual(cache_key.stage_fingerprint(source), cache_key.stage_fingerprint(changed_call))

    def test_workflow_migrates_only_exact_trusted_cache(self):
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        self.assertEqual(workflow.count("id: fptn-conan-migration-validation"), 2)
        self.assertEqual(workflow.count("python .github/scripts/fptn-conan-cache-key.py verify"), 2)
        self.assertEqual(workflow.count("steps.fptn-conan-migration-validation.outcome == 'success'"), 2)
        self.assertEqual(workflow.count("id: fptn-conan-normalized"), 2)
        self.assertEqual(workflow.count("lookup-only: true"), 2)
        self.assertEqual(workflow.count("steps.fptn-conan-key.outputs.fingerprint != ''"), 4)
        self.assertEqual(workflow.count("name: Save FPTN Conan dependency cache"), 2)
        self.assertEqual(workflow.count("-fptn-cmake-4.4.5-conan-2.24.0-"), 2)

    def test_extra_action_in_time_patch_is_not_ignored(self):
        source = (ROOT / "desktop/scripts/native/fptn/stage.py").read_text(encoding="utf-8")
        modified = source.replace(
            '    root = source / "src/fptn-protocol-lib/time"',
            '    root = source / "src/fptn-protocol-lib/time"\n    touch_conanfile(source)',
        )
        self.assertNotEqual(source, modified)
        self.assertNotEqual(cache_key.stage_fingerprint(source), cache_key.stage_fingerprint(modified))

    def test_patch_call_nested_under_condition_keeps_the_raw_source_fingerprint(self):
        source = (ROOT / "desktop/scripts/native/fptn/stage.py").read_text(encoding="utf-8")
        nested_call = source.replace(
            "        patch_local_time_source(source)\n",
            "        if should_patch:\n            patch_local_time_source(source)\n",
        )
        self.assertNotEqual(source, nested_call)
        self.assertEqual(hashlib.sha256(nested_call.encode("utf-8")).hexdigest(),
                         cache_key.stage_fingerprint(nested_call))


if __name__ == "__main__":
    unittest.main()
