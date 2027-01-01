from pathlib import Path
from contextlib import chdir, redirect_stdout
from io import StringIO
import subprocess
import tempfile
import unittest
from unittest.mock import patch
from xml.etree import ElementTree as ET

from scripts.coverage.aggregate_coverage import ANDROID_MODULES, class_roots
from scripts.coverage.android_shards import JOBS, assemble, stage, summarize_app_files, summary


def artifacts(root: Path) -> None:
    for job, modules in JOBS.items():
        source = root / f"coverage-ci-android-{job}"
        source.mkdir()
        (source / "coverage-origin.txt").write_text("124 abc")
        for module in modules:
            (source / module / "build/tmp/kotlin-classes/debug").mkdir(parents=True)
            (source / module / "data").write_text(job)


class AndroidShardsTest(unittest.TestCase):
    def test_stage_publishes_only_required_reports_and_preserves_execution_inputs(self):
        required = (
            "app/build/reports/jacoco/jacocoTestReport/jacocoTestReport.xml",
            "app/build/jacoco/testDebugUnitTest.exec",
            "app/build/tmp/kotlin-classes/debug/example/App.class",
            "app/build/test-results/testDebugUnitTest/TEST-example.AppTest.xml",
        )
        unrelated = (
            "app/build/reports/jacoco/html/example/App.kt.html",
            "app/build/test-results/testDebugUnitTest/binary/output.bin",
            "app/build/test-results/testDebugUnitTest/log.xml",
        )
        with tempfile.TemporaryDirectory() as tmp, chdir(tmp), patch.dict(
            "os.environ", GITHUB_RUN_ID="124", GITHUB_SHA="abc",
        ):
            for name in required + unrelated:
                path = Path(name)
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"fixture")
            output = Path("stage")
            stage("test-app", output)
            files = {str(f.relative_to(output)) for f in output.rglob("*") if f.is_file()}
            self.assertEqual(files, {*required, "coverage-origin.txt"})
            self.assertEqual((output / "coverage-origin.txt").read_text(), "124 abc")
            for name in required:
                self.assertEqual((output / name).read_bytes(), b"fixture")

    def test_stage_rejects_symlink_even_in_unpublished_html(self):
        with tempfile.TemporaryDirectory() as tmp, chdir(tmp), patch.dict(
            "os.environ", GITHUB_RUN_ID="124", GITHUB_SHA="abc",
        ):
            for name in ("reports/jacoco/jacocoTestReport.xml", "jacoco/testDebugUnitTest.exec"):
                path = Path("app/build") / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"fixture")
            Path("app/build/reports/jacoco/index.html").symlink_to("jacocoTestReport.xml")
            with self.assertRaisesRegex(ValueError, "Unsafe coverage directory"):
                stage("test-app", Path("stage"))

    def test_summary_keeps_small_branch_gaps_beyond_the_first_thirty_files(self):
        package = ET.Element("package", name="p")
        for index in range(32):
            source = ET.SubElement(package, "sourcefile", name=f"File{index}.kt")
            missed = 31 - index
            ET.SubElement(source, "counter", type="BRANCH", missed=str(missed))
            ET.SubElement(source, "line", nr="17", mb=str(missed))
        root = ET.Element("report")
        root.append(package)
        output = StringIO()
        with redirect_stdout(output):
            summarize_app_files(root)
        rows = output.getvalue().splitlines()
        self.assertEqual(len(rows), 31)
        self.assertEqual(rows[-1], "  p/File30.kt: branches missed 1 (lines: 17=1)")

    def test_missing_branches_show_only_affected_lines_with_counts(self):
        root = ET.fromstring('<report><package name="p"><sourcefile name="A">'
                             '<line nr="2" mb="0"/><line nr="3" mb="2"/><line nr="7" mb="1"/>'
                             '<counter type="BRANCH" missed="3"/></sourcefile></package></report>')
        output = StringIO()
        with redirect_stdout(output):
            summarize_app_files(root)
        self.assertEqual('  p/A: branches missed 3 (lines: 3=2, 7=1)\n', output.getvalue())

    def test_missing_branch_details_are_bounded_and_sorted_by_line_number(self):
        lines = ''.join(f'<line nr="{n}" mb="1"/>' for n in range(21, 0, -1))
        root = ET.fromstring(f'<report><package name="p"><sourcefile name="A">{lines}'
                             '<counter type="BRANCH" missed="21"/></sourcefile></package></report>')
        output = StringIO()
        with redirect_stdout(output):
            summarize_app_files(root)
        expected = ", ".join(f"{n}=1" for n in range(1, 21))
        self.assertEqual(f"  p/A: branches missed 21 (lines: {expected}, ...)\n", output.getvalue())

    def test_summary_reports_app_class_and_file_gaps_in_order(self):
        with tempfile.TemporaryDirectory() as tmp:
            report = Path(tmp) / 'app/build/reports/jacoco/jacocoTestReport.xml'
            report.parent.mkdir(parents=True)
            classes = ''.join(f'<class name="C{i}"><counter type="LINE" missed="{i}"/></class>'
                              for i in range(1, 7))
            report.write_text(f'<report><package name="p">{classes}'
                              '<sourcefile name="B"><counter type="BRANCH" missed="2"/></sourcefile>'
                              '<sourcefile name="A"><counter type="BRANCH" missed="2"/></sourcefile>'
                              '</package><counter type="LINE" covered="3" missed="1"/></report>')
            output = StringIO()
            with patch('scripts.coverage.android_shards.Path', side_effect=lambda path: Path(tmp) / path), redirect_stdout(output):
                summary('test-app')
            lines = output.getvalue().splitlines()
            self.assertIn('line 3/4 (75.00%), branch 0/0 (100.00%)', lines[0])
            self.assertEqual(lines[1:6], [f'  C{i}: lines missed {i}, branches missed 0' for i in range(6, 1, -1)])
            self.assertEqual(lines[6:], ['  p/A: branches missed 2', '  p/B: branches missed 2'])

    def test_android_diagnostics_use_declarations_and_format_suppressed_failures_safely(self):
        root = Path(__file__).resolve().parents[2]
        with tempfile.TemporaryDirectory() as tmp:
            project = Path(tmp)
            (project / 'settings.gradle').write_text("rootProject.name = 'diagnostics-fixture'\n")
            (project / 'build.gradle').write_text('')
            source = project / 'sources'
            source.mkdir()
            (source / 'DifferentFile.kt').write_text(
                'package ru.ozero.fixture\nclass FirstTest\nclass SecondTest\n')
            init = project / 'diagnostics.gradle'
            init.write_text((root / '.github/scripts/android-coverage.init.gradle').read_text() + r'''
gradle.projectsEvaluated {
    def owners = AndroidTestDiagnostics.classes(new File(gradle.rootProject.projectDir, 'sources'))
    assert AndroidTestDiagnostics.owner('ru.ozero.fixture.SecondTest', owners) == 'ru.ozero.fixture.SecondTest'
    assert AndroidTestDiagnostics.owner('ru.ozero.fixture.Secret', owners) == 'unknown'
    assert AndroidTestDiagnostics.exceptionName('kotlinx.coroutines.test.UncaughtExceptionsBeforeTest') == 'kotlinx.coroutines.test.UncaughtExceptionsBeforeTest'
    assert AndroidTestDiagnostics.exceptionName('private.value') == 'unknown'
    def failure = new AssertionError((Object) 'private message')
    failure.stackTrace = [new StackTraceElement('ru.ozero.fixture.FirstTest', 'private', '/private/path', 17)] as StackTraceElement[]
    def suppressed = new IllegalStateException('secret')
    suppressed.stackTrace = [new StackTraceElement('ru.ozero.fixture.SecondTest', 'private', '/private/path', 42)] as StackTraceElement[]
    failure.addSuppressed(suppressed)
    assert AndroidTestDiagnostics.failure('ru.ozero.fixture.SecondTest', owners, [failure]) ==
        'ANDROID_TEST_FAILURE class=ru.ozero.fixture.SecondTest exceptions=java.lang.AssertionError:17,java.lang.IllegalStateException:42'
    def unlisted = new RuntimeException('private')
    unlisted.stackTrace = [new StackTraceElement('ru.ozero.fixture.FirstTest', 'private', '/private/path', 1000001)] as StackTraceElement[]
    assert AndroidTestDiagnostics.failure('ru.ozero.fixture.FirstTest', owners, [unlisted]) ==
        'ANDROID_TEST_FAILURE class=ru.ozero.fixture.FirstTest exceptions=unknown:unknown'
    def many = (1..30).collect { new IllegalArgumentException('private') }
    def bounded = AndroidTestDiagnostics.failure('ru.ozero.fixture.Secret', owners, many)
    assert bounded.startsWith('ANDROID_TEST_FAILURE class=unknown ')
    assert bounded.count(',') == 15
    assert !bounded.contains('private')
    def progress = new AndroidTestProgress(owners)
    progress.startClass('ru.ozero.fixture.FirstTest')
    progress.startClass('ru.ozero.fixture.SecondTest')
    progress.startTest('ru.ozero.fixture.FirstTest')
    progress.startTest('ru.ozero.fixture.SecondTest')
    progress.startTest('ru.ozero.fixture.Secret with private argument')
    progress.endTest('ru.ozero.fixture.FirstTest')
    progress.endClass('ru.ozero.fixture.FirstTest')
    assert progress.snapshot() == 'ANDROID_TEST_PROGRESS classes=ru.ozero.fixture.SecondTest:1 tests=ru.ozero.fixture.SecondTest:1,unknown:1'
    progress.endTest('ru.ozero.fixture.SecondTest')
    progress.endTest('ru.ozero.fixture.Secret with private argument')
    assert progress.snapshot() == 'ANDROID_TEST_PROGRESS classes=ru.ozero.fixture.SecondTest:1 tests=none'
    progress.endClass('ru.ozero.fixture.SecondTest')
    assert progress.snapshot() == 'ANDROID_TEST_PROGRESS classes=none tests=none'
    assert !progress.snapshot().contains('private')
    def manyOwners = (1..40).collect { 'ru.ozero.fixture.Test' + it } as Set
    def crowded = new AndroidTestProgress(manyOwners)
    manyOwners.each { crowded.startTest(it) }
    assert crowded.snapshot().endsWith(',other:8')
    assert crowded.snapshot().count(':') == 33
}
''')
            subprocess.run([str(root / 'gradlew'), '--no-configuration-cache', '-p', str(project),
                            '--init-script', str(init), 'help'], check=True, capture_output=True, timeout=120)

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
