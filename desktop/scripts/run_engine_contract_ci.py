#!/usr/bin/env python3

import argparse
import json
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from collections import defaultdict
from pathlib import Path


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
            "ru.ozero.desktop.engines.masque.DesktopMasqueAdapterRegistrationTest",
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
        "coverage": "offline unavailable-state and runtime support contracts; no connectivity assertion",
        "classes": (
            "ru.ozero.desktop.engines.gfvpn.GfVpnDesktopRuntimeSupportTest",
            "ru.ozero.desktop.settings.DesktopSettingsValuePoliciesTest",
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


def selected_test_files(root=TEST_ROOT):
    selected = {}
    for engine_id, spec in ENGINES.items():
        missing = []
        for class_name in spec["classes"]:
            class_file = root.joinpath(*class_name.split(".")).with_suffix(".kt")
            if not class_file.is_file():
                missing.append(str(class_file))
        selected[engine_id] = missing
    return selected


def collect_test_results(result_dir):
    collected = defaultdict(lambda: {"tests": 0, "failures": 0, "errors": 0, "skipped": 0})
    for report in sorted(Path(result_dir).glob("TEST-*.xml")):
        try:
            root = ET.parse(report).getroot()
        except (ET.ParseError, OSError):
            continue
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


def markdown_report(outcomes, gradle_status):
    lines = [
        "# Linux engine contract tests",
        "",
        f"Gradle invocation exit code: {gradle_status}",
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

    with tempfile.TemporaryDirectory(prefix="ozero-engine-ci-") as temporary:
        temp_dir = Path(temporary)
        result_dir = ROOT / "desktop/build/test-results/test"
        if result_dir.exists():
            import shutil

            shutil.rmtree(result_dir)
        (ROOT / "desktop/build/reports/tests/test").mkdir(parents=True, exist_ok=True)
        gradle_log = temp_dir / "gradle.log"
        init_script = temp_dir / "no-fail-fast.gradle"
        init_script.write_text(
            "allprojects { tasks.withType(org.gradle.api.tasks.testing.Test).configureEach { failFast = false } }\n",
            encoding="utf-8",
        )
        command = [
            "./gradlew",
            "--init-script",
            str(init_script),
            "--continue",
            "-p",
            "desktop",
            "test",
            "--console=plain",
        ]
        for spec in ENGINES.values():
            for class_name in spec["classes"]:
                command.extend(("--tests", class_name))
        try:
            with gradle_log.open("wb") as stream:
                result = subprocess.run(command, cwd=ROOT, stdout=stream, stderr=subprocess.STDOUT, timeout=1500)
            gradle_status = result.returncode
        except subprocess.TimeoutExpired:
            gradle_status = 124
            gradle_log.write_text("Gradle engine contract test invocation timed out.\n", encoding="utf-8")
        (output_dir / "gradle.log").write_text(sanitize_log(gradle_log.read_text(errors="replace")), encoding="utf-8")
    test_results = collect_test_results(ROOT / "desktop/build/test-results/test")
    outcomes = engine_results(test_results, missing_sources)
    report = markdown_report(outcomes, gradle_status)
    (output_dir / "summary.md").write_text(report, encoding="utf-8")
    (output_dir / "results.json").write_text(json.dumps({"gradle_exit_code": gradle_status, "engines": outcomes}, indent=2) + "\n", encoding="utf-8")
    print(report)
    for engine_id, outcome in outcomes.items():
        if outcome["status"] != "passed":
            print(f"::error title=Linux engine {engine_id}::{outcome['status']}; see per-engine report artifact.")
    if gradle_status != 0 or missing_sources or any(item["status"] != "passed" for item in outcomes.values()):
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
