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
        self.assertTrue(set(coverage.UNMEASURED_TARGETS).issubset(missing))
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

    def test_exact_threshold_and_empty_denominators(self):
        lines = {i: [i < 19] for i in range(20)}
        branches = {1: [(19, 20)]}
        self.assertEqual(coverage.check_totals(lines, branches), 0)
        self.assertEqual(coverage.check_totals(lines, {1: [(94999, 100000)]}), 1)
        self.assertEqual(coverage.check_totals(lines, {}), 1)
        lines[0] = [False]
        self.assertEqual(coverage.check_totals(lines, branches), 1)
