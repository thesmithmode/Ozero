"""Stage Android coverage from the CI test jobs without rerunning tests."""
from pathlib import Path
import os
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

# Each production module has exactly one producer. GFVPN is published separately.
JOBS = {
    "test-buildsrc": ("buildSrc",),
    "test-app": ("app",),
    "test-common-vpn": ("common-vpn",),
    "test-engine-warp": ("engine-warp",),
    "test-engine-urnetwork": ("engine-urnetwork",),
    "test-engine-byedpi": ("engine-byedpi",),
    "test-engine-fptn": ("engine-fptn", "engine-opera"),
    "test-core-modules": ("core-storage", "core-backup", "engines-core", "common-dns",
                          "common-crypto", "common-net"),
    "test-engine-singbox": ("engine-singbox",),
    "test-singbox-process": ("singbox-process",),
    "test-singbox-core": ("singbox-core",),
    "test-singbox-fmt": ("singbox-fmt",),
    "test-singbox-config": ("singbox-config",),
    "test-singbox-room": ("singbox-room",),
    "test-singbox-subscription": ("singbox-subscription",),
    "test-shared-warp-settings": ("shared-warp-settings",),
    "test-engine-masque": ("engine-masque",),
}
REPORT_FILES = {
    "build/reports/jacoco": "jacocoTestReport.xml",
    "build/test-results": "TEST-*.xml",
}
STAGED_PATHS = (
    "build/reports/jacoco", "build/jacoco",
    "build/intermediates/javac/**/classes",
    "build/intermediates/classes/debug/transformDebugClassesWithAsm/dirs",
    "build/tmp/kotlin-classes/debug", "build/classes/kotlin/main",
    "build/classes/java/main", "build/test-results",
)


def regular_tree(path: Path) -> bool:
    if path.is_symlink() or not path.is_dir():
        return False
    return all(not child.is_symlink() and (child.is_file() or child.is_dir())
               for child in path.rglob("*"))


def origin_matches(path: Path, expected: tuple[str, str]) -> bool:
    marker = path / "coverage-origin.txt"
    if path.is_symlink() or marker.is_symlink() or not marker.is_file() or not all(expected):
        return False
    try:
        return marker.read_bytes().strip() == " ".join(expected).encode()
    except OSError:
        return False


def copy_reports(path: Path, pattern: str, destination: Path) -> None:
    for report in path.rglob(REPORT_FILES[pattern]):
        if report.is_file():
            (destination / report).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(report, destination / report)


def stage(job: str, destination: Path) -> None:
    modules = ("engine-gfvpn",) if job == "gfvpn" else JOBS[job]
    origin = (os.environ["GITHUB_RUN_ID"], os.environ["GITHUB_SHA"])
    if not all(origin) or destination.exists():
        raise ValueError("Missing origin or existing staging directory")
    destination.mkdir(parents=True)
    for module in modules:
        source = Path(module)
        reports = list((source / "build/reports/jacoco").rglob("jacocoTestReport.xml"))
        test = "test" if module in ("buildSrc", "shared-warp-settings") else "testDebugUnitTest"
        execution = source / f"build/jacoco/{test}.exec"
        if len(reports) != 1 or not execution.is_file() or not execution.stat().st_size:
            raise ValueError(f"{module}: missing fresh JaCoCo report or execution data")
        for pattern in STAGED_PATHS:
            for path in source.glob(pattern):
                if not regular_tree(path):
                    raise ValueError(f"Unsafe coverage directory: {path}")
                # Aggregation needs XML, not rendered sources or raw Gradle output.
                if pattern in REPORT_FILES:
                    copy_reports(path, pattern, destination)
                    continue
                target = destination / path
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copytree(path, target)
    (destination / "coverage-origin.txt").write_text(" ".join(origin))



def summary(job: str) -> None:
    modules = ("engine-gfvpn",) if job == "gfvpn" else JOBS[job]
    for module in modules:
        for report in sorted((Path(module) / "build/reports/jacoco").rglob("jacocoTestReport.xml")):
            summarize_report(report, module)


def summarize_report(report: Path, module: str) -> None:
    root = ET.parse(report).getroot()
    counters = {node.attrib["type"]: node.attrib for node in root.findall("./counter")}
    values = []
    for kind in ("LINE", "BRANCH"):
        counter = counters.get(kind, {})
        covered = int(counter.get("covered", "0"))
        total = covered + int(counter.get("missed", "0"))
        percent = 100.0 * covered / total if total else 100.0
        values.append(f"{kind.lower()} {covered}/{total} ({percent:.2f}%)")
    print(f"{report}: {', '.join(values)}")
    gaps = []
    for cls in root.findall(".//class"):
        counts = {node.attrib["type"]: node.attrib for node in cls.findall("./counter")}
        lines = int(counts.get("LINE", {}).get("missed", "0"))
        branches = int(counts.get("BRANCH", {}).get("missed", "0"))
        if lines or branches:
            gaps.append((lines, branches, cls.attrib["name"]))
    for lines, branches, name in sorted(gaps, reverse=True)[:None if module == "engine-gfvpn" else 5]:
        print(f"  {name}: lines missed {lines}, branches missed {branches}")
    if module == "app":
        summarize_app_files(root)


def summarize_app_files(root: ET.Element) -> None:
    files = []
    for package in root.findall(".//package"):
        for source in package.findall("./sourcefile"):
            counts = {node.attrib["type"]: node.attrib for node in source.findall("./counter")}
            missed = int(counts.get("BRANCH", {}).get("missed", "0"))
            if missed:
                files.append((missed, package.attrib.get("name", "") + "/" + source.attrib["name"], source))
    for missed, name, source in sorted(files, key=lambda item: (-item[0], item[1])):
        gaps = [(int(line.attrib["nr"]), int(line.attrib["mb"])) for line in source.findall("./line")
                if int(line.get("mb", "0")) > 0]
        details = ", ".join(f"{number}={count}" for number, count in sorted(gaps)[:20])
        if len(gaps) > 20:
            details += ", ..."
        suffix = f" (lines: {details})" if details else ""
        print(f"  {name}: branches missed {missed}{suffix}")


def collect_modules(root: Path, expected: tuple[str, str]) -> tuple[list, list]:
    errors = []
    copies = []
    for job, modules in JOBS.items():
        source = root / f"coverage-ci-android-{job}"
        if not origin_matches(source, expected):
            errors.append(f"Android {job}: missing or mismatched run/SHA")
            continue
        for module in modules:
            path = source / module
            if not regular_tree(path):
                errors.append(f"Android {job}: missing or unsafe module {module}")
                continue
            copies.append((path, module))
    return errors, copies

def assemble(root: Path, expected: tuple[str, str], missing: list[str]) -> None:
    """Copy verified job artifacts into the Android coverage directory."""
    destination = root / "coverage-android"
    owned_modules = {module for modules in JOBS.values() for module in modules}
    if destination.exists() or destination.is_symlink():
        if (not regular_tree(destination) or not origin_matches(destination, expected)
                or any(child.name not in owned_modules or not child.is_dir()
                       for child in destination.iterdir() if child.name != "coverage-origin.txt")):
            missing.append("Android output: unverified or foreign destination")
            return

    errors, copies = collect_modules(root, expected)

    if errors:
        if destination.exists():
            shutil.rmtree(destination)
        missing.extend(errors)
        return

    with tempfile.TemporaryDirectory(dir=root) as temporary:
        staged = Path(temporary) / "coverage-android"
        staged.mkdir()
        for source, module in copies:
            shutil.copytree(source, staged / module)
        (staged / "coverage-origin.txt").write_text(" ".join(expected))
        if destination.exists():
            shutil.rmtree(destination)
        staged.rename(destination)


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "summary":
        summary(sys.argv[2])
    elif len(sys.argv) == 4 and sys.argv[1] == "stage":
        destination = Path(sys.argv[3])
        stage(sys.argv[2], destination)
        scanner = Path(__file__).resolve().parents[1] / "security/check_artifacts.py"
        raise SystemExit(subprocess.call([sys.executable, scanner, "--diagnostics", destination]))
    else:
        raise SystemExit("Usage: android_shards summary JOB | stage JOB DESTINATION")
