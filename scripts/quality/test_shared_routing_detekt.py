import pathlib
import subprocess
import unittest
import uuid


ROOT = pathlib.Path(__file__).resolve().parents[2]


class SharedRoutingDetektTest(unittest.TestCase):
    def test_detects_new_oversized_function_in_shared_routing(self):
        name = f"DetektQualityFixture{uuid.uuid4().hex}"
        source = ROOT / "shared-routing-ui/src/commonMain/kotlin" / f"{name}.kt"
        source.parent.mkdir(parents=True, exist_ok=True)
        source.write_text(
            f"fun {name}() {{\n" + "    println(1)\n" * 121 + "}\n",
            encoding="utf-8",
        )
        try:
            result = subprocess.run(
                [str(ROOT / "gradlew"), "-p", str(ROOT / "desktop"), ":shared-routing-ui:detekt", "--rerun-tasks", "--console=plain"],
                cwd=ROOT, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                timeout=600, check=False,
            )
            self.assertNotEqual(result.returncode, 0, result.stdout)
            self.assertIn(name, result.stdout)
            self.assertIn("LongMethod", result.stdout)
        finally:
            source.unlink(missing_ok=True)


if __name__ == "__main__":
    unittest.main()
