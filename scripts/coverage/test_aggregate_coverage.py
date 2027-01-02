import ast
import fnmatch
import hashlib
import gzip
import json
import os
import subprocess
import re
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET
from collections import defaultdict
from pathlib import Path

from scripts.coverage import aggregate_coverage as coverage
from scripts.coverage import windows_thread_dump
from scripts.coverage.stage_python_helper_report import stage


class WindowsThreadDumpTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.report = Path(temporary.name) / "threads.txt"

    def test_thread_dump_retains_only_stack_frames_and_states_of_gradle_test_workers(self):
        workers = (
            "10 org.gradle.launcher.daemon.bootstrap.GradleDaemon 8.9\n"
            "11 worker.org.gradle.process.internal.worker.GradleWorkerMain 'Gradle Test Executor 1'\n"
            "12 example.Main Gradle Test Executor 1\n"
            "13 worker.org.gradle.process.internal.worker.GradleWorkerMain 'Gradle Test Executor 2'\n"
        )
        dump = (
            '"private thread name" #1\n'
            "   java.lang.Thread.State: WAITING (parking)\n"
            "\tat java.base@17.0.2/java.lang.Object.wait(Native Method)\n"
            "\tat ru.ozero.desktop.Sample$1.run(Sample.kt:20)\n"
            "\tat invalid.data(/private/path/File.kt:12)\n"
            "private payload\n"
        )
        with patch.object(windows_thread_dump, "jcmd", side_effect=[workers, dump]) as command:
            windows_thread_dump.capture(self.report, {"11", "12"})
        command.assert_called_with("11", "Thread.print")
        output = self.report.read_text()
        self.assertIn("WAITING", output)
        self.assertIn("Object.wait(Native Method)", output)
        self.assertIn("Sample.kt:20", output)
        self.assertNotIn("private", output)

    def test_failed_thread_dump_does_not_log_command_or_child_output(self):
        with patch.object(windows_thread_dump, "jcmd", side_effect=OSError("private command")):
            windows_thread_dump.capture(self.report, {"11", "12"})
        self.assertEqual(self.report.read_text().strip(), "Thread dump unavailable: OSError")


class AggregateFixtures:
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.xml = ET.Element("coverage")
        self.files = {}
        self.lines = defaultdict(list)
        self.branches = defaultdict(list)

    def add_source(self, path, numbers, arcs):
        container = ET.SubElement(ET.SubElement(self.xml, "class", filename=path), "lines")
        for number in numbers:
            line = ET.SubElement(container, "line", number=str(number), hits="1")
            if arcs and number == arcs[0][0]:
                line.set("condition-coverage", "50% (1/2)")
        self.files[path] = {
            "executed_lines": numbers,
            "missing_lines": [],
            "executed_branches": arcs[:1],
            "missing_branches": arcs[1:],
            "summary": {
                "num_statements": len(numbers),
                "covered_lines": len(numbers),
                "missing_lines": 0,
                "num_branches": len(arcs),
                "covered_branches": len(arcs[:1]),
                "missing_branches": len(arcs[1:]),
            },
        }

    def make_reports(self):
        mapping = coverage.helper_mapping(Path.cwd())
        inverse = {key: n for n, key in mapping.items()}
        module = coverage.PYTHON_MODULES[0]
        start = inverse[module, 3]
        generated = [start, start + 1, start + 4, inverse[coverage.CORE, 1]]
        generated.extend(inverse[part, 1] for part in coverage.CORE_PARTS)
        self.add_source(module, [3, 4, 7], [(3, 4), (3, 7)])
        for path in coverage.PYTHON_MODULES[1:]:
            self.add_source(path, [2], [])
            generated.append(inverse[path, 2])
        self.add_source(coverage.POLICY_PROBE, [1, 2, 3], [(1, 2), (1, 3)])
        self.add_source(coverage.HELPER, generated, [(start, start + 4), (start, start + 1)])

    def aggregate(self):
        report = self.root / "coverage.xml"
        ET.ElementTree(self.xml).write(report)
        payload = {"meta": {"branch_coverage": True}, "files": self.files}
        report.with_suffix(".json").write_text(json.dumps(payload))
        return coverage.add_python_lines(report, self.lines, self.branches)


class AggregatePythonTest(AggregateFixtures, unittest.TestCase):
    def test_complementary_arcs_and_lines_count_once(self):
        self.make_reports()
        self.assertEqual(self.aggregate(), set(coverage.PYTHON_TARGETS))
        self.assertEqual(len(self.lines), 12 + len(coverage.CORE_PARTS))
        self.assertTrue(all(value == [True] for value in self.lines.values()))
        self.assertEqual(self.branches, {
            (coverage.PYTHON_MODULES[0], 3): [(2, 2)],
            (coverage.POLICY_PROBE, 1): [(1, 2)],
        })

    def test_file_level_publication_preserves_collector_results(self):
        self.make_reports()
        self.files[coverage.HELPER]["functions"] = {"install_user_authorization": {"executed_lines": [1]}}
        self.files[coverage.HELPER]["classes"] = {"HelperClass": {"missing_branches": []}}
        expected_sources = self.aggregate()
        report = self.root / "coverage.xml"
        generated = report.with_suffix(".json")
        original = self.root / "coverage-raw.json"
        generated.rename(original)
        stage(original, generated)
        lines, branches = defaultdict(list), defaultdict(list)
        self.assertEqual(expected_sources, coverage.add_python_lines(report, lines, branches))
        self.assertEqual(self.lines, lines)
        self.assertEqual(self.branches, branches)
        raw = json.loads(original.read_text())
        del raw["files"][coverage.HELPER]["functions"], raw["files"][coverage.HELPER]["classes"]
        self.assertEqual(raw, json.loads(generated.read_text()))

    def test_bridge_probe_source_is_counted_at_its_exact_generated_lines(self):
        source = "desktop/linux/helper-src/core-bridge-probe-lookups.template"
        self.assertIn(source, coverage.PYTHON_TARGETS)
        repo = Path.cwd()
        marker = b"def bridge_probe_descriptors("
        source_lines = (repo / source).read_bytes().splitlines()
        generated_lines = (repo / coverage.HELPER).read_bytes().splitlines()
        source_line = next(i for i, line in enumerate(source_lines, 1) if line.startswith(marker))
        generated_line = next(i for i, line in enumerate(generated_lines, 1) if line.startswith(marker))
        self.assertEqual((source, source_line), coverage.helper_mapping(repo)[generated_line])

    def test_helper_parts_match_assembler_and_map_new_sources(self):
        tree = ast.parse(Path("desktop/scripts/assemble-linux-net-helper.py").read_text())
        parts, = [ast.literal_eval(node.value) for node in tree.body
                  if isinstance(node, ast.Assign) and any(
                      isinstance(target, ast.Name) and target.id == "CORE_PARTS" for target in node.targets)]
        self.assertEqual(tuple(Path(path).name for path in coverage.CORE_PARTS), parts)
        mapping = coverage.helper_mapping(Path.cwd())
        for name in ("core-vpn-handover-network-manager.template", "core-warp-relay.template",
                     "core-session-classifier-dns.template"):
            source = "desktop/linux/helper-src/" + name
            self.assertIn((source, 1), mapping.values())

    def test_missing_standalone_probe_fails_closed(self):
        self.make_reports()
        del self.files[coverage.POLICY_PROBE]
        self.xml.remove(self.xml.find(f"./class[@filename='{coverage.POLICY_PROBE}']"))
        with self.assertRaisesRegex(ValueError, "incomplete Python"):
            self.aggregate()
        self.assertFalse(self.lines)

    def test_differing_branch_destinations_fail_closed(self):
        self.make_reports()
        self.files[coverage.PYTHON_MODULES[0]]["missing_branches"] = [(3, 8)]
        with self.assertRaisesRegex(ValueError, "incompatible"):
            self.aggregate()
        self.assertFalse(self.lines)

    def test_duplicate_arcs_fail_closed(self):
        self.make_reports()
        self.files[coverage.PYTHON_MODULES[0]]["missing_branches"] = [(3, 4)]
        with self.assertRaisesRegex(ValueError, "duplicate"):
            self.aggregate()

    def test_xml_and_json_disagree(self):
        self.make_reports()
        self.xml.find(".//line").set("hits", "0")
        with self.assertRaisesRegex(ValueError, "disagree"):
            self.aggregate()

class AggregatePlatformsTest(AggregateFixtures, unittest.TestCase):
    def test_incomplete_platforms(self):
        windows = self.root / "coverage-desktop/desktop/build/jacoco/windows"
        for shard in coverage.WINDOWS_SHARDS:
            (windows / shard).mkdir(parents=True)
            (windows / shard / "test.exec").write_bytes(b"data")
            (windows / shard / "completed.txt").write_bytes(shard.encode("ascii") + b"\r\n")
        _, missing = coverage.collect_reports(self.root)
        self.assertFalse(any("Windows Desktop" in item for item in missing))
        for group in coverage.FPTN_ROOTS:
            self.assertTrue(any(group in item for item in missing))
        for shard in coverage.WINDOWS_SHARDS:
            with self.subTest(shard=shard):
                marker = windows / shard / "completed.txt"
                execution = windows / shard / "test.exec"
                marker.write_text("wrong-shard")
                _, missing = coverage.collect_reports(self.root)
                self.assertTrue(any(f"Windows Desktop {shard}:" in item for item in missing))
                marker.unlink()
                _, missing = coverage.collect_reports(self.root)
                self.assertTrue(any(f"Windows Desktop {shard}:" in item for item in missing))
                marker.write_text(shard)
                execution.write_bytes(b"")
                _, missing = coverage.collect_reports(self.root)
                self.assertTrue(any(f"Windows Desktop {shard}:" in item for item in missing))
                execution.write_bytes(b"data")

    def test_windows_matrix_matches_disjoint_patterns_and_their_complement(self):
        desktop = Path(".github/workflows/desktop.yml").read_text()
        native = Path(".github/workflows/coverage-only.yml").read_text()
        self.assertNotIn("  windows-tests:", native)
        job = desktop.split("  windows-tests:", 1)[1].split("  windows-service-package-contract:", 1)[0]
        shards = re.search(r"^ +shard: \[(.+)\]$", job, re.MULTILINE).group(1).split(", ")
        self.assertEqual(shards, list(coverage.WINDOWS_SHARDS))
        self.assertEqual(len(shards), len(set(shards)))
        self.assertIn("fail-fast: false", job)
        screenshots = job.split("      - name: Upload Windows UI screenshots", 1)[1].split("      - name:", 1)[0]
        self.assertIn("if: always()", screenshots)
        self.assertIn("name: desktop-ui-screens-windows-${{ matrix.shard }}", screenshots)
        self.assertIn("path: desktop/build/reports/ui-screens/**/*.png", screenshots)
        self.assertIn("if-no-files-found: ignore", screenshots)
        groups = coverage.WINDOWS_SHARDS
        self.assertEqual([name for name, pattern in groups.items() if not pattern], [f"remaining-tests-{i}" for i in range(1, 7)])
        self.assertEqual({name: pattern for name, pattern in groups.items() if pattern}, {
            "desktop-app": "ru.ozero.desktop.DesktopApp*",
            "warp-profile-settings": "ru.ozero.desktop.settings.WarpProfileSettingsScreenTest",
            "singbox-profile-settings": "ru.ozero.desktop.settings.SingboxProfileSettingsScreenTest",
        })
        patterns = {name: pattern for name, pattern in groups.items() if pattern}
        samples = {
            "ru.ozero.desktop.DesktopAppMasqueTransportPersistenceTest": "desktop-app",
            "ru.ozero.desktop.DesktopAppOperaSettingsPersistenceTest": "desktop-app",
            "ru.ozero.desktop.DesktopAppSubscriptionLoadTest": "desktop-app",
            "ru.ozero.desktop.settings.DesktopAppSettingsTest": "remainder",
            "ru.ozero.singboxfmt.ParserTest": "remainder",
            "ru.ozero.desktop.DesktopHomeErrorCardTest": "remainder",
            "ru.ozero.desktop.settings.WarpProfileSettingsScreenTest": "warp-profile-settings",
            "ru.ozero.desktop.settings.SingboxProfileSettingsScreenTest": "singbox-profile-settings",
        }
        for cls, expected in samples.items():
            selected = [k for k, v in patterns.items() if fnmatch.fnmatchcase(cls, v)]
            self.assertEqual(selected or ["remainder"], [expected], cls)

    def test_remainder_partition_keeps_nested_classes_with_their_owner(self):
        shards = [name for name, pattern in coverage.WINDOWS_SHARDS.items() if not pattern]
        overrides = json.loads(Path("scripts/coverage/windows_shard_overrides.json").read_text())

        def shard_for(path):
            owner = path.removesuffix(".class").split("$", 1)[0]
            if owner.replace("/", ".") in overrides:
                return overrides[owner.replace("/", ".")]
            return shards[hashlib.sha256(owner.encode()).digest()[0] % len(shards)]

        self.assertEqual(overrides, {
            "ru.ozero.desktop.settings.WarpProfileSettingsDraftAndRuntimeTest": "remaining-tests-3",
            "ru.ozero.desktop.SharedUiContractTest": "remaining-tests-3",
            "ru.ozero.desktop.DesktopDnsSettingsScreenMatrixTest": "remaining-tests-4",
            "ru.ozero.desktop.settings.DesktopBackupScreenTest": "remaining-tests-5",
        })
        for owner, target in overrides.items():
            self.assertIn(target, shards)
            for pattern in filter(None, coverage.WINDOWS_SHARDS.values()):
                self.assertFalse(fnmatch.fnmatchcase(owner, pattern))
            path = owner.replace(".", "/")
            self.assertEqual(shard_for(path + ".class"), target)
            self.assertEqual(shard_for(path + "$Nested.class"), target)
            original = shards[hashlib.sha256(path.encode()).digest()[0] % len(shards)]
            expected_original = (
                "remaining-tests-5" if owner.endswith("DesktopDnsSettingsScreenMatrixTest") else "remaining-tests-6"
            )
            self.assertEqual(original, expected_original)

        assignments = set()
        for i in range(100):
            owner = f"ru/ozero/Example{i}Test"
            shard = shard_for(owner + ".class")
            self.assertEqual(shard, shard_for(owner + "$Nested.class"))
            assignments.add(shard)
        self.assertEqual(assignments, set(shards))
        home = "ru/ozero/desktop/DesktopHomeErrorCardTest"
        self.assertIn(shard_for(home + ".class"), shards)
        self.assertEqual(shard_for(home + ".class"), shard_for(home + "$Nested.class"))
        script = Path(".github/scripts/windows-coverage.init.gradle").read_text()
        self.assertIn("MessageDigest.getInstance('SHA-256')", script)
        self.assertIn("remainderIndex", script)
        self.assertIn("windows_shard_overrides.json", script)
        self.assertIn("overrides[owner.replace('/', '.')]", script)
        self.assertIn("Missing Windows shard override class", script)
        desktop = Path(".github/workflows/desktop.yml").read_text()
        job = desktop.split("  windows-tests:", 1)[1].split("  windows-service-package-contract:", 1)[0]
        matrix = re.search(r"^ +shard: \[(.+)\]$", job, re.MULTILINE).group(1).split(", ")
        self.assertCountEqual(matrix, list(coverage.WINDOWS_SHARDS))

class AggregateNativeTest(AggregateFixtures, unittest.TestCase):
    def test_go_requires_each_source_and_complete_branch_pairs(self):
        self.assertEqual(coverage.GO_TARGETS, ("desktop/scripts/native/masque/ready-hook/main.go",))
        report = self.root / "go.json"
        files = [
            {"path": path, "lines": {"6": True}, "branches": {"6:5:true": True, "6:5:false": False}}
            for path in coverage.GO_TARGETS
        ]
        report.write_text(json.dumps({"complete": True, "files": []}))
        with self.assertRaisesRegex(ValueError, "missing Go"):
            coverage.add_go_lines(report, self.lines, self.branches)
        report.write_text(json.dumps({"complete": True, "files": files}))
        coverage.add_go_lines(report, self.lines, self.branches)
        self.assertEqual(len(self.lines), len(coverage.GO_TARGETS))
        self.assertEqual(self.branches[coverage.GO_TARGETS[0], 6], [(1, 2)])
        for metadata in ({"complete": False}, {}):
            with self.subTest(metadata=metadata):
                report.write_text(json.dumps({**metadata, "files": files}))
                before_lines, before_branches = dict(self.lines), dict(self.branches)
                with self.assertRaisesRegex(ValueError, "incomplete Go"):
                    coverage.add_go_lines(report, self.lines, self.branches)
                self.assertEqual(self.lines, before_lines)
                self.assertEqual(self.branches, before_branches)
        del files[0]["branches"]["6:5:false"]
        report.write_text(json.dumps({"complete": True, "files": files}))
        with self.assertRaisesRegex(ValueError, "incomplete Go"):
            coverage.add_go_lines(report, self.lines, self.branches)

    def test_go_decision_inventory_rejects_partially_reported_multiple_sources(self):
        report = self.root / "go.json"
        paths = (coverage.GO_TARGETS[0], "desktop/scripts/native/masque/test-peer/main.go")
        item = {"path": paths[0], "lines": {"6": True},
                "branches": {"6:5:true": True, "6:5:false": False}}
        report.write_text(json.dumps({"complete": True, "files": [item]}))
        with self.assertRaisesRegex(ValueError, "missing Go"):
            coverage.add_decision_lines(report, self.lines, self.branches, "Go", paths,
                                        ({"true", "false"}, {"case"}))
        self.assertFalse(self.lines)
        self.assertFalse(self.branches)

    def test_powershell_requires_staged_scripts_and_complete_decisions(self):
        report = self.root / "coverage-powershell/powershell.json"
        report.parent.mkdir()
        _, missing = coverage.collect_reports(self.root)
        self.assertTrue(any("PowerShell" in message for message in missing))
        staging = Path("desktop/windows/Stage-ServicePackage.ps1").read_text()
        staged = {
            "desktop/windows/" + line.split("'")[1] for line in staging.splitlines()
            if line.startswith("Copy-Item ") and line.split("'")[1].endswith((".ps1", ".psm1"))
        }
        self.assertEqual(staged, set(coverage.POWERSHELL_TARGETS))
        files = [
            {"path": path, "lines": {"8": True}, "branches": {
                "8:2:condition:true": True, "8:2:condition:false": False,
                "8:6:foreach:item": True, "8:6:foreach:complete": True,
            }} for path in sorted(staged)
        ]

        def load(entries):
            report.write_text(json.dumps({"files": entries}))
            coverage.add_powershell_lines(report, self.lines, self.branches)

        with self.assertRaisesRegex(ValueError, "missing PowerShell"):
            load(files[:-1])
        with self.assertRaisesRegex(ValueError, "duplicate"):
            load(files + files[:1])
        for invalid in ({"8:2:condition:true": True}, {"8:2:foreach:item": False},
                        {"8:2:case": True}, {"8:2:condition:false": 1}, {}):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                load([*files[:-1], dict(files[-1], branches=invalid)])
        self.assertFalse(self.lines)
        self.assertFalse(self.branches)
        load(files)
        self.assertIn(("powershell", report), coverage.collect_reports(self.root)[0])
        self.assertEqual(len(self.lines), 4)
        self.assertEqual(self.branches, {(path, 8): [(3, 4)] for path in staged})

    def gcov(self, name, source, counts):
        report = self.root / f"{name}.gcov.json.gz"
        item = {
            "line_number": 12, "function_name": "fn", "count": sum(counts),
            "branches": [
                {"count": value, "throw": False, "fallthrough": index == 0}
                for index, value in enumerate(counts)
            ],
        }
        with gzip.open(report, "wt") as stream:
            json.dump({"files": [{"file": source, "lines": [item]}]}, stream)
        return report

    def test_gcov_inline_hits_union_and_ignore_test_sources(self):
        source = "engine-fptn/src/main/cpp/src/censorship_strategy.h"
        reports = [
            self.gcov("first", "/checkout/" + source, [1, 0]),
            self.gcov("second", source, [0, 1]),
            self.gcov("test", "test-" + source, [1, 1]),
        ]
        measured = coverage.add_gcov_lines(reports, self.lines, self.branches, {source})
        self.assertEqual(measured, {source})
        self.assertEqual(self.lines, {(source, 12): [True]})
        self.assertEqual(self.branches, {(source, 12): [(2, 2)]})

    def test_gcov_inconsistent_or_invalid_reports_fail_closed(self):
        source = "desktop/scripts/native/fptn/overlay/fptn_host_api.cpp"
        first = self.gcov("first", source, [0, 1])
        for counts in ([1], [], [-1, 1], [True, 1]):
            with self.subTest(counts=counts), self.assertRaises(ValueError):
                second = self.gcov("second", source, counts)
                coverage.add_gcov_lines([first, second], self.lines, self.branches, {source})
        self.assertFalse(self.lines)

    def test_fptn_requires_all_production_sources_and_branch_reports(self):
        for group, root in coverage.FPTN_ROOTS.items():
            sources = sorted(root.rglob("*.cpp"))
            self.assertEqual(len(sources), 7 if group == "fptn-android" else 2)
            if group == "fptn-desktop":
                self.assertEqual({path.name for path in sources}, {"fptn_host_api.cpp", "fptn_host_runner.cpp"})
            reports = [self.gcov(path.stem, str(path), [0, 1]) for path in sources]
            with self.assertRaisesRegex(ValueError, sources[-1].name):
                coverage.add_native_reports(group, reports[:-1], defaultdict(list), defaultdict(list))
            if group == "fptn-android":
                with self.assertRaisesRegex(ValueError, "censorship_strategy.h"):
                    coverage.add_native_reports(group, reports, defaultdict(list), defaultdict(list))
                for name in coverage.FPTN_INLINE_HEADERS:
                    reports.append(self.gcov(name, str(next(root.rglob(name))), [0, 1]))
            else:
                with self.assertRaisesRegex(ValueError, "ozero_linux_owned_tun_device.h"):
                    coverage.add_native_reports(group, reports, defaultdict(list), defaultdict(list))
                for name in coverage.FPTN_DESKTOP_INLINE_HEADERS:
                    reports.append(self.gcov(name, str(next(root.rglob(name))), [0, 1]))
            coverage.add_native_reports(group, reports, self.lines, self.branches)
            self.gcov(sources[0].stem, str(sources[0]), [])
            with self.assertRaisesRegex(ValueError, "missing gcov branch"):
                coverage.add_native_reports(group, reports, defaultdict(list), defaultdict(list))

    def test_exact_threshold_and_empty_denominators(self):
        lines = {i: [i < 19] for i in range(20)}
        branches = {1: [(19, 20)]}
        self.assertEqual(coverage.check_totals(lines, branches), 0)
        self.assertEqual(coverage.check_totals(lines, {1: [(94999, 100000)]}), 1)
        self.assertEqual(coverage.check_totals(lines, {}), 1)
        lines[0] = [False]
        self.assertEqual(coverage.check_totals(lines, branches), 1)

class AggregateJacocoTest(AggregateFixtures, unittest.TestCase):
    def test_jacoco_owners_only_parse_jacoco_reports_in_mixed_artifacts(self):
        jacoco = self.root / "jacocoTestReport.xml"
        jacoco.write_text('<report><package><class name="pkg/Foo" sourcefilename="Foo.kt"/></package></report>')
        go = self.root / "go.json"
        go.write_text('{"complete": true, "files": [{"path": "main.go", "lines": {"11": true}}]}')
        native = self.root / "native.gcov.json.gz"
        native.write_bytes(gzip.compress(b'{"files": []}'))
        python = self.root / "coverage.xml"
        python.write_text('<coverage><class name="not-a-jacoco-class"/></coverage>')
        source = self.root / "Foo.kt"
        missing = []
        reports = [("android", jacoco), ("python", python), ("go", go), ("native", native), ("fptn", native)]
        self.assertEqual(coverage.jacoco_source_owners(reports, {"pkg/Foo.kt": source}, missing), {"pkg/Foo": source})
        self.assertEqual([], missing)
        jacoco.write_text('{"not": "xml"}')
        with self.assertRaises(ET.ParseError):
            coverage.jacoco_source_owners(reports, {"pkg/Foo.kt": source}, missing)

    def test_jacoco_source_inventory_uses_packages_and_detects_missing_executable_bodies(self):
        src = self.root / "example/src/main/kotlin/moved"
        src.mkdir(parents=True)
        for name, body in {
            "Contract.kt": 'interface Contract { fun load(): Int }',
            "Marker.kt": 'typealias Marker = String\nconst val HELP = "fun load() = 0"',
            "Simple.java": 'interface Simple { int get(); /* int value() { return 1; } */ }',
            "Logic.kt": 'interface Logic { fun value(): Int = 42 }',
            "Real.java": 'class Real { int read() { return 1; } }',
            "New.kt": 'fun compute(value: Int) = value * 2',
        }.items():
            (src / name).write_text("package actual.pkg;\n" + body)
        tests = self.root / "example/src/test/java"
        tests.mkdir(parents=True)
        (tests / "Test.kt").write_text("fun test() = true")
        report = self.root / "report.xml"
        report.write_text(
            '<report><package name="actual/pkg"><sourcefile name="Logic.kt"/>'
            '<sourcefile name="Real.java"><line nr="2" ci="0"/></sourcefile></package></report>'
        )
        missing = []
        sources = coverage.production_sources(self.root, missing)
        self.assertEqual(len(sources), 6)
        self.assertEqual(sources["actual/pkg/Real.java"], src / "Real.java")
        coverage.verify_production_sources(sources, report, missing)
        self.assertEqual(len(missing), 2)
        self.assertIn("Logic.kt", missing[0])
        self.assertIn("New.kt", missing[1])

        duplicate = self.root / "other/src/commonMain/kotlin/New.kt"
        duplicate.parent.mkdir(parents=True)
        duplicate.write_text("package actual.pkg\nfun other() = false")
        coverage.production_sources(self.root, missing)
        self.assertIn("Ambiguous JaCoCo source actual/pkg/New.kt", missing[-1])

    def test_installed_desktop_harness_still_requires_line_evidence(self):
        harness = self.root / "desktop/src/smoke/kotlin/InstalledChecks.kt"
        harness.parent.mkdir(parents=True)
        harness.write_text("package pkg\nfun checkInstalled() = true")
        report = self.root / "report.xml"
        report.write_text("<report/>")
        missing = []
        sources = coverage.production_sources(self.root, missing)
        self.assertEqual(sources["pkg/InstalledChecks.kt"], harness)
        coverage.verify_production_sources(sources, report, missing)
        self.assertIn(f"JaCoCo missing executable production source: {harness}", missing)

    def test_jacoco_recovers_unexecuted_implementation_once_and_filters_bridge(self):
        cli = Path(os.environ.get("JACOCO_CLI", "/tmp/jacococli.jar"))
        if not cli.is_file():
            self.skipTest("JaCoCo CLI unavailable")
        source = self.root / "example/src/main/java/api/Routes.java"
        source.parent.mkdir(parents=True)
        source.write_text(
            "package api;\n"
            "public interface Routes<T> {\n"
            "  T select(boolean fast);\n"
            "  final class DefaultImpls implements Routes<String> {\n"
            "    public String select(boolean fast) { return fast ? \"fast\" : \"slow\"; }\n"
            "  }\n"
            "}\n"
        )
        generated = self.root / "Generated.java"
        generated.write_text("package api; class Generated { int value() { return 2; } }")
        for group in ("android", "desktop"):
            classes = self.root / f"coverage-{group}/example/build/classes/java/main"
            classes.mkdir(parents=True)
            subprocess.run(["javac", "-g", "-d", str(classes), str(source), str(generated)], check=True)
        execution = self.root / "empty.exec"
        execution.touch()
        missing = []
        known = {"api/Routes"}
        sources = coverage.production_sources(self.root, missing)
        recovered = coverage.additional_production_classes(
            self.root, sources, known, cli, execution, self.root, missing,
        )
        self.assertEqual(recovered, {"api/Routes$DefaultImpls"})
        staged = self.root / "staged"
        coverage.stage_production_classes(self.root, known | recovered, {}, staged, missing)
        report = coverage.create_merged_jacoco_report(
            cli, execution, staged, [], self.root / "merged.xml", missing,
        )
        coverage.verify_production_sources(sources, report, missing)
        self.assertFalse(missing)
        self.assertEqual(coverage.jacoco_classes(report), (known | recovered, recovered, set()))
        coverage.add_jacoco_lines(report, self.lines, self.branches)
        self.assertEqual(self.branches[("api/Routes.java", 5)], [(0, 2)])
        methods = ET.parse(report).findall(".//class/method[@name='select']")
        self.assertEqual([m.get("desc") for m in methods], ["(Z)Ljava/lang/String;"])

    def test_jacoco_stages_only_executed_variant_and_rejects_lost_hits(self):
        for group in ("android", "desktop"):
            file = self.root / f"coverage-{group}/build/classes/kotlin/main/pkg/Foo.class"
            file.parent.mkdir(parents=True)
            file.write_bytes(group.encode() if group == "android" else b"123456789")
        self.assertEqual(coverage.jacoco_id(file), "46a5a9388a5beffe")
        output = self.root / "staged"
        missing = []
        for ids in (set(), {"46a5a9388a5beffe"}):
            coverage.stage_production_classes(self.root, {"pkg/Foo"}, {"pkg/Foo": ids}, output, missing)
            self.assertFalse(missing)
        self.assertEqual((output / "pkg/Foo.class").read_bytes(), file.read_bytes())
        for ids in ({"bad"}, {"bad", "46a5a9388a5beffe"}):
            missing = []
            coverage.stage_production_classes(self.root, {"pkg/Foo"}, {"pkg/Foo": ids}, output, missing)
            self.assertIn("incompatible", missing[0])
            self.assertIn("pkg/Foo", missing[0])

    def test_shared_ui_platforms_keep_distinct_bytecode_and_reject_unknown_ids(self):
        ids = {}
        for platform in ("android", "desktop"):
            path = self.root / f"coverage-{platform}/module/build/classes/kotlin/main/pkg/Foo.class"
            path.parent.mkdir(parents=True)
            path.write_bytes(platform.encode())
            ids[platform] = coverage.jacoco_id(path)
        for platform, key in (("android", "android"), ("desktop", "desktop")):
            missing = []
            destination = self.root / platform
            coverage.stage_shared_ui(self.root, {"pkg/Foo"}, {"pkg/Foo": {ids[key]}},
                                     platform, destination, missing)
            self.assertFalse(missing)
            self.assertEqual((destination / "pkg/Foo.class").read_bytes(), key.encode())
            coverage.stage_shared_ui(self.root, {"pkg/Foo"}, {"pkg/Foo": {"unknown"}},
                                     platform, destination, missing)
            self.assertIn("incompatible", missing[0])

    def test_shared_ui_reports_are_partitioned_and_counted_per_platform(self):
        report = self.root / "report.xml"
        report.write_text('<report><package name="pkg"><class name="pkg/Foo" sourcefilename="Foo.kt"/>'
                          '<class name="pkg/Bar" sourcefilename="Bar.kt"/>'
                          '<sourcefile name="Foo.kt"><line nr="1" ci="1" cb="1" mb="1"/></sourcefile>'
                          '<sourcefile name="Bar.kt"><line nr="1" ci="1" cb="0" mb="0"/></sourcefile>'
                          '</package></report>')
        sources = {"pkg/Foo.kt": Path("shared-ui/Foo.kt"), "pkg/Bar.kt": Path("app/Bar.kt")}
        lines, branches = defaultdict(list), defaultdict(list)
        for platform in ("android", "desktop"):
            filtered = coverage.filter_jacoco_sources(report, sources, True, self.root / f"{platform}.xml")
            coverage.add_jacoco_lines(filtered, lines, branches, namespace=platform)
        self.assertEqual(set(lines), {("android/pkg/Foo.kt", 1), ("desktop/pkg/Foo.kt", 1)})
        self.assertEqual(sum(total for values in branches.values() for _, total in values), 4)

    def test_inlined_compose_classes_and_source_lines_follow_their_owner(self):
        reports = []
        sources = {"pkg/Screen.kt": Path("shared-ui/src/commonMain/kotlin/Screen.kt")}
        name = "pkg/ScreenKt$body$$inlined$items$default$2"
        for platform, line in (("android", 176), ("desktop", 150)):
            report = self.root / f"{platform}-original.xml"
            report.write_text(f'<report><package name="pkg"><class name="{name}" sourcefilename="LazyDsl.kt">'
                              f'<method name="invoke" desc="()V" line="{line}">'
                              '<counter type="LINE" covered="1" missed="0"/></method>'
                              '<counter type="LINE" covered="1" missed="0"/></class>'
                              f'<sourcefile name="LazyDsl.kt"><line nr="{line}" ci="1" cb="1" mb="0"/>'
                              '</sourcefile></package></report>')
            reports.append(report)
            self.assertEqual(coverage.shared_ui_classes([report], sources), {name})
            shared = coverage.filter_jacoco_sources(report, sources, True, self.root / f"{platform}-shared.xml")
            base = coverage.filter_jacoco_sources(report, sources, False, self.root / f"{platform}-base.xml")
            self.assertIn("LazyDsl.kt", shared.read_text())
            self.assertNotIn("LazyDsl.kt", base.read_text())
            missing = []
            coverage.verify_jacoco_reports([report], shared, missing)
            self.assertFalse(missing)
        missing = []
        coverage.verify_jacoco_reports([reports[0]], reports[1], missing)
        self.assertTrue(any("inconsistent" in issue for issue in missing))

        # SourceFile names of inlined classes are library names; an owner
        # recorded in a JaCoCo report takes precedence over that filename.
        owner = Path("shared-ui/src/commonMain/kotlin/DifferentName.kt")
        self.assertEqual(coverage.class_source(name, "LazyDsl.kt", {}, {"pkg/ScreenKt": owner}), owner)

    def test_counterless_mixed_inline_placeholder_preserves_each_owning_class(self):
        # JaCoCo emits this shape for Kotlin's inlined compareBy/thenBy.
        report = self.root / "counterless-inline.xml"
        classes = [("pkg/ScreenKt$$inlined$compareBy", 2), ("pkg/OtherKt$$inlined$thenBy", 3)]
        inner = "".join(
            f'<class name="{name}" sourcefilename="Comparisons.kt"><method name="compare" desc="()V">'
            f'<counter type="BRANCH" covered="1" missed="{missed}"/></method></class>'
            for name, missed in classes
        )
        report.write_text(f'<report><package name="pkg">{inner}'
                          '<sourcefile name="Comparisons.kt"/></package></report>')
        sources = {"pkg/Screen.kt": Path("shared-ui/Screen.kt"), "pkg/Other.kt": Path("desktop/Other.kt")}
        for shared, (name, missed) in zip((True, False), classes):
            output = coverage.filter_jacoco_sources(report, sources, shared, self.root / f"{shared}.xml")
            package = ET.parse(output).getroot().find("package")
            self.assertEqual([cls.get("name") for cls in package.findall("class")], [name])
            self.assertEqual(package.find("class/method/counter").attrib,
                             {"type": "BRANCH", "covered": "1", "missed": str(missed)})
            self.assertEqual(package.findall("sourcefile"), [])

    def test_mixed_inline_source_owners_fail_closed(self):
        report = self.root / "mixed.xml"
        report.write_text('<report><package name="pkg">'
                          '<class name="pkg/ScreenKt$$inlined$x" sourcefilename="LazyDsl.kt"/>'
                          '<class name="pkg/OtherKt$$inlined$x" sourcefilename="LazyDsl.kt"/>'
                          '<sourcefile name="LazyDsl.kt"><line nr="1" ci="1" cb="0" mb="0"/>'
                          '</sourcefile></package></report>')
        sources = {"pkg/Screen.kt": Path("shared-ui/Screen.kt"), "pkg/Other.kt": Path("desktop/Other.kt")}
        with self.assertRaisesRegex(ValueError, "mixed platform ownership"):
            coverage.filter_jacoco_sources(report, sources, True, self.root / "filtered.xml")

    def test_shared_routing_ui_uses_platform_reports_and_retains_all_branches(self):
        report = self.root / "routing.xml"
        report.write_text('<report><package name="pkg"><class name="pkg/Route" sourcefilename="Route.kt"/>'
                          '<sourcefile name="Route.kt"><line nr="4" ci="1" cb="1" mb="2"/></sourcefile>'
                          '</package></report>')
        sources = {"pkg/Route.kt": Path("shared-routing-ui/src/commonMain/kotlin/Route.kt")}
        self.assertEqual(coverage.shared_ui_classes([report], sources), {"pkg/Route"})
        lines, branches = defaultdict(list), defaultdict(list)
        for platform in ("android", "desktop"):
            filtered = coverage.filter_jacoco_sources(report, sources, True, self.root / f"{platform}.xml")
            coverage.add_jacoco_lines(filtered, lines, branches, namespace=platform)
        self.assertEqual(set(lines), {("android/pkg/Route.kt", 4), ("desktop/pkg/Route.kt", 4)})
        self.assertEqual(sum(total for values in branches.values() for _, total in values), 6)
        empty = self.root / "empty.xml"
        empty.write_text("<report/>")
        missing = []
        coverage.verify_jacoco_reports([report], empty, missing)
        self.assertTrue(any("inconsistent" in issue for issue in missing))

    def test_shared_routing_requires_executable_sources_from_both_platforms(self):
        source = self.root / "shared-routing-ui/src/commonMain/kotlin/Route.kt"
        source.parent.mkdir(parents=True)
        source.write_text("package pkg\nfun route() = 1\n")
        report = self.root / "routing.xml"
        report.write_text('<report><package name="pkg"><sourcefile name="Route.kt">'
                          '<line nr="2" ci="1" cb="0" mb="0"/></sourcefile></package></report>')
        missing = []
        sources = {"pkg/Route.kt": source}
        coverage.verify_shared_routing_sources([("android", report)], sources, missing)
        self.assertEqual(len(missing), 1)
        self.assertIn("desktop", missing[0])
        missing.clear()
        coverage.verify_shared_routing_sources([("android", report), ("desktop", report)], sources, missing)
        self.assertFalse(missing)

    @patch.object(coverage, "create_merged_jacoco_report")
    def test_shared_routing_variants_still_compare_methods_within_each_platform(self, create_report):
        relative = Path("pkg/Route.class")
        paths = []
        for platform, module in (("android", "first"), ("desktop", "only"), ("android", "second")):
            path = self.root / f"coverage-{platform}/{module}" / relative
            path.parent.mkdir(parents=True)
            path.write_bytes(module.encode())
            paths.append(path)

        def report(_cli, _execution, _directory, _sources, destination, _missing):
            index = int(destination.stem.rsplit("-", 1)[1])
            method = ("first", "desktop", "second")[index]
            destination.write_text('<report><package name="pkg"><class name="pkg/Route" sourcefilename="Route.kt">'
                                   f'<method name="{method}" desc="()V" line="4">'
                                   '<counter type="LINE" covered="0" missed="1"/></method>'
                                   '</class></package></report>')
            return destination

        create_report.side_effect = report
        sources = {"pkg/Route.kt": Path("shared-routing-ui/src/commonMain/kotlin/Route.kt")}
        missing = []
        coverage.verify_variant_methods({relative: paths[:2]}, sources, Path("cli"), Path("exec"), self.root, missing)
        self.assertFalse(missing)
        coverage.verify_variant_methods({relative: paths}, sources, Path("cli"), Path("exec"), self.root, missing)
        self.assertTrue(any("inconsistent production methods" in issue for issue in missing))
        sources = {"pkg/Route.kt": Path("shared-ui/src/commonMain/kotlin/Route.kt")}
        missing.clear()
        coverage.verify_variant_methods({relative: paths[:2]}, sources, Path("cli"), Path("exec"), self.root, missing)
        self.assertFalse(missing)
        coverage.verify_variant_methods({relative: paths}, sources, Path("cli"), Path("exec"), self.root, missing)
        self.assertTrue(any("inconsistent production methods" in issue for issue in missing))

    @patch.object(coverage, "run_cli")
    def test_jacoco_checks_raw_production_hits_per_platform(self, cli):
        cli.side_effect = [
            "1111111111111111  1 of 10 pkg/Foo\n2222222222222222 0 of 10 pkg/Foo",
            "3333333333333333  2 of  5 pkg/Test",
            "4444444444444444  2 of  5 pkg/Foo",
        ]
        inputs = [(label, Path(label), {"pkg/Foo"}) for label in ("Linux", "Windows", "Android")]
        missing = []
        hits = coverage.production_hits(Path("cli"), inputs, missing)
        self.assertEqual(hits, {"pkg/Foo": {"1111111111111111", "4444444444444444"}})
        self.assertEqual(missing, ["JaCoCo Windows: no production hits"])

    def test_jacoco_javac_unit_test_cannot_supply_a_missing_production_class(self):
        base = self.root / "coverage-gfvpn/module/build/intermediates/javac"
        for variant in ("debug", "debugUnitTest"):
            (base / variant / "compile/classes").mkdir(parents=True)
        (base / "debugUnitTest/compile/classes/Entry.class").write_bytes(b"test")
        missing = []
        coverage.stage_production_classes(self.root, {"Entry"}, {}, self.root / "out", missing)
        self.assertIn("Production class file missing", missing[0])
        self.assertFalse((self.root / "out/Entry.class").exists())

    @patch.object(coverage, "exec_class_ids")
    def test_jacoco_verifies_shadow_origin_and_keeps_unexecuted_original(self, inspect):
        for name in ("hev/htproxy/TProxyService", "hev/TProxyService"):
            with self.subTest(name=name):
                self.check_shadow_origin(name, inspect)

    def check_shadow_origin(self, name, inspect):
        _, shadow_id, suffix, directory = coverage.GFVPN_SHADOWS[name]
        test = "ru/ozero/enginegfvpn/GfVpnTunNativeBoundaryTest"
        shadow = f"{test}${suffix}"
        test_dir = self.root / ("coverage-gfvpn/engine-gfvpn/build/intermediates/javac/"
                                "debugUnitTest/compileDebugUnitTestJavaWithJavac/classes")

        def fixture(base, cls):
            path = base / (cls + ".class")
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(cls.encode())
            return coverage.jacoco_id(path)

        original = fixture(self.root / directory, name)
        other = "pkg/Other"
        records = {test: {fixture(test_dir, test)}, shadow: {fixture(test_dir, shadow)},
                   name: {shadow_id}, other: {fixture(self.root / directory, other)}}
        with patch.dict(coverage.GFVPN_SHADOWS, {name: (original, shadow_id, suffix, directory)}):
            for case in ("shadow", "both", "foreign", "unknown", "wrong_test", "wrong_shadow",
                         "wrong_original", "no_real_hits"):
                with self.subTest(case=case):
                    ids = {key: value.copy() for key, value in records.items()}
                    if case == "both":
                        ids[name].add(original)
                    if case == "unknown":
                        ids[name].add("0000000000000001")
                    if case == "wrong_test":
                        ids.pop(test)
                    if case == "wrong_shadow":
                        ids[shadow] = {"0000000000000002"}
                    if case == "no_real_hits":
                        ids.pop(other)
                    if case == "wrong_original":
                        (self.root / directory / (name + ".class")).write_bytes(b"rebuilt")
                    else:
                        fixture(self.root / directory, name)
                    inspect.return_value = ids
                    label = "Android" if case == "foreign" else "GFVPN"
                    missing, raw = [], {}
                    hits = coverage.production_hits(
                        Path("cli"), [(label, Path("input"), {name, other})], missing,
                        root=self.root, raw=raw, measured={name, other},
                    )
                    self.assertIn(shadow_id, raw[name])
                    out = self.root / case
                    incompatible = coverage.stage_production_classes(self.root, {name}, hits, out, missing)
                    self.check_shadow_result(case, name, original, hits, out, incompatible, missing)

    def check_shadow_result(self, case, name, original, hits, out, incompatible, missing):
        if case in ("shadow", "both", "no_real_hits"):
            self.assertEqual(hits.get(name, set()), {original} if case == "both" else set())
            self.assertEqual(coverage.jacoco_id(out / (name + ".class")), original)
            self.assertFalse(incompatible)
            self.assertEqual(missing, ["JaCoCo GFVPN: no production hits"]
                             if case == "no_real_hits" else [])
        else:
            self.assertEqual(incompatible, {name})
            self.assertIn("incompatible", missing[0])

    def test_jacoco_rejects_missing_lines_and_lost_branches_with_same_class_names(self):
        source = self.root / "source.xml"
        merged = self.root / "merged.xml"
        xml = """<report><package name="pkg"><class name="pkg/Foo">
            <counter type="LINE" missed="0" covered="1"/></class>
            <sourcefile name="Foo.kt"><line nr="2" ci="3" cb="1" mb="1"/></sourcefile>
            </package></report>"""
        source.write_text(xml)
        for before, after in [('nr="2"', 'nr="3"'), ('cb="1"', 'cb="0"'), ('covered="1"', 'covered="0"')]:
            merged.write_text(xml.replace(before, after))
            missing = []
            coverage.verify_jacoco_reports([source], merged, missing)
            self.assertTrue(missing)
        merged.write_text(xml.replace('cb="1" mb="1"', 'cb="2" mb="0"'))
        missing = []
        coverage.verify_jacoco_reports([source], merged, missing)
        self.assertFalse(missing)

    def test_jacoco_class_without_line_or_branch_denominator_does_not_require_ids(self):
        report = self.root / "source.xml"
        report.write_text("""<report><package name="pkg">
            <class name="A"><counter type="LINE" missed="0" covered="1"/></class>
            <class name="B"><counter type="BRANCH" missed="1" covered="0"/></class>
            <class name="C"><counter type="INSTRUCTION" missed="0" covered="1"/></class>
            </package></report>""")
        self.assertEqual(coverage.jacoco_classes(report), ({"A", "B", "C"}, {"A", "B"}, {"A"}))

    def test_jacoco_hilt_transformed_class_is_staged_by_id(self):
        module = self.root / "coverage-android/app/build"
        transformed = module / "intermediates/classes/debug/transformDebugClassesWithAsm/dirs"
        for root, content in ((transformed, b"hilt"), (module / "tmp/kotlin-classes/debug", b"raw")):
            root.mkdir(parents=True)
            (root / "Entry.class").write_bytes(content)
        missing = []
        hits = {"Entry": {coverage.jacoco_id(transformed / "Entry.class")}}
        coverage.stage_production_classes(self.root, {"Entry"}, hits, self.root / "out", missing)
        self.assertFalse(missing)
        self.assertEqual((self.root / "out/Entry.class").read_bytes(), b"hilt")

    def test_jacoco_unions_only_identical_method_and_probe_order(self):
        cli = Path(os.environ.get("JACOCO_CLI", "/tmp/jacococli.jar"))
        if not cli.is_file():
            self.skipTest("JaCoCo CLI unavailable")
        fixture = Path(__file__).with_name("JacocoVariantFixture.java")
        subprocess.run(["java", "-cp", str(cli), str(fixture), str(self.root)], check=True)
        variants = {
            name: (self.root / f"{name}.android", self.root / f"{name}.desktop")
            for name in ("Equivalent", "Reordered", "Changed", "NonFinal")
        }
        variants.update({
            f"ru/ozero/singboxconfig/{name}": (self.root / f"{name}.android", self.root / f"{name}.desktop")
            for name in ("Named", "UnknownSuffix", "WrongModule", "PlainName", "PlainNameNoDefault",
                         "PlainCall", "PlainCallNoDefault", "DifferentCall", "WrongOwner")
        })
        for namespace, name in (("singboxfmt", "NamedFmt"), ("enginescore", "NamedCore"),
                                ("singboxsubscription/parser", "NamedSubscription")):
            variants[f"ru/ozero/{namespace}/{name}"] = (self.root / f"{name}.android", self.root / f"{name}.desktop")
        execution = self.root / "variants.exec"
        missing = []
        merged = coverage.merge_jacoco_variants(cli, execution, variants, missing)
        self.assertFalse(missing)
        self.assertEqual(merged, {"Equivalent", "ru/ozero/singboxconfig/Named",
                                  "ru/ozero/singboxfmt/NamedFmt", "ru/ozero/enginescore/NamedCore",
                                  "ru/ozero/singboxsubscription/parser/NamedSubscription"})
        info = coverage.run_cli(cli, "execinfo", str(execution))
        self.assertRegex(info, r"2 of\s+2\s+Equivalent")
        self.assertNotRegex(info, r"2 of\s+2\s+(Changed|Reordered|NonFinal)")

    def test_jacoco_method_metrics_match_only_known_module_names(self):
        def metric(owner, name):
            cls = ET.fromstring(f'<class name="{owner}"><method name="{name}" desc="()V" line="4">'
                                '<counter type="LINE" covered="1" missed="0"/></method></class>')
            return list(coverage.method_metrics(cls))

        for owner, suffix in (("ru/ozero/enginescore/A", "engines_core_debug"),
                              ("ru/ozero/singboxconfig/A", "singbox_config_debug"),
                              ("ru/ozero/singboxfmt/A", "singbox_fmt_debug"),
                              ("ru/ozero/singboxsubscription/parser/A", "singbox_subscription_debug")):
            for ending in ("", "$default"):
                self.assertEqual(metric(owner, f"call${suffix}{ending}"),
                                 metric(owner, f"call$Ozero_Desktop{ending}"))
            self.assertNotEqual(metric(owner, "call$unknown_debug$default"),
                                metric(owner, "call$Ozero_Desktop$default"))
            self.assertNotEqual(metric(owner, "call$other_module_debug$default"),
                                metric(owner, "call$Ozero_Desktop$default"))
            for ending in ("", "$default"):
                self.assertNotEqual(metric(owner, f"call{ending}"),
                                    metric(owner, f"call$Ozero_Desktop{ending}"))
        self.assertNotEqual(metric("unrelated/A", "call$engines_core_debug"),
                            metric("unrelated/A", "call$Ozero_Desktop"))

class AggregateArtifactsTest(AggregateFixtures, unittest.TestCase):
    def test_artifacts_require_matching_run_and_sha_including_original_desktop_inputs(self):
        missing = []
        self.assertIsNone(coverage.verify_origins(self.root, missing))
        self.assertTrue(any("coverage-python" in issue for issue in missing))
        self.assertTrue(any("linux-origin" in issue for issue in missing))
        sha = "1" * 40
        origin = f"429 {sha}"
        markers = list(coverage.origin_paths(self.root))
        self.assertEqual(len(markers), 10 + len(coverage.WINDOWS_SHARDS))
        for marker in markers:
            marker.parent.mkdir(parents=True, exist_ok=True)
            marker.write_bytes((origin + "\r\n").encode())
        missing = []
        self.assertEqual(coverage.verify_origins(self.root, missing), ("429", sha))
        self.assertFalse(missing)
        for marker in markers:
            with self.subTest(path=marker):
                for invalid in ("", "429 unknown", "429 " + "2" * 40, "430 " + sha, origin + "\n" + origin):
                    marker.write_text(invalid)
                    missing = []
                    self.assertIsNone(coverage.verify_origins(self.root, missing))
                    self.assertTrue(missing)
                marker.write_text(origin)
        for expected in [("430", sha), ("429", "2" * 40)]:
            missing = []
            self.assertIsNone(coverage.verify_origins(self.root, missing, expected))
            self.assertTrue(any("expected" in issue for issue in missing))

    def test_execution_inventory_rejects_missing_empty_or_unplanned_inputs(self):
        for artifact, paths in coverage.execution_inventory().items():
            for path in paths:
                target = self.root / artifact / path
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(b"exec")
        missing = []
        coverage.verify_execution_inventory(self.root, missing)
        self.assertFalse(missing)
        (self.root / "coverage-android/app/build/jacoco/testDebugUnitTest.exec").unlink()
        (self.root / "coverage-desktop/shared-routing-ui/build/jacoco/jvmTest.exec").write_bytes(b"")
        (self.root / "coverage-desktop/old.exec").write_bytes(b"stale")
        coverage.verify_execution_inventory(self.root, missing)
        for target in ("app/build/jacoco", "shared-routing-ui", "old.exec"):
            self.assertTrue(any(target in issue for issue in missing), missing)

    def test_genuine_installed_workloads_are_required_not_unplanned_or_optional(self):
        scenarios = set(coverage.INSTALLED_LINUX_SCENARIOS)
        installed = {
            f"desktop/build/jacoco/installed-linux/{name}.exec" for name in scenarios
        }
        for artifact, paths in coverage.execution_inventory().items():
            if artifact == "coverage-desktop":
                paths = paths | installed
            for path in paths:
                target = self.root / artifact / path
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(b"fixture")
        missing = []
        coverage.verify_execution_inventory(self.root, missing)
        self.assertFalse(missing)
        directory = self.root / "coverage-desktop/desktop/build/jacoco/installed-linux"
        (directory / "fptn.exec").unlink()
        (directory / "ipv6-block.exec").write_bytes(b"")
        (directory / "unplanned.exec").write_bytes(b"fixture")
        missing = []
        coverage.verify_execution_inventory(self.root, missing)
        self.assertEqual(
            {
                "JaCoCo missing or empty execution data: coverage-desktop/desktop/build/jacoco/installed-linux/fptn.exec",
                "JaCoCo missing or empty execution data: coverage-desktop/desktop/build/jacoco/installed-linux/ipv6-block.exec",
                "JaCoCo unexpected execution data: coverage-desktop/desktop/build/jacoco/installed-linux/unplanned.exec",
            },
            set(missing),
        )

    def test_installed_inventory_matches_the_verified_producer_scenarios(self):
        tree = ast.parse(Path("desktop/tests/installed_linux_coverage.py").read_text())
        mapping, = [
            node.value for node in tree.body
            if isinstance(node, ast.Assign) and any(
                isinstance(target, ast.Name) and target.id == "SCENARIOS" for target in node.targets
            )
        ]
        self.assertIsInstance(mapping, ast.Dict)
        self.assertIn("policy-direct-nft", coverage.INSTALLED_LINUX_SCENARIOS)
        self.assertEqual(set(coverage.INSTALLED_LINUX_SCENARIOS), {ast.literal_eval(key) for key in mapping.keys})

    def test_installed_verification_receipt_requires_same_run_complete_exact_execution_bytes(self):
        directory = self.root / "coverage-desktop" / coverage.INSTALLED_EXEC_DIR
        directory.mkdir(parents=True)
        origin = ("429", "a" * 40)
        recorded = {"run_id": origin[0], "workflow_sha": origin[1], "checkout_sha": origin[1],
                    "package_sha256": "c" * 64}
        data = {name: ("fixture-" + name).encode() for name in coverage.INSTALLED_LINUX_SCENARIOS}
        completed = {name: hashlib.sha256(contents).hexdigest() for name, contents in data.items()}

        def restore():
            (directory / "origin.json").write_text(json.dumps(recorded))
            (directory / "completed.json").write_text(json.dumps(completed))
            for name, contents in data.items():
                (directory / (name + ".exec")).write_bytes(contents)

        restore()
        missing = []
        coverage.verify_installed_execution_receipt(self.root, origin, missing)
        self.assertFalse(missing)
        for variant in ("foreign-run", "foreign-checkout", "diagnostic-only", "missing-scenario",
                        "unplanned-scenario", "tampered-exec", "empty-exec", "invalid-digest"):
            with self.subTest(variant=variant):
                restore()
                if variant == "foreign-run":
                    (directory / "origin.json").write_text(json.dumps({**recorded, "run_id": "430"}))
                elif variant == "foreign-checkout":
                    (directory / "origin.json").write_text(json.dumps({**recorded, "checkout_sha": "b" * 40}))
                elif variant == "diagnostic-only":
                    (directory / "completed.json").unlink()
                elif variant == "missing-scenario":
                    (directory / "completed.json").write_text(json.dumps({
                        key: digest for key, digest in completed.items() if key != "fptn"
                    }))
                elif variant == "unplanned-scenario":
                    (directory / "completed.json").write_text(json.dumps({**completed, "other": "0" * 64}))
                elif variant == "tampered-exec":
                    (directory / "fptn.exec").write_bytes(b"changed")
                elif variant == "empty-exec":
                    (directory / "fptn.exec").write_bytes(b"")
                else:
                    (directory / "completed.json").write_text(json.dumps({**completed, "fptn": False}))
                missing = []
                coverage.verify_installed_execution_receipt(self.root, origin, missing)
                self.assertEqual(len(missing), 1)
                self.assertIn("JaCoCo installed Linux:", missing[0])
        restore()
        missing = []
        coverage.verify_installed_execution_receipt(self.root, None, missing)
        self.assertIn("JaCoCo installed Linux: no verified repository coverage origin", missing)

    def test_same_run_desktop_serializer_test_fixture_is_not_android_production_hit(self):
        fixture = "ru/ozero/corebackup/AppBackupSerializer"
        desktop_name = "ru/ozero/desktop/Example"
        desktop = self.root / "coverage-desktop"
        test_class = desktop / "desktop/build/classes/kotlin/test" / (fixture + ".class")
        test_class.parent.mkdir(parents=True)
        test_class.write_bytes(b"synthetic serializer test variant")
        fixture_id = coverage.jacoco_id(test_class)
        linux = desktop / "desktop/build/jacoco"
        linux.mkdir(parents=True)
        origin = "429 " + "a" * 40
        (desktop / "coverage-origin.txt").write_text(origin)
        (linux / "linux-origin.txt").write_text(origin)
        (linux / "linux-completed.txt").write_text("linux")
        measured = {fixture, desktop_name}
        raw = defaultdict(set)
        execution = linux / "test.exec"
        missing = []
        with patch.object(coverage, "exec_class_ids", return_value={
            fixture: {fixture_id},
            desktop_name: {"desktop-production-id"},
        }):
            hits = coverage.production_hits(
                Path("unused"), [("desktop/build/jacoco/test.exec", execution, {desktop_name})],
                missing, root=self.root, raw=raw, measured=measured,
            )
        self.assertFalse(missing)
        self.assertEqual(hits, {desktop_name: {"desktop-production-id"}})
        self.assertEqual(raw[fixture], {fixture_id})

    def test_desktop_serializer_fixture_exclusion_requires_exact_unit_test_provenance(self):
        fixture = "ru/ozero/corebackup/BackupSettingsSerializer"
        desktop_name = "ru/ozero/desktop/Example"
        desktop = self.root / "coverage-desktop"
        test_class = desktop / "desktop/build/classes/kotlin/test" / (fixture + ".class")
        test_class.parent.mkdir(parents=True)
        test_class.write_bytes(b"synthetic serializer test variant")
        fixture_id = coverage.jacoco_id(test_class)
        linux = desktop / "desktop/build/jacoco"
        linux.mkdir(parents=True)
        origin = "429 " + "a" * 40
        (desktop / "coverage-origin.txt").write_text(origin)
        (linux / "linux-origin.txt").write_text(origin)
        (linux / "linux-completed.txt").write_text("linux")
        measured = {fixture, desktop_name}
        unit = "desktop/build/jacoco/test.exec"

        def hit(label, identity=fixture_id, names=None):
            missing = []
            with patch.object(coverage, "exec_class_ids", return_value={
                fixture: {identity},
                desktop_name: {"desktop-production-id"},
            }):
                hits = coverage.production_hits(
                    Path("unused"), [(label, linux / "test.exec", names or {desktop_name})],
                    missing, root=self.root, measured=measured,
                )
            self.assertFalse(missing)
            return hits.get(fixture)

        # Only the known, exact fixture ID in a desktop unit-test execution is excluded.
        self.assertIsNone(hit(unit))
        self.assertIsNone(hit(f"desktop/build/jacoco/windows/{next(iter(coverage.WINDOWS_SHARDS))}/test.exec"))
        for label in ("Android", "GFVPN", "desktop/build/jacoco/installed-linux/fptn.exec",
                      "shared-routing-ui/build/jacoco/jvmTest.exec", "desktop/build/jacoco/windows/unknown/test.exec"):
            self.assertEqual(hit(label), {fixture_id})
        self.assertEqual(hit(unit, "different-id"), {"different-id"})
        self.assertEqual(hit(unit, names=measured), {fixture_id})

        # A same-named compiled production class or unverified fixture never authorizes exclusion.
        main = desktop / "desktop/build/classes/kotlin/main" / (fixture + ".class")
        main.parent.mkdir(parents=True)
        main.write_bytes(b"desktop production class")
        self.assertEqual(hit(unit), {fixture_id})
        main.unlink()
        (linux / "linux-origin.txt").write_text("430 " + "a" * 40)
        self.assertEqual(hit(unit), {fixture_id})
        (linux / "linux-origin.txt").write_text(origin)
        (linux / "linux-completed.txt").unlink()
        self.assertEqual(hit(unit), {fixture_id})
        (linux / "linux-completed.txt").write_text("linux")
        test_class.unlink()
        self.assertEqual(hit(unit), {fixture_id})

    def test_linux_package_carries_only_the_known_serializer_fixture_evidence(self):
        workflow = Path(".github/workflows/desktop.yml").read_text()
        cells = re.findall(r"for serializer in (.+); do", workflow)
        self.assertEqual(len(cells), 1)
        self.assertEqual(
            set(cells[0].split()),
            {name.rsplit("/", 1)[1] for name in coverage.DESKTOP_SERIALIZER_TEST_FIXTURES},
        )
        self.assertIn('path="desktop/build/classes/kotlin/test/ru/ozero/corebackup/$serializer.class"', workflow)
        self.assertNotIn("desktop/build/classes/kotlin/test;", workflow)

    def test_method_on_already_covered_line_cannot_disappear_or_change_signature(self):
        source, merged = self.root / "source.xml", self.root / "merged.xml"
        template = """<report><package name="p"><class name="ru/ozero/singboxconfig/C">
          <method name="first" desc="()V" line="4"><counter type="LINE" covered="1" missed="0"/></method>
          {method}<counter type="LINE" covered="1" missed="0"/></class>
          <sourcefile name="C.kt"><line nr="4" ci="2" cb="0" mb="0"/></sourcefile></package></report>"""
        method = ('<method name="second$Ozero_Desktop" desc="(I)V" line="4">'
                  '<counter type="LINE" covered="0" missed="1"/></method>')
        source.write_text(template.format(method=method))
        for replacement in ("", method.replace("(I)V", "(J)V"), method.replace('line="4"', 'line="7"'),
                            method.replace("second", "third"), method.replace("second", "first").replace("(I)V", "()V")):
            merged.write_text(template.format(method=replacement))
            missing = []
            coverage.verify_jacoco_reports([source], merged, missing)
            self.assertTrue(missing, replacement)
        merged.write_text(template.format(method=method.replace("$Ozero_Desktop", "$singbox_config_debug")))
        missing = []
        coverage.verify_jacoco_reports([source], merged, missing)
        self.assertFalse(missing)

    def test_unreported_shared_variant_with_an_extra_unexecuted_method_fails_closed(self):
        cli = Path(os.environ.get("JACOCO_CLI", "/tmp/jacococli.jar"))
        if not cli.is_file():
            self.skipTest("JaCoCo CLI unavailable")
        source = self.root / "example/src/main/java/api/Shared.java"
        source.parent.mkdir(parents=True)
        for group, method in (("android", ""), ("desktop", "int absent() { return 7; }")):
            source.write_text("package api; class Shared { int first() { return 4; } " + method + " }")
            dest = self.root / f"coverage-{group}/example/build/classes/java/main"
            dest.mkdir(parents=True)
            subprocess.run(["javac", "-g", "-d", str(dest), str(source)], check=True)
        execution = self.root / "empty.exec"
        execution.touch()
        missing = []
        sources = coverage.production_sources(self.root, missing)
        coverage.additional_production_classes(self.root, sources, set(), cli, execution, self.root, missing)
        self.assertTrue(any("absent" in issue and "api/Shared" in issue for issue in missing), missing)

    def test_workflow_preserves_origin_locations_for_aggregate_and_desktop_inputs(self):
        desktop = Path(".github/workflows/desktop.yml").read_text()
        native = Path(".github/workflows/coverage-only.yml").read_text()
        self.assertIn("uses: ./.github/workflows/ci.yml", desktop)
        self.assertIn("uses: ./.github/workflows/coverage-only.yml", desktop)
        self.assertIn("name: coverage-python", desktop)
        self.assertIn("name: coverage-desktop", desktop)
        self.assertIn("desktop/build/jacoco/linux-origin.txt", desktop)
        linux_check = 'if [[ "$(tar -xOf "$archive" desktop/build/jacoco/linux-origin.txt)" != "$GITHUB_RUN_ID $GITHUB_SHA" ]]; then'
        self.assertIn(linux_check, desktop)
        self.assertLess(desktop.index(linux_check), desktop.index('tar -xf "$archive"'))
        self.assertIn('(linux / "linux-origin.txt").read_text().strip() != "${{ github.run_id }} ${{ github.sha }}"', desktop)
        self.assertIn('(linux / "linux-completed.txt").read_text().strip() != "linux"', desktop)
        windows_check = 'if not origin.is_file() or origin.read_text().strip() != "${{ github.run_id }} ${{ github.sha }}":'
        self.assertIn(windows_check, desktop)
        self.assertLess(desktop.index(windows_check), desktop.index('for name in ("test.exec", "coverage-origin.txt"):'))
        self.assertIn('if not completed.is_file() or completed.read_text().strip() != shard:', desktop)
        self.assertIn('(target / "completed.txt").write_bytes(completed.read_bytes())', desktop)
        self.assertIn('target = Path("desktop/build/jacoco/windows") / shard', desktop)
        for artifact in ("coverage-native", "coverage-fptn-${{ matrix.platform }}", "coverage-go", "coverage-powershell"):
            self.assertIn("name: " + artifact, native)
        self.assertIn("--android-shards", desktop)
        self.assertNotIn("unittest discover -s desktop/tests", native)
