import gzip
import json
import tempfile
import unittest
import xml.etree.ElementTree as ET
from collections import defaultdict
from pathlib import Path

from scripts.coverage import aggregate_coverage as coverage


class AggregateTest(unittest.TestCase):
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
        self.add_source(module, [3, 4, 7], [(3, 4), (3, 7)])
        for path in coverage.PYTHON_MODULES[1:]:
            self.add_source(path, [2], [])
            generated.append(inverse[path, 2])
        self.add_source(coverage.HELPER, generated, [(start, start + 4), (start, start + 1)])

    def aggregate(self):
        report = self.root / "coverage.xml"
        ET.ElementTree(self.xml).write(report)
        payload = {"meta": {"branch_coverage": True}, "files": self.files}
        report.with_suffix(".json").write_text(json.dumps(payload))
        return coverage.add_python_lines(report, self.lines, self.branches)

    def test_complementary_arcs_and_lines_count_once(self):
        self.make_reports()
        self.assertEqual(self.aggregate(), set(coverage.PYTHON_TARGETS))
        self.assertEqual(len(self.lines), 9)
        self.assertTrue(all(value == [True] for value in self.lines.values()))
        self.assertEqual(self.branches, {(coverage.PYTHON_MODULES[0], 3): [(2, 2)]})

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

    def test_incomplete_platforms(self):
        windows = self.root / "coverage-desktop/desktop/build/jacoco/windows"
        for shard in coverage.WINDOWS_SHARDS:
            (windows / shard).mkdir(parents=True)
            (windows / shard / "test.exec").write_bytes(b"data")
        _, missing = coverage.collect_reports(self.root)
        self.assertFalse(any("Windows Desktop" in item for item in missing))
        for group in coverage.FPTN_ROOTS:
            self.assertTrue(any(group in item for item in missing))
        (windows / "remaining-tests/test.exec").write_bytes(b"")
        _, missing = coverage.collect_reports(self.root)
        self.assertTrue(any("Windows Desktop remaining-tests" in item for item in missing))

    def test_go_requires_both_sources_and_complete_branch_pairs(self):
        report = self.root / "go.json"
        files = [
            {"path": path, "lines": {"6": True}, "branches": {"6:5:true": True, "6:5:false": False}}
            for path in coverage.GO_TARGETS
        ]
        report.write_text(json.dumps({"files": files[:1]}))
        with self.assertRaisesRegex(ValueError, "missing Go"):
            coverage.add_go_lines(report, self.lines, self.branches)
        report.write_text(json.dumps({"files": files}))
        coverage.add_go_lines(report, self.lines, self.branches)
        self.assertEqual(len(self.lines), 2)
        self.assertEqual(self.branches[coverage.GO_TARGETS[0], 6], [(1, 2)])
        del files[0]["branches"]["6:5:false"]
        report.write_text(json.dumps({"files": files}))
        with self.assertRaisesRegex(ValueError, "incomplete Go"):
            coverage.add_go_lines(report, self.lines, self.branches)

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
            reports = [self.gcov(path.stem, str(path), [0, 1]) for path in sources]
            with self.assertRaisesRegex(ValueError, sources[-1].name):
                coverage.add_native_reports(group, reports[:-1], defaultdict(list), defaultdict(list))
            if group == "fptn-android":
                with self.assertRaisesRegex(ValueError, "censorship_strategy.h"):
                    coverage.add_native_reports(group, reports, defaultdict(list), defaultdict(list))
                for name in coverage.FPTN_INLINE_HEADERS:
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
