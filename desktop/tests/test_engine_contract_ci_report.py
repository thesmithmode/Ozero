import importlib.util
import io
import json
import tarfile
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from contextlib import redirect_stderr, redirect_stdout
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "desktop/scripts/run_engine_contract_ci.py"
SPEC = importlib.util.spec_from_file_location("engine_contract_ci", SCRIPT)
engine_ci = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(engine_ci)


class EngineContractCiReportTest(unittest.TestCase):
    def test_catalog_covers_all_engine_ids_and_selections_exist(self):
        self.assertEqual(
            set(engine_ci.ENGINES),
            {"BYEDPI", "FPTN", "MASQUE", "WARP", "OPERA", "SINGBOX", "URNETWORK", "GFVPN"},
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
        self.assertIn("offline", outcomes["GFVPN"]["coverage"])
        self.assertIn("no connectivity or traffic assertion", outcomes["GFVPN"]["coverage"])
        report = engine_ci.markdown_report(outcomes)
        self.assertIn("do not prove VPN connectivity or routed traffic", report)
        self.assertIn("existing Linux routing and functional smoke jobs", report)

    def test_missing_selected_class_is_a_hard_failure(self):
        outcomes = engine_ci.engine_results({}, {"SINGBOX": ["missing test source"]})
        self.assertEqual(outcomes["SINGBOX"]["status"], "missing-selection")
        self.assertEqual(outcomes["BYEDPI"]["status"], "not-run")

    def test_byedpi_requires_both_lifecycle_classes(self):
        names = engine_ci.ENGINES["BYEDPI"]["classes"]
        port_class = "ru.ozero.desktop.engines.byedpi.ByeDpiDesktopEnginePortLifecycleTest"
        self.assertIn(port_class, names)
        self.assertIsNotNone(engine_ci.selected_test_file(engine_ci.TEST_ROOT, port_class))
        results = {name: {"tests": 1, "failures": 0, "errors": 0, "skipped": 0} for name in names}
        del results[port_class]
        self.assertEqual(engine_ci.engine_results(results)["BYEDPI"]["status"], "not-run")

    def test_masque_readiness_and_recovery_require_their_own_results(self):
        names = engine_ci.ENGINES["MASQUE"]["classes"]
        required = {
            "DesktopMasqueAdapterReadinessMatrixTest",
            "DesktopMasquePolicyProofTest",
            "MasqueCancellationRecoveryTest",
            "MasqueTrafficProofTest",
        }
        self.assertTrue(required.issubset({name.rsplit(".", 1)[-1] for name in names}))
        results = {name: {"tests": 1, "failures": 0, "errors": 0, "skipped": 0} for name in names}
        missing = next(name for name in names if name.endswith(".MasqueTrafficProofTest"))
        del results[missing]
        self.assertEqual(engine_ci.engine_results(results)["MASQUE"]["status"], "not-run")

    def test_gfvpn_uses_desktop_controller_and_policy_contracts_without_claiming_traffic(self):
        spec = engine_ci.ENGINES["GFVPN"]
        self.assertIn("ru.ozero.desktop.settings.DesktopGfVpnControllerTest", spec["classes"])
        self.assertIn("ru.ozero.desktop.DesktopEngineSessionVerifierBoundaryTest", spec["classes"])
        self.assertIn("no connectivity or traffic assertion", spec["coverage"])
        results = {name: {"tests": 2, "failures": 0, "errors": 0, "skipped": 0} for name in spec["classes"]}
        results[spec["classes"][0]]["skipped"] = 2
        self.assertEqual(engine_ci.engine_results(results)["GFVPN"]["status"], "not-run")

    def test_artifact_requires_matching_origin_and_real_junit(self):
        sha = "a" * 40
        with tempfile.TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            archive = root / "linux.tar"
            with tarfile.open(archive, "w") as tar:
                for name, data in (
                    ("desktop/build/jacoco/linux-origin.txt", f"123 {sha}\n".encode()),
                    ("desktop/build/jacoco/linux-tests-completed.txt", b"linux\n"),
                    ("desktop/build/test-results/test/TEST-example.xml", b"<testsuite/>"),
                ):
                    member = tarfile.TarInfo(name)
                    member.size = len(data)
                    tar.addfile(member, io.BytesIO(data))
            self.assertTrue(engine_ci.restore_junit(archive, root / "reports", "123", sha))
            self.assertTrue((root / "reports/TEST-example.xml").is_file())
            for run_id, revision in (("124", sha), ("123", "b" * 40), ("", sha)):
                with self.subTest(run_id=run_id, revision=revision), self.assertRaises(ValueError):
                    engine_ci.restore_junit(archive, root / "other", run_id, revision)

    def test_coverage_marker_does_not_claim_tests_completed(self):
        sha = "a" * 40
        with tempfile.TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            archive = root / "linux.tar"
            with tarfile.open(archive, "w") as tar:
                for name, data in (
                    ("desktop/build/jacoco/linux-origin.txt", f"123 {sha}\n".encode()),
                    ("desktop/build/jacoco/linux-completed.txt", b"linux\n"),
                    ("desktop/build/test-results/test/TEST-example.xml", b"<testsuite/>"),
                ):
                    member = tarfile.TarInfo(name)
                    member.size = len(data)
                    tar.addfile(member, io.BytesIO(data))
            self.assertFalse(engine_ci.restore_junit(archive, root / "reports", "123", sha))

    def test_corrupt_junit_does_not_silently_pass(self):
        with tempfile.TemporaryDirectory() as temp_dir:
            Path(temp_dir, "TEST-invalid.xml").write_text("<testsuite>", encoding="utf-8")
            with self.assertRaises(ET.ParseError):
                engine_ci.collect_test_results(temp_dir)

    def test_junit_diagnostics_are_valid_private_and_fail_closed(self):
        sha = "a" * 40
        first = b'<testsuite name="private" tests="2" failures="1" timestamp="2026-12-31T12:34:56" sensitive-attribute="x" xmlns:z="https://hidden.example"><z:hidden-tag>secret</z:hidden-tag><testcase name="[1] https://private.example/path" classname="person@example.com" time="0.5"><failure message="token=secret">private person &amp; https://private.example/path</failure></testcase><testcase name="other" classname="person@example.com" /></testsuite>'
        selected_class = engine_ci.ENGINES["WARP"]["classes"][0]
        first = first.replace(b"person@example.com", selected_class.encode(), 1)
        second = b'<testsuite name="other private" tests="1"><testcase name="other" classname="person@example.com" /></testsuite>'
        with tempfile.TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            archive = root / "linux.tar"
            with tarfile.open(archive, "w") as tar:
                for name, data in (
                    ("desktop/build/jacoco/linux-origin.txt", f"123 {sha}\n".encode()),
                    ("desktop/build/jacoco/linux-tests-completed.txt", b"linux\n"),
                    ("desktop/build/test-results/test/TEST-private-first.xml", first),
                    ("desktop/build/test-results/test/TEST-private-second.xml", second),
                ):
                    member = tarfile.TarInfo(name)
                    member.size = len(data)
                    tar.addfile(member, io.BytesIO(data))
            output = root / "output"
            output.mkdir()
            with patch.dict(engine_ci.os.environ, {"GITHUB_RUN_ID": "123", "GITHUB_SHA": sha}):
                _, error = engine_ci.load_artifact(archive, output)
                self.assertIsNone(error)
                reports = sorted((output / "junit").glob("*.xml"))
                self.assertEqual([p.name for p in reports], ["TEST-suite-1.xml", "TEST-suite-2.xml"])
                data = [p.read_text(encoding="utf-8") for p in reports]
                suites = [ET.fromstring(value) for value in data]
                self.assertEqual([s.get("name") for s in suites], ["suite-1", "suite-2"])
                self.assertNotIn("timestamp", suites[0].attrib)
                cases = [case for suite in suites for case in suite.findall("testcase")]
                self.assertEqual(len({(case.get("classname"), case.get("name")) for case in cases}), 3)
                self.assertEqual((suites[0].get("tests"), suites[0].get("failures"), cases[0].get("time")), ("2", "1", "0.5"))
                self.assertIsNotNone(cases[0].find("failure"))
                self.assertIsNone(cases[1].find("failure"))
                self.assertIn("&lt;redacted&gt;", data[0])
                for private in ("private", "person@example.com", "secret", "sensitive-attribute", "hidden-tag", "hidden.example"):
                    self.assertNotIn(private, "".join(data))
                for target, name in ((engine_ci, "sanitize_junit"), (engine_ci.shutil, "move")):
                    with self.subTest(failure=name), patch.object(target, name, side_effect=OSError("failed")):
                        with redirect_stdout(io.StringIO()):
                            status = engine_ci.main(["--archive", str(archive), "--output-dir", str(output)])
                    result = json.loads((output / "results.json").read_text(encoding="utf-8"))
                    self.assertEqual(status, 1)
                    self.assertIsNotNone(result["artifact_error"])
                    self.assertEqual(result["engines"]["WARP"]["classes"][selected_class]["failures"], 1)
                    self.assertIn("1 failed", (output / "summary.md").read_text(encoding="utf-8"))
                    self.assertFalse((output / "junit").exists())
                engine_ci.load_artifact(archive, output)
                before = {p.name: p.read_bytes() for p in (output / "junit").iterdir()}
                with patch.object(engine_ci.shutil, "rmtree", side_effect=OSError("/private/person@example.com")):
                    with self.assertRaises(OSError) as raised:
                        engine_ci.load_artifact(archive, output)
                self.assertNotIn("person@example.com", str(raised.exception))
                self.assertTrue(raised.exception.__suppress_context__)
                self.assertEqual(before, {p.name: p.read_bytes() for p in (output / "junit").iterdir()})

    def test_incomplete_run_reports_each_engine_but_fails_aggregate(self):
        sha = "a" * 40
        names = {name for spec in engine_ci.ENGINES.values() for name in spec["classes"]}
        cases = "".join(f'<testcase classname="{name}" name="ok" />' for name in sorted(names))
        files = {
            "desktop/build/jacoco/linux-origin.txt": f"123 {sha}\n".encode(),
            "desktop/build/test-results/test/TEST-contract.xml": f"<testsuite>{cases}</testsuite>".encode(),
        }
        with tempfile.TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            archive = root / "linux.tar"
            with tarfile.open(archive, "w") as tar:
                for name, data in files.items():
                    member = tarfile.TarInfo(name)
                    member.size = len(data)
                    tar.addfile(member, io.BytesIO(data))
            with (
                patch.dict(engine_ci.os.environ, {"GITHUB_RUN_ID": "123", "GITHUB_SHA": sha}),
                patch.object(engine_ci, "selected_test_files", return_value={}),
                redirect_stdout(io.StringIO()),
            ):
                result = engine_ci.main(["--archive", str(archive), "--output-dir", str(root / "report")])
            report = json.loads((root / "report/results.json").read_text(encoding="utf-8"))
            files["desktop/build/jacoco/linux-tests-completed.txt"] = b"linux\n"
            with tarfile.open(archive, "w") as tar:
                for name, data in files.items():
                    member = tarfile.TarInfo(name)
                    member.size = len(data)
                    tar.addfile(member, io.BytesIO(data))
            for error in (OSError(), OSError("/private/person@example.com/secret.xml")):
                with (
                    self.subTest(error=str(error)),
                    patch.dict(engine_ci.os.environ, {"GITHUB_RUN_ID": "123", "GITHUB_SHA": sha}),
                    patch.object(engine_ci, "selected_test_files", return_value={}),
                    patch.object(engine_ci, "sanitize_junit", side_effect=error),
                    redirect_stdout(io.StringIO()) as stdout,
                ):
                    failure = engine_ci.main(["--archive", str(archive), "--output-dir", str(root / "report")])
                json_text = (root / "report/results.json").read_text(encoding="utf-8")
                summary = (root / "report/summary.md").read_text(encoding="utf-8")
                failed_report = json.loads(json_text)
                self.assertEqual(failure, 1)
                self.assertTrue(failed_report["artifact_error"])
                self.assertTrue(all(item["status"] == "passed" for item in failed_report["engines"].values()))
                for private in ("person@example.com", "/private/", "secret.xml"):
                    self.assertNotIn(private, json_text + summary + stdout.getvalue())
            for broken in (
                f'<testsuite tests="{len(names)}" failures="1">{cases}</testsuite>'.encode(),
                f'<testsuite tests="{len(names) + 1}" failures="0">{cases}<testcase name="extra"/></testsuite>'.encode(),
                f'<testsuite tests="{len(names) + 1}" failures="0">{cases}<testcase name="extra" classname=""/></testsuite>'.encode(),
                f'<testsuite tests="{len(names) + 1}" failures="0">{cases}<testcase name="extra" classname="   "/></testsuite>'.encode(),
                b'<?xml version="1.0" encoding="person@example.com"?><testsuite/>',
            ):
                files["desktop/build/test-results/test/TEST-contract.xml"] = broken
                with tarfile.open(archive, "w") as tar:
                    for name, data in files.items():
                        member = tarfile.TarInfo(name)
                        member.size = len(data)
                        tar.addfile(member, io.BytesIO(data))
                with (
                    patch.dict(engine_ci.os.environ, {"GITHUB_RUN_ID": "123", "GITHUB_SHA": sha}),
                    patch.object(engine_ci, "selected_test_files", return_value={}),
                    redirect_stdout(io.StringIO()) as stdout,
                    redirect_stderr(io.StringIO()) as stderr,
                ):
                    failure = engine_ci.main(["--archive", str(archive), "--output-dir", str(root / "report")])
                json_text = (root / "report/results.json").read_text(encoding="utf-8")
                summary = (root / "report/summary.md").read_text(encoding="utf-8")
                self.assertEqual(failure, 1)
                self.assertTrue(json.loads(json_text)["artifact_error"])
                self.assertFalse((root / "report/junit").exists())
                self.assertNotIn("person@example.com", json_text + summary + stdout.getvalue() + stderr.getvalue())
        self.assertEqual(result, 1)
        self.assertIsNotNone(report["artifact_error"])
        self.assertTrue(all(item["status"] == "passed" for item in report["engines"].values()))


if __name__ == "__main__":
    unittest.main()
