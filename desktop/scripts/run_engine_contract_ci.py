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
from pathlib import Path, PurePosixPath


ROOT = Path(__file__).resolve().parents[2]
TEST_ROOT = ROOT / "desktop/src/test/kotlin"
ENGINES = {
    "BYEDPI": {
        "coverage": "offline lifecycle and admission",
        "classes": (
            "ru.ozero.desktop.engines.byedpi.ByeDpiDesktopEngineLifecycleTest",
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
    "MASTERDNS": {
        "coverage": "offline adapter lifecycle and proxy environment",
        "classes": (
            "ru.ozero.desktop.engines.masterdns.MasterDnsDesktopAdapterLifecycleTest",
            "ru.ozero.desktop.engines.masterdns.MasterDnsDesktopAdapterRecoveryTest",
            "ru.ozero.desktop.engines.masterdns.MasterDnsDesktopAdapterContractTest",
            "ru.ozero.desktop.engines.masterdns.MasterDnsProxyEnvironmentTest",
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
    "TGWSS": {
        "coverage": "offline unavailable-state and prerequisite refusal only; no connectivity or traffic assertion",
        "classes": (
            "ru.ozero.desktop.engines.tgwss.TelegramWssDesktopEngineOfflineContractTest",
            "ru.ozero.desktop.settings.DesktopSettingsValuePoliciesTest",
        ),
    },
}

# These top-level JUnit classes share fixtures with the lifecycle test.
SHARED_TEST_SOURCES = {
    "ru.ozero.desktop.engines.masterdns.MasterDnsDesktopAdapterRecoveryTest":
        "ru.ozero.desktop.engines.masterdns.MasterDnsDesktopAdapterLifecycleTest",
    "ru.ozero.desktop.engines.masterdns.MasterDnsDesktopAdapterContractTest":
        "ru.ozero.desktop.engines.masterdns.MasterDnsDesktopAdapterLifecycleTest",
}


def selected_test_file(root, class_name):
    source_name = SHARED_TEST_SOURCES.get(class_name, class_name)
    path = root.joinpath(*source_name.split(".")).with_suffix(".kt")
    if source_name != class_name and path.is_file():
        simple_name = class_name.rsplit(".", 1)[-1]
        declaration = rf"^\s*(?:internal\s+|private\s+)?class\s+{re.escape(simple_name)}\b"
        if not re.search(declaration, path.read_text(encoding="utf-8"), re.MULTILINE):
            return None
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


def collect_test_results(result_dir):
    collected = defaultdict(lambda: {"tests": 0, "failures": 0, "errors": 0, "skipped": 0})
    for report in sorted(Path(result_dir).glob("TEST-*.xml")):
        root = ET.parse(report).getroot()
        for case in root.iter("testcase"):
            class_name = case.get("classname") or ""
            if not class_name:
                continue
            counts = collected[class_name]
            counts["tests"] += 1
            counts["failures"] += int(case.find("failure") is not None)
            counts["errors"] += int(case.find("error") is not None)
            counts["skipped"] += int(case.find("skipped") is not None)
    return collected


def restore_junit(archive_path, destination, run_id, sha):
    """Read only the JUnit reports and provenance from the shared Linux artifact."""
    if not re.fullmatch(r"[0-9]+", run_id or "") or not re.fullmatch(r"[0-9a-f]{40}", sha or ""):
        raise ValueError("Missing or invalid GitHub run ID or SHA")
    origin_name = "desktop/build/jacoco/linux-origin.txt"
    completed_name = "desktop/build/jacoco/linux-completed.txt"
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
                if origin is not None or not member.isfile() or member.size > 256:
                    raise ValueError("Invalid Linux test provenance")
                with archive.extractfile(member) as stream:
                    origin = stream.read().decode("utf-8").strip()
            elif str(name) == completed_name:
                if completed is not None or not member.isfile() or member.size > 256:
                    raise ValueError("Invalid Linux test completion marker")
                with archive.extractfile(member) as stream:
                    completed = stream.read().decode("utf-8").strip()
            elif name.parent == report_dir and re.fullmatch(r"TEST-[^/]+\.xml", name.name):
                if name.name in reports or not member.isfile():
                    raise ValueError("Invalid or duplicate JUnit report")
                reports.add(name.name)
                with archive.extractfile(member) as stream, (destination / name.name).open("wb") as output:
                    shutil.copyfileobj(stream, output)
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


def sanitize_log(value):
    value = re.sub(r"https?://[^\s]+", "<url>", value)
    value = re.sub(r"(?i)(password|token|secret|private[-_ ]?key|authorization)(=|:)\s*\S+", r"\1\2<redacted>", value)
    value = re.sub(r"\bAKIA[0-9A-Z]{16}\b", "<aws-key-redacted>", value)
    value = re.sub(r"\beyJ[A-Za-z0-9_-]{20,}\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\b", "<jwt-redacted>", value)
    return value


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

    artifact_error = None
    with tempfile.TemporaryDirectory(prefix="ozero-engine-ci-") as temporary:
        try:
            if args.archive is None:
                raise ValueError("Missing Linux test artifact")
            result_dir = Path(temporary)
            completed = restore_junit(args.archive, result_dir, os.environ.get("GITHUB_RUN_ID"), os.environ.get("GITHUB_SHA"))
            test_results = collect_test_results(result_dir)
            diagnostics = output_dir / "junit"
            diagnostics.mkdir(exist_ok=True)
            for report in result_dir.glob("TEST-*.xml"):
                (diagnostics / report.name).write_text(sanitize_log(report.read_text(encoding="utf-8")), encoding="utf-8")
            if not completed:
                artifact_error = "Linux test and lint invocation did not complete successfully"
        except (ValueError, OSError, tarfile.TarError, ET.ParseError, UnicodeError) as error:
            artifact_error = sanitize_log(str(error))
            test_results = {}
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
