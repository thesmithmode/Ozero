import importlib.util
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "desktop/scripts/run_engine_contract_ci.py"
SPEC = importlib.util.spec_from_file_location("engine_contract_ci", SCRIPT)
engine_ci = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(engine_ci)


class EngineContractCiReportTest(unittest.TestCase):
    def test_catalog_covers_ten_engine_ids_and_all_selections_exist(self):
        self.assertEqual(
            set(engine_ci.ENGINES),
            {"BYEDPI", "FPTN", "MASQUE", "WARP", "OPERA", "SINGBOX", "MASTERDNS", "URNETWORK", "GFVPN", "TGWSS"},
        )
        self.assertFalse(any(engine_ci.selected_test_files().values()))
        enum_source = (ROOT / "engines-core/src/main/java/ru/ozero/enginescore/EngineId.kt").read_text(encoding="utf-8")
        import re

        declared_ids = set(re.findall(r"^\s{4}([A-Z][A-Z0-9_]*)\(", enum_source, re.MULTILINE))
        self.assertEqual(set(engine_ci.ENGINES), declared_ids)

    def test_junit_results_are_reported_independently_per_engine(self):
        passing_class = engine_ci.ENGINES["BYEDPI"]["classes"][0]
        failing_class = engine_ci.ENGINES["FPTN"]["classes"][0]
        with tempfile.TemporaryDirectory() as temp_dir:
            Path(temp_dir, "TEST-contract.xml").write_text(
                f"""<testsuite><testcase classname="{passing_class}" name="ok" />
                <testcase classname="{failing_class}" name="bad"><failure message="failed" /></testcase>
                </testsuite>""",
                encoding="utf-8",
            )
            results = engine_ci.collect_test_results(temp_dir)
        outcomes = engine_ci.engine_results(results)
        self.assertEqual(outcomes["BYEDPI"]["status"], "not-run")
        self.assertEqual(outcomes["FPTN"]["status"], "failed")
        self.assertEqual(outcomes["MASQUE"]["status"], "not-run")

    def test_all_skipped_selection_does_not_count_as_executed_and_coverage_is_labeled(self):
        warp_class = engine_ci.ENGINES["WARP"]["classes"][0]
        results = {warp_class: {"tests": 2, "failures": 0, "errors": 0, "skipped": 2}}
        outcomes = engine_ci.engine_results(results)
        self.assertEqual(outcomes["WARP"]["status"], "not-run")
        self.assertIn("offline", outcomes["TGWSS"]["coverage"])
        self.assertIn("no connectivity or traffic assertion", outcomes["TGWSS"]["coverage"])
        report = engine_ci.markdown_report(outcomes, 1)
        self.assertIn("do not prove VPN connectivity or routed traffic", report)
        self.assertIn("existing Linux routing and functional smoke jobs", report)

    def test_missing_selected_class_is_a_hard_failure(self):
        outcomes = engine_ci.engine_results({}, {"SINGBOX": ["missing test source"]})
        self.assertEqual(outcomes["SINGBOX"]["status"], "missing-selection")
        self.assertEqual(outcomes["BYEDPI"]["status"], "not-run")


if __name__ == "__main__":
    unittest.main()
