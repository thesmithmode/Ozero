#!/usr/bin/env python3

import argparse
import json
import os
import re
import shutil
import sys
import tarfile
import tempfile
import xml.etree.ElementTree as ET
from collections import defaultdict
from itertools import count
from pathlib import Path, PurePosixPath


ROOT = Path(__file__).resolve().parents[2]
TEST_ROOT = ROOT / "desktop/src/test/kotlin"
ENGINES = {
    "BYEDPI": {
        "coverage": "offline lifecycle and admission",
        "classes": (
            "ru.ozero.desktop.engines.byedpi.ByeDpiDesktopEngineLifecycleTest",
            "ru.ozero.desktop.engines.byedpi.ByeDpiDesktopEnginePortLifecycleTest",
            "ru.ozero.desktop.engines.byedpi.ByeDpiDesktopEngineAdmissionTest",
        ),
    },
    "FPTN": {
        "coverage": "offline failure and cleanup lifecycle",
        "classes": (
            "ru.ozero.desktop.engines.fptn.FptnDesktopConnectionSafeFailureTest",
            "ru.ozero.desktop.engines.fptn.FptnUnexpectedExitCleanupTest",
        ),
    },
    "MASQUE": {
        "coverage": "offline adapter lifecycle and registration contracts",
        "classes": (
            "ru.ozero.desktop.engines.masque.DesktopMasqueAdapterLifecycleTest",
            "ru.ozero.desktop.engines.masque.DesktopMasqueFallbackLifecycleTest",
            "ru.ozero.desktop.engines.masque.DesktopMasqueAdapterReadinessMatrixTest",
            "ru.ozero.desktop.engines.masque.DesktopMasqueAdapterRegistrationTest",
            "ru.ozero.desktop.engines.masque.DesktopMasquePolicyProofTest",
            "ru.ozero.desktop.engines.masque.MasqueCancellationRecoveryTest",
            "ru.ozero.desktop.engines.masque.MasqueTrafficProofTest",
        ),
    },
    "WARP": {
        "coverage": "offline startup and exit lifecycle",
        "classes": (
            "ru.ozero.desktop.engines.warp.DesktopWarpConnectionStartupAttemptTest",
            "ru.ozero.desktop.engines.warp.DesktopWarpConnectionExitHandlingTest",
            "ru.ozero.desktop.settings.DesktopSettingsValuePoliciesTest",
        ),
    },
    "OPERA": {
        "coverage": "offline engine lifecycle",
        "classes": ("ru.ozero.desktop.engines.opera.OperaDesktopEngineLifecycleTest",),
    },
    "SINGBOX": {
        "coverage": "offline policy runtime and proxy engine contracts",
        "classes": (
            "ru.ozero.desktop.engines.singbox.DesktopPolicyRuntimeTest",
            "ru.ozero.desktop.engines.singbox.SingboxDesktopProxyEngineTest",
        ),
    },
    "URNETWORK": {
        "coverage": "offline connection and host adapter lifecycle",
        "classes": (
            "ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnectionLifecycleTest",
            "ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapterLifecycleTest",
        ),
    },
    "GFVPN": {
        "coverage": "offline controller, policy ownership and SOCKS admission contracts; no connectivity or traffic assertion",
        "classes": (
            "ru.ozero.desktop.settings.DesktopGfVpnControllerTest",
            "ru.ozero.desktop.DesktopEngineSessionVerifierBoundaryTest",
            "ru.ozero.desktop.engines.singbox.PolicyTunTargetProxyOwnershipTest",
            "ru.ozero.desktop.vpn.routing.DesktopRoutingProxyTargetTest",
        ),
    },
}

def selected_test_file(root, class_name):
    path = root.joinpath(*class_name.split(".")).with_suffix(".kt")
    return path if path.is_file() else None


def selected_test_files(root=TEST_ROOT):
    selected = {}
    for engine_id, spec in ENGINES.items():
        missing = []
        for class_name in spec["classes"]:
            if selected_test_file(root, class_name) is None:
                missing.append(class_name)
        selected[engine_id] = missing
    return selected


def filter_junit_structure(root):
    allowed = {
        "testsuite": ({"name", "tests", "failures", "errors", "skipped", "time", "hostname"}, {"properties", "testcase", "system-out", "system-err"}),
        "properties": (set(), {"property"}),
        "property": ({"name", "value"}, set()),
        "testcase": ({"name", "classname", "time"}, {"failure", "error", "skipped", "system-out", "system-err"}),
        "failure": ({"message", "type"}, set()),
        "error": ({"message", "type"}, set()),
        "skipped": ({"message"}, set()),
        "system-out": (set(), set()),
        "system-err": (set(), set()),
    }
    for element in root.iter():
        attributes, children = allowed[element.tag]
        for name in list(element.attrib):
            if name not in attributes:
                del element.attrib[name]
        for child in list(element):
            if child.tag not in children:
                element.remove(child)


def validate_junit_counts(root):
    cases = root.findall("testcase")
    if any(not (case.get("classname") or "").strip() for case in cases):
        raise ValueError("Missing JUnit testcase classname")
    counts = {
        "tests": len(cases),
        "failures": sum(case.find("failure") is not None for case in cases),
        "errors": sum(case.find("error") is not None for case in cases),
        "skipped": sum(case.find("skipped") is not None for case in cases),
    }
    for name, actual in counts.items():
        value = root.get(name)
        if value is not None and (not re.fullmatch(r"[0-9]+", value) or int(value) != actual):
            raise ValueError("Inconsistent JUnit counts")


def parse_junit(report):
    tree = ET.parse(report)
    root = tree.getroot()
    if root.tag != "testsuite":
        raise ValueError("Invalid JUnit root")
    filter_junit_structure(root)
    validate_junit_counts(root)
    return tree


def collect_test_results(result_dir):
    collected = defaultdict(lambda: {"tests": 0, "failures": 0, "errors": 0, "skipped": 0})
    for report in sorted(Path(result_dir).glob("TEST-*.xml")):
        root = parse_junit(report).getroot()
        for case in root.iter("testcase"):
            class_name = case.get("classname")
            counts = collected[class_name]
            counts["tests"] += 1
            counts["failures"] += int(case.find("failure") is not None)
            counts["errors"] += int(case.find("error") is not None)
            counts["skipped"] += int(case.find("skipped") is not None)
    return collected


def read_artifact_marker(archive, member, previous, error):
    if previous is not None or not member.isfile() or member.size > 256:
        raise ValueError(error)
    with archive.extractfile(member) as stream:
        return stream.read().decode("utf-8").strip()


def copy_junit_report(archive, member, name, destination, reports):
    if name in reports or not member.isfile():
        raise ValueError("Invalid or duplicate JUnit report")
    reports.add(name)
    with archive.extractfile(member) as stream, (destination / name).open("wb") as output:
        shutil.copyfileobj(stream, output)


def restore_junit(archive_path, destination, run_id, sha):
    """Read only the JUnit reports and provenance from the shared Linux artifact."""
    if not re.fullmatch(r"[0-9]+", run_id or "") or not re.fullmatch(r"[0-9a-f]{40}", sha or ""):
        raise ValueError("Missing or invalid GitHub run ID or SHA")
    origin_name = "desktop/build/jacoco/linux-origin.txt"
    completed_name = "desktop/build/jacoco/linux-tests-completed.txt"
    report_dir = PurePosixPath("desktop/build/test-results/test")
    origin = None
    completed = None
    reports = set()
    destination.mkdir(parents=True, exist_ok=True)
    with tarfile.open(archive_path, "r:*") as archive:
        for member in archive:
            name = PurePosixPath(member.name)
            if name.is_absolute() or ".." in name.parts:
                raise ValueError("Unsafe path in Linux test artifact")
            if str(name) == origin_name:
                origin = read_artifact_marker(archive, member, origin, "Invalid Linux test provenance")
            elif str(name) == completed_name:
                completed = read_artifact_marker(archive, member, completed, "Invalid Linux test completion marker")
            elif name.parent == report_dir and re.fullmatch(r"TEST-[^/]+\.xml", name.name):
                copy_junit_report(archive, member, name.name, destination, reports)
    if origin != f"{run_id} {sha}":
        raise ValueError("Linux test artifact provenance does not match this run and SHA")
    if not reports:
        raise ValueError("Linux test artifact contains no JUnit reports")
    return completed == "linux"


def engine_results(test_results, missing_sources=None):
    missing_sources = missing_sources or {}
    outcomes = {}
    for engine_id, spec in ENGINES.items():
        missing = missing_sources.get(engine_id, [])
        seen = {
            name: test_results.get(name, {"tests": 0, "failures": 0, "errors": 0, "skipped": 0})
            for name in spec["classes"]
        }
        unexecuted = [name for name, result in seen.items() if result["tests"] <= result.get("skipped", 0)]
        fail_count = sum(result["failures"] + result["errors"] for result in seen.values())
        if missing:
            status = "missing-selection"
        elif fail_count:
            status = "failed"
        elif unexecuted:
            status = "not-run"
        else:
            status = "passed"
        outcomes[engine_id] = {
            "status": status,
            "coverage": spec["coverage"],
            "classes": seen,
            "missing_sources": missing,
            "unexecuted_classes": unexecuted,
        }
    return outcomes


def markdown_report(outcomes, artifact_error=None):
    lines = [
        "# Linux engine contract tests",
        "",
        f"Linux test artifact: {'invalid: ' + artifact_error if artifact_error else 'verified'}",
        "",
        "These are deterministic offline Kotlin contracts. They do not prove VPN connectivity or routed traffic. Native traffic checks remain in the existing Linux routing and functional smoke jobs.",
        "",
        "| Engine ID | Result | Selected tests | Coverage |",
        "| --- | --- | --- | --- |",
    ]
    for engine_id, outcome in outcomes.items():
        test_summary = ", ".join(
            f"{name.rsplit('.', 1)[-1]}: {result['tests']} tests, {result['failures'] + result['errors']} failed, {result['skipped']} skipped"
            for name, result in outcome["classes"].items()
        )
        lines.append(f"| `{engine_id}` | **{outcome['status']}** | {test_summary} | {outcome['coverage']} |")
    lines.append("")
    return "\n".join(lines)


def sanitize_junit(report, destination, file_index, suite_ids, case_ids):
    tree = parse_junit(report)
    numeric_attributes = {"tests", "failures", "errors", "skipped", "time", "assertions", "line"}
    for element in tree.iter():
        for name, value in element.attrib.items():
            if name not in numeric_attributes or not re.fullmatch(r"[0-9]+(?:\.[0-9]+)?", value):
                element.set(name, "<redacted>")
        if element.tag == "testsuite":
            element.set("name", f"suite-{next(suite_ids)}")
        elif element.tag == "testcase":
            element.set("classname", f"suite-{file_index}")
            element.set("name", f"case-{next(case_ids)}")
        if element.text and element.text.strip():
            element.text = "<redacted>"
        if element.tail and element.tail.strip():
            element.tail = "<redacted>"
    tree.write(destination, encoding="utf-8", xml_declaration=True)


def remove_diagnostics(diagnostics):
    if diagnostics.exists():
        try:
            shutil.rmtree(diagnostics)
        except OSError:
            raise OSError("Failed to remove previous JUnit diagnostics") from None


def load_artifact(archive, output_dir):
    artifact_error = None
    test_results = {}
    error_context = "Failed to restore Linux test artifact"
    diagnostics = output_dir / "junit"
    remove_diagnostics(diagnostics)
    with tempfile.TemporaryDirectory(prefix="ozero-engine-ci-") as temporary:
        try:
            if archive is None:
                raise ValueError("Missing Linux test artifact")
            result_dir = Path(temporary)
            completed = restore_junit(archive, result_dir, os.environ.get("GITHUB_RUN_ID"), os.environ.get("GITHUB_SHA"))
            error_context = "Failed to read JUnit results"
            test_results = collect_test_results(result_dir)
            error_context = "Failed to sanitize JUnit diagnostics"
            staging = result_dir / "sanitized"
            staging.mkdir()
            suite_ids, case_ids = count(1), count(1)
            for index, report in enumerate(sorted(result_dir.glob("TEST-*.xml")), 1):
                sanitize_junit(report, staging / f"TEST-suite-{index}.xml", index, suite_ids, case_ids)
            shutil.move(str(staging), str(diagnostics))
            if not completed:
                artifact_error = "Linux test and lint invocation did not complete successfully"
        except (ValueError, OSError, tarfile.TarError, ET.ParseError, UnicodeError, LookupError) as error:
            remove_diagnostics(diagnostics)
            known_errors = {
                "Missing Linux test artifact",
                "Missing or invalid GitHub run ID or SHA",
                "Invalid Linux test provenance",
                "Invalid Linux test completion marker",
                "Invalid or duplicate JUnit report",
                "Unsafe path in Linux test artifact",
                "Linux test artifact provenance does not match this run and SHA",
                "Linux test artifact contains no JUnit reports",
            }
            artifact_error = str(error) if error_context == "Failed to restore Linux test artifact" and isinstance(error, ValueError) and str(error) in known_errors else error_context
    return test_results, artifact_error


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--output-dir", type=Path, default=Path("desktop/build/engine-contract-ci"))
    parser.add_argument("--verify-selection-only", action="store_true")
    parser.add_argument("--archive", type=Path)
    args = parser.parse_args(argv)
    output_dir = args.output_dir.resolve()
    output_dir.mkdir(parents=True, exist_ok=True)
    missing_sources = selected_test_files()
    missing_sources = {engine_id: missing for engine_id, missing in missing_sources.items() if missing}
    if args.verify_selection_only:
        if missing_sources:
            print(json.dumps(missing_sources, indent=2), file=sys.stderr)
            return 1
        print(f"Verified deterministic Kotlin selection for {len(ENGINES)} engine IDs.")
        return 0

    test_results, artifact_error = load_artifact(args.archive, output_dir)
    outcomes = engine_results(test_results, missing_sources)
    report = markdown_report(outcomes, artifact_error)
    (output_dir / "summary.md").write_text(report, encoding="utf-8")
    (output_dir / "results.json").write_text(json.dumps({"artifact_error": artifact_error, "engines": outcomes}, indent=2) + "\n", encoding="utf-8")
    print(report)
    if artifact_error:
        print("::error title=Linux engine test artifact::" + artifact_error)
    for engine_id, outcome in outcomes.items():
        if outcome["status"] != "passed":
            print(f"::error title=Linux engine {engine_id}::{outcome['status']}; see per-engine report artifact.")
    if artifact_error or missing_sources or any(item["status"] != "passed" for item in outcomes.values()):
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
