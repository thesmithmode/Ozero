#!/usr/bin/env python3
"""Aggregate one workflow run's full first-party coverage reports without double counting."""

from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import os
import re
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET
from collections import defaultdict
from pathlib import Path


ANDROID_MODULES = (
    "app",
    "common-vpn",
    "engine-warp",
    "engine-urnetwork",
    "engine-byedpi",
    "engine-fptn",
    "engine-opera",
    "core-storage",
    "core-backup",
    "engines-core",
    "common-dns",
    "common-crypto",
    "common-net",
    "engine-singbox",
    "singbox-process",
    "singbox-core",
    "singbox-fmt",
    "singbox-config",
    "singbox-room",
    "singbox-subscription",
    "shared-warp-settings",
    "engine-masque",
)
HELPER = "desktop/linux/ozero-net-helper"
CORE = "desktop/linux/helper-src/core.template"
CORE_PARTS = tuple(
    f"desktop/linux/helper-src/core-{name}.template"
    for name in (
        "installation-state",
        "request-and-broker-manifests",
        "route-leases",
        "route-conflict-inspection",
        "vpn-handover-network-manager",
        "vpn-handover",
        "route-plan",
        "route-observation-and-state",
        "bridge-probe-lookups",
        "bridge-route-operations",
        "tun-routes-and-dns",
        "dns-guard",
        "warp-lease",
        "process-launch",
        "lease-supervision",
        "warp-relay",
        "session-broker",
        "session-broker-lifecycle",
        "session-start",
        "session-classifier-dns",
        "session-start-leases",
    )
)
CORE_SOURCES = (CORE, *CORE_PARTS)
PYTHON_MODULES = (
    "desktop/linux/helper-src/protocol.py",
    "desktop/linux/helper-src/lease_state.py",
    "desktop/linux/helper-src/singbox_validation.py",
    "desktop/linux/helper-src/request_validation.py",
    "desktop/linux/helper-src/process_request_validation.py",
    "desktop/linux/helper-src/warp_validation.py",
)
POLICY_PROBE = "desktop/src/main/resources/linux_policy_probe.py"
PYTHON_TARGETS = (*CORE_SOURCES, *PYTHON_MODULES, POLICY_PROBE)
GO_TARGETS = (
    "desktop/scripts/native/masque/ready-hook/main.go",
)
POWERSHELL_TARGETS = (
    "desktop/windows/install-network-service.ps1",
    "desktop/windows/update-network-service.ps1",
    "desktop/windows/uninstall-network-service.ps1",
    "desktop/windows/NetworkServicePackage.psm1",
)
FPTN_ROOTS = {
    "fptn-android": Path("engine-fptn/src/main/cpp/src"),
    "fptn-desktop": Path("desktop/scripts/native/fptn/overlay"),
}
FPTN_INLINE_HEADERS = {
    "censorship_strategy.h", "jni_boundary.h", "wrapper_websocket_client.h",
}
FPTN_DESKTOP_INLINE_HEADERS = {"ozero_linux_owned_tun_device.h"}
WINDOWS_SHARDS = json.loads(Path(__file__).with_name("windows_shards.json").read_text(encoding="utf-8"))
INSTALLED_LINUX_SCENARIOS = (
    "fptn",
    "ipv6-block",
    "policy-gfvpn",
    "policy-groups",
    "policy-direct-nft",
    "policy-ordinary",
    "fptn-fixture",
    "fptn-handover",
    "urnetwork-fixture",
    "urnetwork-handover",
    "opera-fixture",
    "opera-auto",
    "opera-handover",
    "masque-h2-fixture",
    "masque-h3-fixture",
    "warp-fixture",
    "warp-handover",
    "gfvpn-fixture",
    "gfvpn-handover",
    "gfvpn-single-vmess",
    "gfvpn-single-trojan",
    "gfvpn-single-hysteria",
    "gfvpn-single-vmess-handover",
    "gfvpn-vmess-fixture",
    "byedpi-fixture",
    "byedpi-handover",
    "singbox-fixture",
    "singbox-handover",
)
INSTALLED_EXEC_DIR = "desktop/build/jacoco/installed-linux"
MAX_INSTALLED_EXEC_BYTES = 16 * 1024 * 1024
MAX_INSTALLED_RECEIPT_BYTES = 16 * 1024
# Desktop backup interoperability tests compile Android serializers in the test
# source set, not the shipped desktop production source set.
DESKTOP_SERIALIZER_TEST_FIXTURES = (
    "ru/ozero/corebackup/AppBackupSerializer",
    "ru/ozero/corebackup/BackupSettingsSerializer",
    "ru/ozero/corebackup/BackupStrategySerializer",
)
NATIVE_TARGETS = (
    "engine-byedpi/src/main/cpp/native-lib.c",
    "engine-byedpi/src/main/cpp/listener-control.c",
)
EXCLUSIONS = (
    "buildSrc (build tooling, not production runtime)",
    "tests and test fixtures",
    "generated outputs and vendored/runtime SDK binaries",
    "desktop/linux/ozero-net-helper (mapped to core.template, core-*.template parts and helper-src modules)",
    "upstream ByeDPI git submodule sources",
    "scripts/.github build and packaging tools (not shipped runtime code)",
)


def run_cli(cli: Path, *args: str) -> str:
    result = subprocess.run(
        ["java", "-jar", str(cli), *args],
        check=True,
        capture_output=True,
        text=True,
    )
    return result.stdout


def origin_paths(root: Path):
    for group in ("android", "gfvpn", "desktop", "python", "go", "powershell", "native", *FPTN_ROOTS):
        yield root / f"coverage-{group}" / "coverage-origin.txt"
    desktop = root / "coverage-desktop/desktop/build/jacoco"
    yield desktop / "linux-origin.txt"
    for shard in WINDOWS_SHARDS:
        yield desktop / "windows" / shard / "coverage-origin.txt"


def verify_origins(root: Path, missing: list[str], expected: tuple[str, str] | None = None) -> tuple[str, str] | None:
    initial = len(missing)
    for marker in origin_paths(root):
        try:
            content = marker.read_bytes().strip()
        except OSError as exc:
            missing.append(f"Coverage origin missing: {marker.relative_to(root)} ({exc.strerror})")
            continue
        if not re.fullmatch(rb"[1-9][0-9]* [0-9a-f]{40}", content):
            missing.append(f"Invalid coverage run ID/SHA: {marker.relative_to(root)}")
            continue
        run_id, sha = content.decode("ascii").split()
        if expected is None:
            expected = (run_id, sha)
        elif expected != (run_id, sha):
            missing.append(f"{marker.relative_to(root)}: expected run/SHA {expected}, found {(run_id, sha)}")
    return expected if len(missing) == initial else None


def execution_inventory() -> dict[str, set[str]]:
    android = {
        f"{module}/build/jacoco/" + ("test.exec" if module == "shared-warp-settings" else "testDebugUnitTest.exec")
        for module in ANDROID_MODULES
    }
    desktop = {"desktop/build/jacoco/test.exec", "shared-routing-ui/build/jacoco/jvmTest.exec"}
    desktop.update(f"desktop/build/jacoco/windows/{shard}/test.exec" for shard in WINDOWS_SHARDS)
    desktop.update(f"{INSTALLED_EXEC_DIR}/{scenario}.exec" for scenario in INSTALLED_LINUX_SCENARIOS)
    return {
        "coverage-android": android,
        "coverage-gfvpn": {"engine-gfvpn/build/jacoco/testDebugUnitTest.exec"},
        "coverage-desktop": desktop,
    }


def verify_execution_inventory(root: Path, missing: list[str]) -> None:
    for artifact, required in execution_inventory().items():
        found = {p.relative_to(root / artifact).as_posix() for p in exec_files(root, artifact)}
        for path in sorted(required):
            target = root / artifact / path
            if not target.is_file() or not target.stat().st_size:
                missing.append(f"JaCoCo missing or empty execution data: {artifact}/{path}")
        for path in sorted(found - required):
            if artifact != "coverage-android" or path != "buildSrc/build/jacoco/test.exec":
                missing.append(f"JaCoCo unexpected execution data: {artifact}/{path}")



def read_installed_receipt(path: Path):
    if path.is_symlink() or not path.is_file() or not 0 < path.stat().st_size <= MAX_INSTALLED_RECEIPT_BYTES:
        raise ValueError("Missing or oversized installed coverage verification receipt")
    return json.loads(path.read_text(encoding="utf-8"))


def is_sha256(value) -> bool:
    return isinstance(value, str) and re.fullmatch(r"[0-9a-f]{64}", value) is not None


def verify_installed_execution_files(directory: Path, completed: dict, missing: list[str]) -> None:
    for scenario in INSTALLED_LINUX_SCENARIOS:
        target = directory / (scenario + ".exec")
        try:
            if (target.is_symlink() or not target.is_file() or
                    not 0 < target.stat().st_size <= MAX_INSTALLED_EXEC_BYTES or
                    hashlib.sha256(target.read_bytes()).hexdigest() != completed[scenario]):
                raise ValueError("Invalid installed workload bytes")
        except (OSError, ValueError):
            missing.append("JaCoCo installed Linux: verified execution digest mismatch: " + scenario)


def verify_installed_execution_receipt(root: Path, origin: tuple[str, str] | None, missing: list[str]) -> None:
    directory = root / "coverage-desktop" / INSTALLED_EXEC_DIR
    try:
        recorded = read_installed_receipt(directory / "origin.json")
        completed = read_installed_receipt(directory / "completed.json")
    except (OSError, ValueError):
        missing.append("JaCoCo installed Linux: missing or invalid verified workload receipt")
        return

    if origin is None:
        missing.append("JaCoCo installed Linux: no verified repository coverage origin")
        return
    run_id, sha = origin
    expected = {"run_id": run_id, "workflow_sha": sha, "checkout_sha": sha}
    if (not isinstance(recorded, dict) or set(recorded) != {*expected, "package_sha256"} or
            any(recorded[key] != value for key, value in expected.items()) or
            not is_sha256(recorded["package_sha256"])):
        missing.append("JaCoCo installed Linux: verified workload origin does not match this push")
        return
    if (not isinstance(completed, dict) or set(completed) != set(INSTALLED_LINUX_SCENARIOS) or
            not all(is_sha256(value) for value in completed.values())):
        missing.append("JaCoCo installed Linux: verified workload completion receipt is incomplete")
        return

    verify_installed_execution_files(directory, completed, missing)


def collect_windows_reports(root: Path, missing: list[str]) -> None:
    for shard in WINDOWS_SHARDS:
        candidates = sorted((root / "coverage-desktop").glob(f"**/build/jacoco/windows/{shard}/test.exec"))
        if len(candidates) != 1 or not candidates[0].is_file() or not candidates[0].stat().st_size:
            missing.append(f"Windows Desktop {shard}: expected one nonempty test.exec")
            continue
        marker = candidates[0].with_name("completed.txt")
        if not marker.is_file() or marker.read_bytes().strip() != shard.encode("ascii"):
            missing.append(f"Windows Desktop {shard}: missing or mismatched completion marker")


def collect_native_reports(root: Path, reports: list[tuple[str, Path]], missing: list[str]) -> None:
    native_root = root / "coverage-native"
    for source in NATIVE_TARGETS:
        stem = Path(source).stem
        candidates = sorted(native_root.rglob(f"{stem}.gcov.json.gz"))
        if len(candidates) != 1:
            missing.append(f"Native target {source}: expected one gcov JSON, found {len(candidates)}")
        else:
            reports.append(("native", candidates[0]))
    for group in FPTN_ROOTS:
        candidates = sorted((root / f"coverage-{group}").rglob("*.gcov.json.gz"))
        if not candidates:
            missing.append(f"{group}: missing gcov JSON")
        reports.extend((group, report) for report in candidates)


def collect_reports(root: Path) -> tuple[list[tuple[str, Path]], list[str]]:
    reports: list[tuple[str, Path]] = []
    missing: list[str] = []
    for module in ANDROID_MODULES:
        target = root / "coverage-android" / module
        candidates = sorted(target.rglob("jacocoTestReport.xml")) if target.exists() else []
        if len(candidates) != 1:
            missing.append(f"Android target {module}: expected one JaCoCo XML, found {len(candidates)}")
        else:
            reports.append(("android", candidates[0]))

    gfvpn_root = root / "coverage-gfvpn" / "engine-gfvpn"
    candidates = sorted(gfvpn_root.rglob("jacocoTestReport.xml")) if gfvpn_root.exists() else []
    if len(candidates) != 1:
        missing.append(f"GFVPN target engine-gfvpn: expected one JaCoCo XML, found {len(candidates)}")
    else:
        reports.append(("gfvpn", candidates[0]))

    desktop_root = root / "coverage-desktop" / "desktop"
    candidates = sorted(desktop_root.rglob("jacocoTestReport.xml")) if desktop_root.exists() else []
    if len(candidates) != 1:
        missing.append(f"Desktop composite: expected one JaCoCo XML, found {len(candidates)}")
    else:
        reports.append(("desktop", candidates[0]))

    collect_windows_reports(root, missing)

    python_report = root / "coverage-python" / "coverage.xml"
    if python_report.is_file():
        reports.append(("python", python_report))
    else:
        missing.append("Python helper: coverage.xml missing")

    go_report = root / "coverage-go" / "go.json"
    if go_report.is_file():
        reports.append(("go", go_report))
    else:
        missing.append("Go coverage-go/go.json missing for " + ", ".join(GO_TARGETS))

    powershell_report = root / "coverage-powershell" / "powershell.json"
    if powershell_report.is_file():
        reports.append(("powershell", powershell_report))
    else:
        missing.append("PowerShell powershell.json missing for " + ", ".join(POWERSHELL_TARGETS))

    collect_native_reports(root, reports, missing)
    return reports, missing


def jacoco_classes(report: Path) -> tuple[set[str], set[str], set[str]]:
    classes, measured, covered = set(), set(), set()
    for node in ET.parse(report).getroot().findall(".//class"):
        name = node.attrib["name"]
        classes.add(name)
        for counter in node.findall("counter"):
            if counter.attrib["type"] in ("LINE", "BRANCH"):
                if int(counter.attrib["covered"]):
                    covered.add(name)
                if int(counter.attrib["missed"]) or name in covered:
                    measured.add(name)
    return classes, measured, covered


def exec_files(root: Path, artifact: str) -> list[Path]:
    artifact_root = root / artifact
    return sorted(artifact_root.rglob("*.exec")) if artifact_root.exists() else []


def merge_exec_group(cli: Path, files: list[Path], destination: Path, name: str, missing: list[str]) -> Path | None:
    if not files:
        missing.append(f"JaCoCo {name} execution data: no .exec files")
        return None
    destination.parent.mkdir(parents=True, exist_ok=True)
    try:
        run_cli(cli, "merge", *(str(path) for path in files), "--destfile", str(destination))
    except (subprocess.CalledProcessError, OSError) as exc:
        missing.append(f"JaCoCo {name} execution data could not be merged: {exc}")
        return None
    return destination


def exec_class_ids(cli: Path, report: Path | None, missing: list[str], name: str) -> dict[str, set[str]]:
    if report is None:
        return {}
    try:
        output = run_cli(cli, "execinfo", str(report))
    except (subprocess.CalledProcessError, OSError) as exc:
        missing.append(f"JaCoCo {name} execution data could not be inspected: {exc}")
        return {}
    classes: dict[str, set[str]] = defaultdict(set)
    pattern = re.compile(r"^\s*([0-9a-fA-F]{16})\s+(\d+)\s+of\s+\d+\s+(.+?)\s*$")
    for line in output.splitlines():
        match = pattern.match(line)
        if match and int(match.group(2)):
            classes[match.group(3)].add(match.group(1).lower())
    if not classes:
        missing.append(f"JaCoCo {name} execinfo contained no parseable class hits")
    return classes


def crc64_table() -> list[int]:
    table = []
    for value in range(256):
        for _ in range(8):
            value = (value >> 1) ^ (0xD800000000000000 if value & 1 else 0)
        table.append(value)
    return table


CRC64 = crc64_table()


def jacoco_id(path: Path) -> str:
    data = path.read_bytes()
    # JaCoCo normalizes Java 9 class files to Java 8 before CRC64.
    if len(data) > 7 and data[6:8] == b"\x00\x35":
        data = data[:7] + b"\x34" + data[8:]
    crc = 0
    for byte in data:
        crc = (crc >> 8) ^ CRC64[(crc ^ byte) & 255]
    return f"{crc:016x}"


# Robolectric rewrites these JNI entry points in GfVpnTunNativeBoundaryTest.
# Pin both bytecodes, not just class names. A rebuild that changes either CRC
# requires fresh evidence before its execution data can be classified.
GFVPN_SHADOWS = {
    # original ID, instrumented ID, shadow suffix, production artifact path
    "hev/htproxy/TProxyService": (
        "e720d23cbf15986f", "3a7d665f0402b880", "Mapped",
        "coverage-gfvpn/engine-gfvpn/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes",
    ),
    "hev/TProxyService": (
        "b29c609de922b93e", "9cead9db57b7c102", "Legacy",
        "coverage-android/common-vpn/build/tmp/kotlin-classes/debug",
    ),
}


def verified_gfvpn_shadows(root: Path, ids: dict[str, set[str]]) -> dict[str, str]:
    tests = root / ("coverage-gfvpn/engine-gfvpn/build/intermediates/javac/"
                    "debugUnitTest/compileDebugUnitTestJavaWithJavac/classes")
    test = "ru/ozero/enginegfvpn/GfVpnTunNativeBoundaryTest"

    def executed(name: str) -> bool:
        path = tests / (name + ".class")
        return path.is_file() and ids.get(name) == {jacoco_id(path)}

    verified = {}
    for name, (original, instrumented, suffix, directory) in GFVPN_SHADOWS.items():
        path = root / directory / (name + ".class")
        if (instrumented in ids.get(name, set()) and path.is_file() and jacoco_id(path) == original
                and executed(test) and executed(f"{test}${suffix}")):
            verified[name] = instrumented
    return verified



def is_desktop_unit_execution(label: str) -> bool:
    return label == "desktop/build/jacoco/test.exec" or label in {
        f"desktop/build/jacoco/windows/{shard}/test.exec" for shard in WINDOWS_SHARDS
    }


def verified_desktop_test_serializers(root: Path, names: set[str]) -> dict[str, str]:
    desktop = root / "coverage-desktop"
    jacoco = desktop / "desktop/build/jacoco"
    try:
        origin = (desktop / "coverage-origin.txt").read_bytes().strip()
        if (not re.fullmatch(rb"[1-9][0-9]* [0-9a-f]{40}", origin) or
                (jacoco / "linux-origin.txt").read_bytes().strip() != origin or
                (jacoco / "linux-completed.txt").read_bytes().strip() != b"linux"):
            return {}
    except OSError:
        return {}

    main_roots = class_roots(desktop)
    test_root = desktop / "desktop/build/classes/kotlin/test"
    verified = {}
    for name in DESKTOP_SERIALIZER_TEST_FIXTURES:
        relative = Path(name + ".class")
        if name in names or any((base / relative).is_file() for base in main_roots):
            continue
        fixture = test_root / relative
        if fixture.is_file() and not fixture.is_symlink():
            verified[name] = jacoco_id(fixture)
    return verified


def filter_production_ids(label: str, names: set[str], ids: dict, fixtures: dict,
                          root: Path | None) -> None:
    if is_desktop_unit_execution(label):
        for name, test_id in fixtures.items():
            if name not in names and test_id in ids.get(name, set()):
                ids[name].remove(test_id)
    if label == "GFVPN" and root is not None:
        for name, instrumented in verified_gfvpn_shadows(root, ids).items():
            ids[name].remove(instrumented)
            print(f"JaCoCo GFVPN: verified Robolectric shadow {name} {instrumented}")


def production_hits(
    cli: Path, inputs: list[tuple[str, Path | None, set[str]]], missing: list[str],
    *, root: Path | None = None, raw: dict[str, set[str]] | None = None,
    measured: set[str] | None = None,
) -> dict[str, set[str]]:
    hits = defaultdict(set)
    desktop_names = set().union(*(names for label, _, names in inputs if is_desktop_unit_execution(label)))
    fixtures = verified_desktop_test_serializers(root, desktop_names) if root is not None and desktop_names else {}
    for label, path, names in inputs:
        ids = exec_class_ids(cli, path, missing, label)
        # Keep the complete input union for the merge check, including shadows
        # and dependencies that only appear in another group's XML.
        if raw is not None and measured is not None:
            for name in measured.intersection(ids):
                raw.setdefault(name, set()).update(ids[name])
        # Keep raw hits for the merged-exec completeness check, but never attribute
        # a verified desktop unit-test fixture to Android production coverage.
        filter_production_ids(label, names, ids, fixtures, root)
        if not any(ids.get(name) for name in names):
            missing.append(f"JaCoCo {label}: no production hits")
        for name in (measured if measured is not None else names).intersection(ids):
            if ids[name]:
                hits[name].update(ids[name])
    return hits


def method_metrics(cls):
    modules = {
        "ru/ozero/enginescore/": "engines_core_debug",
        "ru/ozero/singboxconfig/": "singbox_config_debug",
        "ru/ozero/singboxfmt/": "singbox_fmt_debug",
        "ru/ozero/singboxsubscription/": "singbox_subscription_debug",
    }
    owner = cls.attrib["name"]
    module = next((value for prefix, value in modules.items() if owner.startswith(prefix)), None)
    for method in cls.findall("method"):
        name = method.attrib["name"]
        if module:
            name = re.sub(rf"\${module}(?=\$default$|$)", lambda _: "$Ozero_Desktop", name)
        for counter in method.findall("counter"):
            kind = counter.attrib["type"]
            if kind in ("LINE", "BRANCH"):
                covered = int(counter.attrib["covered"])
                key = (cls.attrib["name"], name, method.attrib["desc"], method.get("line"), kind)
                yield key, (covered, covered + int(counter.attrib["missed"]))


def verify_jacoco_reports(reports: list[Path], merged: Path, missing: list[str]) -> None:
    def metrics(path):
        root = ET.parse(path).getroot()
        for cls in root.findall(".//class"):
            yield from method_metrics(cls)
            for counter in cls.findall("counter"):
                kind = counter.attrib["type"]
                if kind in ("LINE", "BRANCH"):
                    covered = int(counter.attrib["covered"])
                    yield (cls.attrib["name"], kind), (covered, covered + int(counter.attrib["missed"]))
        for package in root.findall(".//package"):
            for source in package.findall("sourcefile"):
                for line in source.findall("line"):
                    key = (package.attrib["name"], source.attrib["name"], line.attrib["nr"])
                    yield (*key, "LINE"), (int(int(line.attrib["ci"]) > 0), 1)
                    covered = int(line.attrib["cb"])
                    yield (*key, "BRANCH"), (covered, covered + int(line.attrib["mb"]))

    actual = {}
    for key, counts in metrics(merged):
        if key in actual:
            missing.append(f"JaCoCo ambiguous merged metric at {key}")
        actual[key] = counts
    for report in reports:
        for key, (hits, total) in metrics(report):
            merged_hits, merged_total = actual.get(key, (-1, -1))
            exact_total = len(key) in (2, 5)
            if merged_hits < hits or merged_total < total or (exact_total and merged_total != total):
                missing.append(f"JaCoCo merged coverage inconsistent with {report} at {key}")
                break


def class_roots(root: Path) -> list[Path]:
    patterns = (
        "**/build/intermediates/classes/debug/transformDebugClassesWithAsm/dirs",
        "**/build/intermediates/javac/debug/**/classes",
        "**/build/tmp/kotlin-classes/debug",
        "**/build/classes/kotlin/main",
        "**/build/classes/java/main",
        "**/build/classes/kotlin/jvm/main",
        "**/build/classes/java/jvm/main",
    )
    found: set[Path] = set()
    for pattern in patterns:
        found.update(
            path for path in root.glob(pattern)
            if not path.relative_to(root).parts[0].startswith(("coverage-android-", "coverage-ci-android-"))
            and path.is_dir()
        )
    return sorted(found, key=lambda path: ("coverage-desktop" in path.parts, str(path)))


def merge_jacoco_variants(
    cli: Path, execution_data: Path, variants: dict[str, tuple[Path, Path]], missing: list[str]
) -> set[str]:
    manifest = execution_data.with_suffix(".tsv")
    output = execution_data.with_suffix(".normalized.exec")
    manifest.write_text("".join(f"{name}\t{first}\t{second}\n" for name, (first, second) in variants.items()))
    try:
        result = subprocess.run(
            ["java", "-cp", str(cli), str(Path(__file__).with_name("MergeJacocoVariants.java")),
             str(execution_data), str(manifest), str(output)],
            check=True, capture_output=True, text=True,
        )
        output.replace(execution_data)
    except (subprocess.CalledProcessError, OSError) as exc:
        missing.append(f"JaCoCo variant reconciliation failed: {exc}")
        return set()
    return set(result.stdout.splitlines()).intersection(variants)


def select_production_class(name: str, candidates: list[Path], ids: set[str],
                            incompatible: set[str], variants: dict) -> Path:
    selected = candidates[0]
    if ids:
        matching = {}
        for path in candidates:
            class_id = jacoco_id(path)
            if class_id in ids:
                matching.setdefault(class_id, path)
            if matching.keys() == ids:
                break
        if len(ids) != 1 or matching.keys() != ids:
            incompatible.add(name)
        if matching:
            selected = next(iter(matching.values()))
        if len(ids) == 2 and matching.keys() == ids:
            first, second = matching.values()
            if "coverage-android" in first.parts and "coverage-desktop" in second.parts:
                variants[name] = (first, second)
    return selected


def stage_production_classes(
    root: Path,
    names: set[str],
    hits: dict[str, set[str]],
    destination: Path,
    missing: list[str],
    cli: Path | None = None,
    execution_data: Path | None = None,
) -> set[str]:
    roots = class_roots(root)
    if not roots:
        missing.append("Production class files: no class directories in coverage artifacts")
        return set()
    destination.mkdir(parents=True, exist_ok=True)
    incompatible = set()
    variants = {}
    for name in sorted(names):
        relative = Path(*name.split("/")).with_suffix(".class")
        candidates = [base / relative for base in roots if (base / relative).is_file()]
        if not candidates:
            missing.append(f"Production class file missing for JaCoCo class {name}")
            continue
        selected = select_production_class(name, candidates, hits.get(name, set()), incompatible, variants)
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(selected, target)
    if variants and cli and execution_data:
        incompatible.difference_update(merge_jacoco_variants(cli, execution_data, variants, missing))
    if incompatible:
        examples = ", ".join(sorted(incompatible)[:10])
        missing.append(f"{len(incompatible)} production classes have incompatible JaCoCo hit IDs: {examples}")
    return incompatible


def shared_ui_classes(reports: list[Path], sources: dict[str, Path],
                      owners: dict[str, Path] | None = None) -> set[str]:
    result = set()
    for report in reports:
        for cls in ET.parse(report).getroot().findall(".//class"):
            name = cls.attrib["name"]
            source = class_source(name, cls.get("sourcefilename", ""), sources, owners)
            if source and is_shared_ui(source):
                result.add(name)
    return result


def class_source(name: str, filename: str, sources: dict[str, Path],
                 owners: dict[str, Path] | None = None) -> Path | None:
    package, _, owner = name.rpartition("/")
    # Kotlin's inlined Compose classes report the library's LazyDsl.kt as
    # SourceFile. Their generated name still identifies the production owner.
    if "$$inlined$" in owner:
        if owners and name.split("$", 1)[0] in owners:
            return owners[name.split("$", 1)[0]]
        owner = owner.split("$", 1)[0].removesuffix("Kt")
        source = sources.get((package + "/" + owner + ".kt").lstrip("/"))
        if source is not None:
            return source
    return sources.get((package + "/" + filename).lstrip("/"))


def jacoco_source_owners(reports: list[tuple[str, Path]], sources: dict[str, Path],
                         missing: list[str]) -> dict[str, Path]:
    owners: dict[str, Path] = {}
    for group, report in reports:
        if group not in {"android", "gfvpn", "desktop"}:
            continue
        for cls in ET.parse(report).getroot().findall(".//class"):
            name = cls.attrib["name"]
            if "$" in name:
                continue
            source = sources.get((name.rpartition("/")[0] + "/" + cls.get("sourcefilename", "")).lstrip("/"))
            if source is not None:
                if name in owners and owners[name] != source:
                    missing.append(f"JaCoCo conflicting owner sources for {name}")
                owners[name] = source
    return owners


def routing_sources_in_report(report: Path) -> set[str]:
    return {
        (package.get("name", "") + "/" + source.attrib["name"]).lstrip("/")
        for package in ET.parse(report).getroot().findall(".//package")
        for source in package.findall("sourcefile") if source.find("line") is not None
    }


def verify_shared_routing_sources(reports: list[tuple[str, Path]], sources: dict[str, Path], missing: list[str]) -> None:
    expected = {key for key, path in sources.items()
                if "shared-routing-ui" in path.parts and "commonMain" in path.parts and has_executable_body(path)}
    for platform in ("android", "desktop"):
        present = set()
        for group, report in reports:
            if group != platform:
                continue
            present.update(routing_sources_in_report(report))
        absent = sorted(expected - present)
        if absent:
            missing.append(f"JaCoCo {platform}: missing shared routing UI sources: {absent[:10]}")


def stage_shared_ui(root: Path, names: set[str], hits: dict[str, set[str]],
                    platform: str, destination: Path, missing: list[str]) -> None:
    roots = [
        path for path in class_roots(root)
        if (path.relative_to(root).parts[0] == "coverage-android"
            if platform == "android" else path.relative_to(root).parts[0] == "coverage-desktop")
    ]
    destination.mkdir(parents=True, exist_ok=True)
    for name in sorted(names):
        relative = Path(name + ".class")
        candidates = [base / relative for base in roots if (base / relative).is_file()]
        ids = hits.get(name, set())
        matching = [path for path in candidates if jacoco_id(path) in ids]
        if ids and (len(ids) != 1 or not matching):
            missing.append(f"JaCoCo {platform}: incompatible shared UI IDs for {name}")
            continue
        if not candidates:
            continue  # Some compiler-generated classes exist on one platform only.
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(matching[0] if matching else candidates[0], target)


def filter_jacoco_sources(report: Path, sources: dict[str, Path], shared: bool, output: Path,
                          owners: dict[str, Path] | None = None) -> Path:
    tree = ET.parse(report)
    for package in tree.getroot().findall(".//package"):
        prefix = package.get("name", "")
        categories = defaultdict(set)
        for cls in package.findall("class"):
            source = class_source(cls.attrib["name"], cls.get("sourcefilename", ""), sources, owners)
            categories[cls.get("sourcefilename", "")].add(bool(source and is_shared_ui(source)))
        for node in list(package):
            if node.tag not in ("class", "sourcefile"):
                continue
            filename = node.get("sourcefilename", "") if node.tag == "class" else node.get("name", "")
            source = (class_source(node.attrib["name"], filename, sources, owners) if node.tag == "class"
                      else sources.get((prefix + "/" + filename).lstrip("/")))
            kinds = categories.get(filename, set()) if node.tag == "sourcefile" else set()
            if len(kinds) > 1:
                # Kotlin may emit a counterless SourceFile placeholder for inlined
                # library helpers from both owners (e.g. Comparisons.kt). Keep the
                # owning classes and their method counters; the empty node has no
                # line or branch to attribute. Populated mixed nodes still fail.
                if len(node) == 0:
                    package.remove(node)
                    continue
                raise ValueError(f"JaCoCo source has mixed platform ownership: {prefix}/{filename}")
            category = next(iter(kinds)) if kinds else bool(source and is_shared_ui(source))
            if category != shared:
                package.remove(node)
    tree.write(output, encoding="utf-8", xml_declaration=True)
    return output


def source_roots(repo: Path) -> list[Path]:
    roots = set()
    for base in repo.iterdir():
        if not base.is_dir() or base.name == "buildSrc":
            continue
        source_sets = ("src/main/java", "src/main/kotlin", "src/commonMain/kotlin", "src/jvmMain/kotlin")
        # Desktop acceptance packages are built with desktopPackageSmokes=true.
        # Their installed probes and the code they exercise both stay in the 95% gate.
        if base.name == "desktop":
            source_sets += ("src/smoke/kotlin",)
        for source_set in source_sets:
            path = base / source_set
            if path.is_dir():
                roots.add(path)
    return sorted(roots)


def production_sources(repo: Path, missing: list[str]) -> dict[str, Path]:
    """JaCoCo keys use declared packages, not necessarily source-tree paths."""
    sources = {}
    for base in source_roots(repo):
        for path in base.rglob("*"):
            if path.suffix not in {".kt", ".java"} or not path.is_file():
                continue
            text = path.read_text(encoding="utf-8-sig")
            package = re.search(r"^\s*package\s+([\w.]+)", text, re.MULTILINE)
            prefix = package[1].replace(".", "/") + "/" if package else ""
            key = prefix + path.name
            if key in sources and sources[key] != path:
                missing.append(f"Ambiguous JaCoCo source {key}: {sources[key]} and {path}")
            sources[key] = path
    return sources


def has_executable_body(path: Path) -> bool:
    # Only a fallback for sources absent from the report. Do not infer executable
    # lines from an interface signature, type alias, comment or literal constant.
    text = re.sub(
        r'(?s)/\*.*?\*/|//[^\n]*|""".*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'',
        '""', path.read_text(encoding="utf-8-sig"),
    )
    if path.suffix == ".java":
        return bool(re.search(r"\)\s*(?:throws\s+[\w.,\s]+)?\{|\bstatic\s*\{", text))
    return bool(re.search(
        r"\b(?:fun\s+[^;{}()]+|constructor|get|set)\s*\([^{};]*?\)"
        r"\s*(?::\s*[^\n={};]+)?\s*[={]|\binit\s*\{|\bdata\s+class\b"
        r"|\b(?:val|var)\s+\w+[^\n;=]*=\s*[\w.]+\s*\(",
        text,
    ))


def verify_production_sources(sources: dict[str, Path], report: Path, missing: list[str],
                              extra: tuple[Path, ...] = ()) -> None:
    reported = {
        f"{package.get('name', '')}/{source.attrib['name']}".lstrip("/")
        for path in (report, *extra)
        for package in ET.parse(path).getroot().findall(".//package") for source in package.findall("sourcefile")
        if source.find("line") is not None
    }
    for key in sorted(sources.keys() - reported):
        if has_executable_body(sources[key]):
            missing.append(f"JaCoCo missing executable production source: {sources[key]}")


def collect_variant_methods(report: Path, index: int, duplicates: dict, sources: dict,
                            owners: dict | None, inventories: dict, shared_variants: set,
                            missing: list[str]) -> None:
    for cls in ET.parse(report).getroot().findall(".//class"):
        name = cls.attrib["name"]
        source = class_source(name, cls.get("sourcefilename", ""), sources, owners)
        if source is None:
            continue
        relative = Path(name + ".class")
        if is_shared_ui(source):
            shared_variants.add(relative)
        if relative not in duplicates:
            missing.append(f"JaCoCo variant class has unexpected internal name: {name}")
            continue
        inventories.setdefault(relative, {})[index] = {(key, total) for key, (_, total) in method_metrics(cls)}


def compare_variant_pair(relative: Path, paths: list[Path], variants: dict, shared_variants: set,
                         first: int, second: int, missing: list[str]) -> None:
    platforms = [{part for part in path.parts if part in {"coverage-android", "coverage-desktop"}}
                 for path in (paths[first], paths[second])]
    if relative in shared_variants and platforms in (
        [{"coverage-android"}, {"coverage-desktop"}],
        [{"coverage-desktop"}, {"coverage-android"}],
    ):
        return
    mismatch = variants.get(first, set()) ^ variants.get(second, set())
    if mismatch:
        detail = min(map(str, mismatch))
        missing.append(f"JaCoCo inconsistent production methods across variants: {detail}")


def compare_variant_methods(duplicates: dict, inventories: dict, shared_variants: set,
                            missing: list[str]) -> None:
    for relative, variants in inventories.items():
        paths = duplicates[relative]
        for first in range(len(paths)):
            for second in range(first + 1, len(paths)):
                compare_variant_pair(relative, paths, variants, shared_variants, first, second, missing)


def verify_variant_methods(
    duplicates: dict[Path, list[Path]], sources: dict[str, Path], cli: Path,
    execution: Path, work: Path, missing: list[str], owners: dict[str, Path] | None = None,
) -> None:
    inventories = {}
    shared_variants = set()
    for index in range(max(map(len, duplicates.values()), default=0)):
        directory = work / f"variant-{index}"
        for relative, variants in duplicates.items():
            if index < len(variants):
                target = directory / relative
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(variants[index], target)
        report = create_merged_jacoco_report(cli, execution, directory, [], work / f"variant-{index}.xml", missing)
        if report is None:
            missing.append(f"JaCoCo variant {index} method inventory unavailable")
            continue
        collect_variant_methods(report, index, duplicates, sources, owners, inventories, shared_variants, missing)
    compare_variant_methods(duplicates, inventories, shared_variants, missing)


def is_shared_ui(source: Path) -> bool:
    return bool({"shared-ui", "shared-routing-ui"}.intersection(source.parts))


def stage_unreported_classes(root: Path, known: set[str], directory: Path) -> dict:
    first = {}
    duplicates = {}
    for base in class_roots(root):
        for path in base.rglob("*.class"):
            relative = path.relative_to(base)
            original = first.setdefault(relative, path)
            if original != path and original.read_bytes() != path.read_bytes():
                duplicates.setdefault(relative, [original]).append(path)
            if relative.with_suffix("").as_posix() in known:
                continue
            target = directory / relative
            if not target.exists():
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(path, target)
    return duplicates


def additional_production_classes(
    root: Path, sources: dict[str, Path], known: set[str], cli: Path,
    execution: Path, work: Path, missing: list[str], owners: dict[str, Path] | None = None,
) -> set[str]:
    # XML filters can hide authored bytecode (including Kotlin interface bodies).
    # Let JaCoCo itself filter synthetic bridges. Inspect each class name once,
    # irrespective of whether any of its probes ran. Staging later validates IDs
    # across all platform variants before the single merged report is generated.
    directory = work / "unreported"
    duplicates = stage_unreported_classes(root, known, directory)
    verify_variant_methods(duplicates, sources, cli, execution, work, missing, owners)
    if not directory.exists():
        return set()
    report = create_merged_jacoco_report(cli, execution, directory, [], work / "unreported.xml", missing)
    if report is None:
        missing.append("JaCoCo production class inventory unavailable")
        return set()
    recovered = set()
    primary = {cls.attrib["name"] for cls in ET.parse(report).getroot().findall(".//class")}
    inventories = [report, *sorted(work.glob("variant-*.xml"))]
    for node in (node for inventory in inventories for node in ET.parse(inventory).getroot().findall(".//class")):
        name = node.attrib["name"]
        source = class_source(name, node.get("sourcefilename", ""), sources, owners)
        if source is None or name in known:
            continue
        if not is_shared_ui(source) and name not in primary:
            continue
        if any(c.get("type") in {"LINE", "BRANCH"} and int(c.get("covered")) + int(c.get("missed"))
               for c in node.findall("counter")):
            print(f"JaCoCo additional production class: {name} ({source})")
            recovered.add(name)
    return recovered


def create_merged_jacoco_report(
    cli: Path,
    execution_data: Path,
    classes_dir: Path,
    sources: list[Path],
    destination: Path,
    missing: list[str],
) -> Path | None:
    args = ["report", str(execution_data), "--classfiles", str(classes_dir)]
    for source in sources:
        args.extend(("--sourcefiles", str(source)))
    args.extend(("--name", "Whole repository merged JaCoCo", "--xml", str(destination)))
    try:
        run_cli(cli, *args)
    except (subprocess.CalledProcessError, OSError) as exc:
        missing.append(f"Merged JaCoCo XML could not be generated: {exc}")
        return None
    return destination if destination.is_file() else None


def add_jacoco_lines(report: Path, lines: dict, branches: dict, namespace: str = "") -> None:
    root = ET.parse(report).getroot()
    for package in root.findall("./package"):
        package_name = package.attrib.get("name", "")
        for sourcefile in package.findall("./sourcefile"):
            source = f"{package_name}/{sourcefile.attrib['name']}".lstrip("/")
            if namespace:
                source = f"{namespace}/{source}"
            for line in sourcefile.findall("./line"):
                number = int(line.attrib["nr"])
                key = (source, number)
                lines[key].append(int(line.attrib.get("ci", "0")) > 0)
                total = int(line.attrib.get("cb", "0")) + int(line.attrib.get("mb", "0"))
                covered = int(line.attrib.get("cb", "0"))
                if total:
                    branches[key].append((covered, total))


def helper_marker(path: str) -> bytes:
    return f"@@OZERO_HELPER_{Path(path).name.split('.', 1)[0].upper().replace('-', '_')}@@\n".encode()


def helper_mapping(repo: Path) -> dict[int, tuple[str, int]]:
    pending = {helper_marker(path): path for path in (*CORE_PARTS, *PYTHON_MODULES)}
    assembled = []
    mapping = {}

    def expand(source: str) -> None:
        for number, line in enumerate((repo / source).read_bytes().splitlines(keepends=True), 1):
            nested = pending.get(line)
            if nested is None or (nested in CORE_PARTS and source != CORE):
                if b"@@OZERO_HELPER_" in line:
                    raise ValueError(f"unexpected helper marker at {source}:{number}")
                mapping[len(assembled) + 1] = (source, number)
                assembled.append(line)
                continue
            del pending[line]
            if nested in CORE_PARTS:
                expand(nested)
            else:
                for index, content in enumerate((repo / nested).read_bytes().splitlines(keepends=True), 1):
                    mapping[len(assembled) + 1] = (nested, index)
                    assembled.append(content)
            assembled.extend((b"\n", b"\n"))

    expand(CORE)
    if pending or b"".join(assembled) != (repo / HELPER).read_bytes():
        raise ValueError("generated helper does not match its sources")
    return mapping


def python_source(filename: str) -> str:
    for source in (HELPER, *PYTHON_MODULES, POLICY_PROBE):
        if Path(filename.replace("\\", "/")).match(source):
            return source
    raise ValueError(f"unexpected Python coverage path {filename}")


def unique_fields(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"duplicate JSON key {key}")
        result[key] = value
    return result


def python_arcs(details: dict, statements: dict) -> dict:
    arcs = defaultdict(dict)
    for field, covered in (("executed_branches", True), ("missing_branches", False)):
        for start, end in details[field]:
            if type(start) is not int or type(end) is not int:
                raise ValueError(f"invalid Python branch coordinates {start}->{end}")
            if start not in statements or end in arcs[start] or not end:
                raise ValueError(f"invalid or duplicate Python branch {start}->{end}")
            arcs[start][end] = covered
    return arcs


def python_statements(node, source: str, details: dict):
    statements = {}
    for line in node.findall("./lines/line"):
        number = int(line.attrib["number"])
        if number <= 0 or number in statements:
            raise ValueError(f"invalid or duplicate XML line {source}:{number}")
        statements[number] = line.attrib
    executed = set(details["executed_lines"])
    missed = set(details["missing_lines"])
    arcs = python_arcs(details, statements)
    summary = details["summary"]
    if len(executed) != len(details["executed_lines"]) or len(missed) != len(details["missing_lines"]):
        raise ValueError(f"duplicate Python line numbers in {source}")
    if not statements or missed != statements.keys() - executed or len(statements) != summary["num_statements"]:
        raise ValueError(f"inconsistent Python statements in {source}")
    if len(missed) != summary["missing_lines"] or len(statements) - len(missed) != summary["covered_lines"]:
        raise ValueError(f"inconsistent Python line totals in {source}")
    if (
        sum(map(len, arcs.values())) != summary["num_branches"]
        or len(details["executed_branches"]) != summary["covered_branches"]
        or len(details["missing_branches"]) != summary["missing_branches"]
    ):
        raise ValueError(f"inconsistent Python branch total in {source}")
    return statements, executed, arcs


def merge_python_statement(source: str, number: int, attrs: dict, hit: bool, outcomes: dict,
                           mapping: dict, canonical: dict, seen: dict) -> None:
    fraction = re.search(r"\((\d+)/(\d+)\)", attrs.get("condition-coverage", ""))
    counts = tuple(map(int, fraction.groups())) if fraction else (0, 0)
    if int(attrs["hits"]) != hit or counts != (sum(outcomes.values()), len(outcomes)):
        raise ValueError(f"XML and JSON disagree at {source}:{number}")
    if source == HELPER:
        key = mapping[number]
        normalized = {}
        for end, covered in outcomes.items():
            destination, index = mapping[abs(end)]
            if destination != key[0]:
                raise ValueError(f"cross-source Python branch {number}->{end}")
            normalized[index if end > 0 else -index] = covered
        outcomes = normalized
    else:
        key = (source, number)
    if key in canonical:
        previous_hit, previous = canonical[key]
        if previous.keys() != outcomes.keys():
            raise ValueError(f"incompatible Python branches at {key}")
        hit |= previous_hit
        outcomes = {end: value or previous[end] for end, value in outcomes.items()}
    canonical[key] = hit, outcomes
    seen[source].add(key)


def python_report_files(report: Path) -> dict:
    payload = json.loads(report.with_suffix(".json").read_text(), object_pairs_hook=unique_fields)
    if payload["meta"]["branch_coverage"] is not True:
        raise ValueError("Python branch coverage disabled")
    files = {}
    for path, details in payload["files"].items():
        source = python_source(path)
        if source in files:
            raise ValueError(f"duplicate JSON source {source}")
        files[source] = details
    return files


def collect_python_statements(report: Path, files: dict, mapping: dict):
    canonical = {}
    seen = defaultdict(set)
    for node in ET.parse(report).findall(".//class"):
        source = python_source(node.attrib["filename"])
        details = files.pop(source)
        statements, executed, arcs = python_statements(node, source, details)
        for number, attrs in statements.items():
            merge_python_statement(source, number, attrs, number in executed, arcs[number], mapping, canonical, seen)
    return canonical, seen


def verify_python_statements(files: dict, canonical: dict, seen: dict) -> None:
    if files or set(seen) != {HELPER, *PYTHON_MODULES, POLICY_PROBE}:
        raise ValueError("incomplete Python coverage files")
    for key in canonical:
        if key[0] == POLICY_PROBE:
            continue
        if key not in seen[HELPER] or (key[0] not in CORE_SOURCES and key not in seen[key[0]]):
            raise ValueError(f"generated and direct Python statements disagree at {key}")


def add_python_lines(report: Path, lines: dict, branches: dict) -> set[str]:
    mapping = helper_mapping(Path.cwd())
    files = python_report_files(report)
    canonical, seen = collect_python_statements(report, files, mapping)
    verify_python_statements(files, canonical, seen)
    for key, (hit, outcomes) in canonical.items():
        lines[key].append(hit)
        if outcomes:
            branches[key].append((sum(outcomes.values()), len(outcomes)))
    return {source for source, _ in canonical}


def add_go_lines(report: Path, lines: dict, branches: dict) -> None:
    add_decision_lines(report, lines, branches, "Go", GO_TARGETS, ({"true", "false"}, {"case"}))


def add_powershell_lines(report: Path, lines: dict, branches: dict) -> None:
    outcomes = ({"condition:true", "condition:false"}, {"foreach:item", "foreach:complete"})
    add_decision_lines(report, lines, branches, "PowerShell", POWERSHELL_TARGETS, outcomes)


def collect_decision_file(item: dict, language: str, valid_outcomes, hits: dict, counts: dict) -> None:
    pattern = r"([1-9][0-9]*):([1-9][0-9]*):(.+)"
    source = item["path"]
    size = len(Path(source).read_bytes().splitlines())
    if not item["lines"] or not item["branches"]:
        raise ValueError(f"empty {language} coverage for {source}")
    for number, hit in item["lines"].items():
        if not re.fullmatch(r"[1-9][0-9]*", number) or int(number) > size or type(hit) is not bool:
            raise ValueError(f"invalid {language} line {source}:{number}")
        hits[source, int(number)] = hit
    decisions = defaultdict(set)
    for label, hit in item["branches"].items():
        match = re.fullmatch(pattern, label)
        if not match or int(match[1]) > size or type(hit) is not bool:
            raise ValueError(f"invalid {language} branch {source}:{label}")
        decisions[match[1], match[2]].add(match[3])
        counts[source, int(match[1])].append(hit)
    if any(outcomes not in valid_outcomes for outcomes in decisions.values()):
        raise ValueError(f"incomplete {language} branch pair in {source}")


def add_decision_lines(report: Path, lines: dict, branches: dict, language: str, targets, valid_outcomes) -> None:
    data = json.loads(report.read_text(), object_pairs_hook=unique_fields)
    if language == "Go" and data.get("complete") is not True:
        raise ValueError("incomplete Go coverage report")
    pending = set(targets)
    hits = {}
    counts = defaultdict(list)
    for item in data["files"]:
        source = item["path"]
        if source not in pending:
            raise ValueError(f"duplicate or unknown {language} file {source}")
        pending.remove(source)
        collect_decision_file(item, language, valid_outcomes, hits, counts)
    if pending:
        raise ValueError(f"missing {language} files: " + ", ".join(sorted(pending)))
    for key, hit in hits.items():
        lines[key].append(hit)
    for key, outcomes in counts.items():
        branches[key].append((sum(outcomes), len(outcomes)))


def gcov_hit(count: int) -> bool:
    if type(count) is not int or count < 0:
        raise ValueError(f"invalid gcov count {count!r}")
    return count > 0


def collect_gcov_file(source_file: dict, source: str, hits: dict, functions: dict) -> None:
    size = len(Path(source).read_bytes().splitlines())
    for item in source_file["lines"]:
        number = item["line_number"]
        if type(number) is not int or not 1 <= number <= size:
            raise ValueError(f"invalid line number in {source}")
        key = (source, number)
        hits[key] = gcov_hit(item["count"]) or hits.get(key, False)
        function = (key, item["function_name"])
        outcomes = item["branches"]
        layout = [
            (b["fallthrough"], b["throw"], b.get("source_block_id"), b.get("destination_block_id"))
            for b in outcomes
        ]
        previous, seen = functions.setdefault(function, (layout, [False] * len(layout)))
        if previous != layout:
            raise ValueError(f"incompatible gcov branches for {function}")
        for index, outcome in enumerate(outcomes):
            seen[index] |= gcov_hit(outcome["count"])


def add_gcov_lines(reports: list[Path], lines: dict, branches: dict, targets: set[str]) -> set[str]:
    hits = {}
    functions = {}
    for report in reports:
        with gzip.open(report, "rt", encoding="utf-8") as stream:
            data = json.load(stream, object_pairs_hook=unique_fields)
        for source_file in data["files"]:
            path = os.path.normpath(source_file["file"].replace("\\", "/"))
            source = next((name for name in targets if path == name or path.endswith("/" + name)), None)
            if source is None:
                continue
            collect_gcov_file(source_file, source, hits, functions)

    for key, hit in hits.items():
        lines[key].append(hit)
    for (key, _), (_, seen) in functions.items():
        if seen:
            branches[key].append((sum(seen), len(seen)))
    return {source for source, _ in hits}


def add_native_reports(group: str, reports: list[Path], lines: dict, branches: dict) -> set[str]:
    if group == "native":
        required = targets = set(NATIVE_TARGETS)
    else:
        root = FPTN_ROOTS[group]
        targets = {str(path) for path in root.rglob("*") if path.suffix in {".cpp", ".h"}}
        headers = FPTN_INLINE_HEADERS if group == "fptn-android" else FPTN_DESKTOP_INLINE_HEADERS
        required = {path for path in targets if path.endswith(".cpp") or Path(path).name in headers}
    measured = add_gcov_lines(reports, lines, branches, targets)
    if not required or required - measured:
        raise ValueError("missing gcov lines for " + ", ".join(sorted(required - measured)))
    expected_branches = {path for path in required if not path.endswith("/wrapper_websocket_client.h")}
    absent = expected_branches - {path for path, _ in branches}
    if absent:
        raise ValueError("missing gcov branch data for " + ", ".join(sorted(absent)))
    return measured


def print_target(label: str, sources, lines: dict, branches: dict) -> None:
    hits = [any(values) for (source, _), values in lines.items() if source in sources]
    counts = [pair for (source, _), values in branches.items() if source in sources for pair in values]
    covered = sum(hit for hit, _ in counts)
    total = sum(size for _, size in counts)
    print(f"Measured target {label}: lines {sum(hits)}/{len(hits)}, branches {covered}/{total}")


def classify_reports(root: Path, reports: list[tuple[str, Path]], missing: list[str]):
    all_classes = set()
    grouped_classes: dict[str, set[str]] = defaultdict(set)
    covered_classes: dict[str, set[str]] = defaultdict(set)
    python_report: Path | None = None
    go_report = None
    powershell_report = None
    native_reports: dict[str, list[Path]] = defaultdict(list)
    for group, report in reports:
        if group == "python":
            python_report = report
        elif group == "go":
            go_report = report
        elif group == "powershell":
            powershell_report = report
        elif group == "native" or group in FPTN_ROOTS:
            native_reports[group].append(report)
        else:
            classes, measured, covered = jacoco_classes(report)
            if not measured:
                missing.append(f"JaCoCo report has no measured production classes: {report.relative_to(root)}")
            all_classes.update(classes)
            grouped_classes[group].update(measured)
            covered_classes[group].update(covered)
    return all_classes, grouped_classes, covered_classes, python_report, go_report, powershell_report, native_reports


def prepare_jacoco_inputs(root: Path, cli: Path, work: Path, grouped_classes: dict, missing: list[str]):
    android_exec = merge_exec_group(
        cli,
        exec_files(root, "coverage-android"),
        work / "android.exec",
        "Android",
        missing,
    )
    gfvpn_exec = merge_exec_group(
        cli,
        exec_files(root, "coverage-gfvpn"),
        work / "gfvpn.exec",
        "GFVPN",
        missing,
    )
    desktop_files = exec_files(root, "coverage-desktop")
    desktop_exec = merge_exec_group(cli, desktop_files, work / "desktop.exec", "Desktop", missing)
    inputs = {
        "android": [("Android", android_exec, grouped_classes["android"])],
        "gfvpn": [("GFVPN", gfvpn_exec, grouped_classes["gfvpn"])],
        "desktop": [],
    }
    desktop_root = root / "coverage-desktop"
    linux = desktop_root / "desktop/build/jacoco/test.exec"
    if linux not in desktop_files:
        missing.append("Linux Desktop: missing test.exec")
    for path in desktop_files:
        inputs["desktop"].append((str(path.relative_to(desktop_root)), path, grouped_classes["desktop"]))
    return android_exec, gfvpn_exec, desktop_exec, inputs


def collect_jacoco_hits(root: Path, repo: Path, cli: Path, work: Path, reports: list, missing: list[str],
                        all_classes: set, grouped_classes: dict, covered_classes: dict,
                        android_exec: Path | None, inputs: dict):
    hits = defaultdict(set)
    platform_hits = {"android": defaultdict(set), "desktop": defaultdict(set)}
    raw = defaultdict(set)
    sources = production_sources(repo, missing)
    owners = jacoco_source_owners(reports, sources, missing)
    verify_shared_routing_sources(reports, sources, missing)
    measured_classes = set().union(*grouped_classes.values())
    if android_exec is not None:
        additional = additional_production_classes(
            root, sources, all_classes, cli, android_exec, work, missing, owners
        )
        all_classes.update(additional)
        measured_classes.update(additional)
    for group, files in inputs.items():
        group_hits = production_hits(
            cli, files, missing, root=root, raw=raw, measured=measured_classes
        )
        absent = covered_classes[group].difference(group_hits)
        if absent:
            missing.append(f"JaCoCo {group}: no raw hits for {len(absent)} covered classes, e.g. {min(absent)}")
        for name, ids in group_hits.items():
            hits[name].update(ids)
            platform_hits["desktop" if group == "desktop" else "android"][name].update(ids)
    return hits, platform_hits, raw, sources, owners, measured_classes


def merge_jacoco_inputs(cli: Path, work: Path, executions: tuple, missing: list[str],
                        measured_classes: set, raw: dict):
    execs = [path for path in executions if path is not None]
    merged_exec = None
    if len(execs) == 3:
        merged_exec = work / "merged.exec"
        try:
            run_cli(cli, "merge", *(str(path) for path in execs), "--destfile", str(merged_exec))
        except (subprocess.CalledProcessError, OSError) as exc:
            missing.append(f"All JaCoCo execution data could not be merged: {exc}")
            merged_exec = None

    if merged_exec is not None:
        merged_ids = exec_class_ids(cli, merged_exec, missing, "merged")
        for name in measured_classes:
            ids = merged_ids.get(name, set())
            if raw.get(name, set()) != ids:
                missing.append(f"JaCoCo merged execution IDs differ from raw inputs for {name}")
    return merged_exec


def produce_jacoco_reports(root: Path, repo: Path, cli: Path, work: Path, reports: list, missing: list[str],
                           all_classes: set, grouped_classes: dict, hits: dict, platform_hits: dict,
                           sources: dict, owners: dict, merged_exec: Path | None,
                           android_exec: Path | None, desktop_exec: Path | None):
    inventories = [path for group, path in reports if group in grouped_classes]
    inventories.extend(path for path in (work / "unreported.xml", *work.glob("variant-*.xml")) if path.is_file())
    shared = shared_ui_classes(inventories, sources, owners) & all_classes
    incompatible = stage_production_classes(
        root, all_classes - shared, hits, work / "classes", missing, cli, merged_exec
    )
    shared_reports = []
    for platform, execution in (("android", android_exec), ("desktop", desktop_exec)):
        if execution is None or not shared:
            continue
        directory = work / f"shared-{platform}"
        stage_shared_ui(root, shared, platform_hits[platform], platform, directory, missing)
        report = create_merged_jacoco_report(
            cli, execution, directory, source_roots(repo), work / f"shared-{platform}.xml", missing
        )
        if report is None:
            missing.append(f"JaCoCo {platform}: shared UI report missing")
        else:
            shared_reports.append((platform, report))
    reported_shared = set().union(*(jacoco_classes(path)[0] for _, path in shared_reports))
    if reported_shared != shared:
        missing.append(f"JaCoCo shared UI class inventory mismatch: missing {sorted(shared - reported_shared)[:10]}, "
                       f"unexpected {sorted(reported_shared - shared)[:10]}")
    jacoco_xml = None
    if merged_exec is not None:
        jacoco_xml = create_merged_jacoco_report(
            cli,
            merged_exec,
            work / "classes",
            source_roots(repo),
            work / "merged-jacoco.xml",
            missing,
        )
    if jacoco_xml is None:
        missing.append("Whole-repository JaCoCo XML missing")
    elif (reported := jacoco_classes(jacoco_xml)[0]) != all_classes - shared:
        absent = sorted((all_classes - shared) - reported)
        missing.append(
            f"Merged JaCoCo report omitted {len(absent)} production classes from source reports"
        )
    return incompatible, jacoco_xml, shared_reports


def reconcile_jacoco_reports(jacoco_xml: Path | None, shared_reports: list, reports: list, grouped_classes: dict,
                             sources: dict, owners: dict, work: Path, missing: list[str],
                             line_hits: dict, branch_counts: dict) -> None:
    if jacoco_xml:
        verify_production_sources(sources, jacoco_xml, missing, tuple(path for _, path in shared_reports))
        original_reports = [(group, path) for group, path in reports if group in grouped_classes]
        base_reports = [filter_jacoco_sources(path, sources, False, work / f"base-input-{index}.xml", owners)
                        for index, (_, path) in enumerate(original_reports)]
        verify_jacoco_reports(base_reports, jacoco_xml, missing)
        for platform, report in shared_reports:
            inputs = [
                filter_jacoco_sources(path, sources, True, work / f"{platform}-input-{index}.xml", owners)
                for index, (group, path) in enumerate(original_reports)
                if (group == "desktop") == (platform == "desktop")
            ]
            verify_jacoco_reports(inputs, report, missing)
            add_jacoco_lines(report, line_hits, branch_counts, namespace=platform)
        add_jacoco_lines(jacoco_xml, line_hits, branch_counts)


def reconcile_other_reports(python_report: Path | None, go_report: Path | None, powershell_report: Path | None,
                            native_reports: dict, missing: list[str], line_hits: dict, branch_counts: dict) -> None:
    python_measured: set[str] = set()
    if python_report:
        try:
            python_measured = add_python_lines(python_report, line_hits, branch_counts)
        except (OSError, ValueError, KeyError, TypeError, AttributeError, ET.ParseError) as exc:
            missing.append(f"Python coverage could not be reconciled: {exc}")
    missing_python = sorted(set(PYTHON_TARGETS) - python_measured)
    if missing_python:
        missing.append("Python source files without validated coverage: " + ", ".join(missing_python))
    else:
        print_target("Python (deduplicated)", python_measured, line_hits, branch_counts)

    if go_report:
        try:
            add_go_lines(go_report, line_hits, branch_counts)
            print_target("Go", GO_TARGETS, line_hits, branch_counts)
        except (OSError, ValueError, KeyError, TypeError, AttributeError) as exc:
            missing.append(f"Go coverage could not be reconciled: {exc}")

    if powershell_report:
        try:
            add_powershell_lines(powershell_report, line_hits, branch_counts)
            print_target("PowerShell", POWERSHELL_TARGETS, line_hits, branch_counts)
        except (OSError, ValueError, KeyError, TypeError, AttributeError) as exc:
            missing.append(f"PowerShell coverage could not be reconciled: {exc}")

    for group, files in native_reports.items():
        try:
            sources = add_native_reports(group, files, line_hits, branch_counts)
            label = "ByeDPI C" if group == "native" else f"{group} C++"
            print_target(label, sources, line_hits, branch_counts)
        except (OSError, EOFError, ValueError, KeyError, TypeError, AttributeError) as exc:
            missing.append(f"{group} coverage could not be reconciled: {exc}")


def print_coverage_summary(root: Path, origin: tuple[str, str] | None, reports: list, missing: list[str],
                           incompatible: set, line_hits: dict, branch_counts: dict) -> int:
    print("WHOLE-REPOSITORY COVERAGE")
    print(f"Measured run ID: {origin[0] if origin else 'unverified'}")
    print(f"Measured SHA: {origin[1] if origin else 'unverified'}")
    print(f"Reports discovered: {len(reports)}")
    print("Measured report groups:")
    for group, report in reports:
        print(f"  {group}: {report.relative_to(root)}")
    print("Unmeasured production targets:")
    print("  none" if not missing else "  see missing targets below")
    print("Explicit exclusions:")
    for item in EXCLUSIONS:
        print(f"  {item}")

    if missing:
        print("Status: INCOMPLETE — no whole-repository percentages or 95% claim")
        for item in missing:
            print(f"  Missing/ambiguous: {item}")
        if incompatible:
            for name in sorted(incompatible)[:20]:
                print(f"  Incompatible production class: {name}")
        return 1

    return check_totals(line_hits, branch_counts)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--android-shards", action="store_true")
    parser.add_argument("artifact_root", type=Path)
    parser.add_argument("--jacoco-cli", type=Path, required=True)
    args = parser.parse_args()
    root = args.artifact_root
    repo = Path.cwd()
    shard_missing = []
    if args.android_shards:
        if __package__:
            from .android_shards import assemble
        else:
            from android_shards import assemble
        assemble(root, (os.environ.get("GITHUB_RUN_ID", ""), os.environ.get("GITHUB_SHA", "")), shard_missing)
    reports, missing = collect_reports(root)
    missing.extend(shard_missing)
    expected = None
    if "GITHUB_RUN_ID" in os.environ or "GITHUB_SHA" in os.environ:
        expected = (os.environ.get("GITHUB_RUN_ID", ""), os.environ.get("GITHUB_SHA", ""))
    origin = verify_origins(root, missing, expected)
    verify_execution_inventory(root, missing)
    verify_installed_execution_receipt(root, origin, missing)
    (all_classes, grouped_classes, covered_classes, python_report, go_report,
     powershell_report, native_reports) = classify_reports(root, reports, missing)
    temporary = tempfile.TemporaryDirectory(prefix="whole-repo-coverage-")
    work = Path(temporary.name)
    android_exec, gfvpn_exec, desktop_exec, inputs = prepare_jacoco_inputs(
        root, args.jacoco_cli, work, grouped_classes, missing
    )
    hits, platform_hits, raw, sources, owners, measured_classes = collect_jacoco_hits(
        root, repo, args.jacoco_cli, work, reports, missing, all_classes, grouped_classes,
        covered_classes, android_exec, inputs
    )
    merged_exec = merge_jacoco_inputs(
        args.jacoco_cli, work, (android_exec, gfvpn_exec, desktop_exec), missing, measured_classes, raw
    )
    incompatible, jacoco_xml, shared_reports = produce_jacoco_reports(
        root, repo, args.jacoco_cli, work, reports, missing, all_classes, grouped_classes,
        hits, platform_hits, sources, owners, merged_exec, android_exec, desktop_exec
    )
    line_hits: dict[tuple[str, int], list[bool]] = defaultdict(list)
    branch_counts: dict[tuple[str, int], list[tuple[int, int]]] = defaultdict(list)
    reconcile_jacoco_reports(jacoco_xml, shared_reports, reports, grouped_classes, sources, owners,
                             work, missing, line_hits, branch_counts)
    temporary.cleanup()
    reconcile_other_reports(python_report, go_report, powershell_report, native_reports,
                            missing, line_hits, branch_counts)
    return print_coverage_summary(root, origin, reports, missing, incompatible, line_hits, branch_counts)


def check_totals(line_hits: dict, branch_counts: dict) -> int:
    total_lines = len(line_hits)
    covered_lines = sum(any(hits) for hits in line_hits.values())
    total_branches = sum(sum(total for _, total in values) for values in branch_counts.values())
    covered_branches = sum(sum(covered for covered, _ in values) for values in branch_counts.values())
    if not total_lines or not total_branches:
        print("Status: INCOMPLETE — empty line or branch denominator")
        return 1
    line_pct = (10000 * covered_lines // total_lines) / 100
    branch_pct = (10000 * covered_branches // total_branches) / 100
    print(f"Whole-repository lines: {covered_lines}/{total_lines} ({line_pct:.2f}%)")
    print(f"Whole-repository branches: {covered_branches}/{total_branches} ({branch_pct:.2f}%)")
    if covered_lines * 100 < total_lines * 95 or covered_branches * 100 < total_branches * 95:
        print("Status: FAILED — whole-repository lines and branches must each reach 95%")
        return 1
    print("Status: PASSED — whole-repository lines and branches each reach 95%")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
