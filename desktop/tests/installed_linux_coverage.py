"""Collect only genuine installed Linux JVM smoke probes from the same package build.

The normal Linux/Windows unit coverage data and thresholds remain mandatory.
This optional-in-local-labs, mandatory-in-CI receipt ties the existing native
traffic smoke executions to byte-identical compiled production classes.
"""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import stat
import struct
import subprocess
import zipfile


ROOT_ENV = "OZERO_CI_INSTALLED_COVERAGE_ROOT"
AGENT_SHA256 = "37ae2f374ad77e85c59c6e5b46565226c3ac3cb460ac19de0bcb844ac2f43e33"
APP_DIRECTORY = Path("/opt/ozero/lib/app")
MAX_EXEC_BYTES = 16 * 1024 * 1024
PREFIX = "ru/ozero/desktop/"
POLICY_LOG = "installed-linux-policy-tun-smoke.log"
SCENARIOS = {
    "policy-ordinary": (POLICY_LOG, "OZERO_INSTALLED_URNETWORK_TUN_PREPARATION_RECONNECT_OK",
                        "InstalledLinuxUrnetworkPreparationSmoke"),
    "policy-groups": (POLICY_LOG, "OZERO_INSTALLED_LINUX_POLICY_GROUPS_OK", "InstalledLinuxPolicyGroupsSmoke"),
    "policy-direct-nft": (POLICY_LOG, "OZERO_INSTALLED_DIRECT_UDP_NFT_OK", "InstalledLinuxPolicyGroupsSmoke"),
    "policy-gfvpn": (POLICY_LOG, "OZERO_GFVPN_SECONDARY_CLEANUP_OK", "InstalledLinuxGfVpnPolicySmoke"),
    "fptn": ("installed-linux-fptn-policy-smoke.log", "OZERO_INSTALLED_FPTN_POLICY_LAB_OK",
             "InstalledLinuxFptnPolicySmoke"),
    "ipv6-block": ("installed-linux-ipv6-block-smoke.log", "OZERO_INSTALLED_LINUX_IPV6_BLOCK_LAB_OK",
                   "InstalledLinuxIpv6BlockSmoke"),
    "fptn-fixture": ("installed-linux-fptn-https-smoke.log",
                     "OZERO_INSTALLED_FPTN_POLICY_LAB_OK", "InstalledLinuxFptnPolicySmoke"),
    "fptn-handover": ("installed-linux-fptn-handover-https-smoke.log",
                      "OZERO_INSTALLED_FPTN_POLICY_LAB_OK", "InstalledLinuxFixtureHandoverSmoke"),
    "urnetwork-fixture": ("installed-linux-urnetwork-packet-fixture-https-smoke.log",
                          "OZERO_INSTALLED_URNETWORK_PACKET_FIXTURE_TUN_HTTPS_OK", "InstalledLinuxUrnetworkPacketFixtureSmoke"),
    "urnetwork-handover": ("handover-installed-linux-urnetwork-packet-fixture-https-smoke.log",
                           "OZERO_INSTALLED_URNETWORK_PACKET_FIXTURE_TUN_HTTPS_OK", "InstalledLinuxFixtureHandoverSmoke"),
    "opera-fixture": ("installed-linux-opera-policy-https-smoke.log",
                      "OZERO_INSTALLED_OPERA_POLICY_TUN_FIXTURE_HTTPS_OK", "InstalledLinuxNativeProxyPolicySmoke"),
    "opera-auto": ("installed-linux-opera-auto-policy-https-smoke.log",
                   "OZERO_INSTALLED_OPERA_AUTO_POLICY_TUN_FIXTURE_HTTPS_OK", "InstalledLinuxNativeProxyPolicySmoke"),
    "opera-handover": ("handover-installed-linux-opera-policy-https-smoke.log",
                       "OZERO_INSTALLED_OPERA_POLICY_TUN_FIXTURE_HTTPS_OK", "InstalledLinuxFixtureHandoverSmoke"),
    "masque-h2-fixture": ("installed-linux-masque-h2-policy-https-coverage.log",
                         "OZERO_INSTALLED_MASQUE_H2_POLICY_TUN_FIXTURE_HTTPS_OK", "InstalledLinuxNativeProxyPolicySmoke"),
    "masque-h3-fixture": ("installed-linux-masque-h3-policy-https-coverage.log",
                         "OZERO_INSTALLED_MASQUE_H3_POLICY_TUN_FIXTURE_HTTPS_OK", "InstalledLinuxNativeProxyPolicySmoke"),
    "warp-fixture": ("installed-linux-warp-policy-https-smoke.log",
                     "OZERO_INSTALLED_WARP_POLICY_TUN_FIXTURE_HTTPS_OK", "InstalledLinuxWarpPolicyFixtureSmoke"),
    "warp-handover": ("handover-installed-linux-warp-policy-https-smoke.log",
                      "OZERO_INSTALLED_WARP_POLICY_TUN_FIXTURE_HTTPS_OK", "InstalledLinuxFixtureHandoverSmoke"),
    "gfvpn-fixture": ("installed-linux-gfvpn-https-smoke.log",
                      "OZERO_GFVPN_HTTPS_TUN_VLESS_OK", "InstalledLinuxGfVpnPolicySmoke"),
    "gfvpn-handover": ("handover-installed-linux-gfvpn-https-smoke.log",
                       "OZERO_GFVPN_HTTPS_TUN_VLESS_OK", "InstalledLinuxFixtureHandoverSmoke"),
    "gfvpn-single-vmess": ("installed-linux-gfvpn-single-vmess-coverage.log",
        "OZERO_GFVPN_SINGLE_VMESS_HTTPS_FIXTURE_OK", "InstalledLinuxGfVpnPolicySmoke"),
    "gfvpn-single-trojan": ("installed-linux-gfvpn-single-trojan-coverage.log",
        "OZERO_GFVPN_SINGLE_TROJAN_HTTPS_FIXTURE_OK", "InstalledLinuxGfVpnPolicySmoke"),
    "gfvpn-single-hysteria": ("installed-linux-gfvpn-single-hysteria-coverage.log",
        "OZERO_GFVPN_SINGLE_HYSTERIA2_HTTPS_FIXTURE_OK", "InstalledLinuxGfVpnPolicySmoke"),
    "gfvpn-single-vmess-handover": ("handover-installed-linux-gfvpn-single-vmess-coverage.log",
        "OZERO_GFVPN_SINGLE_VMESS_HTTPS_FIXTURE_OK", "InstalledLinuxFixtureHandoverSmoke"),
    "gfvpn-vmess-fixture": ("installed-linux-gfvpn-vmess-coverage.log",
        "OZERO_GFVPN_HTTPS_TUN_VMESS_WS_TLS_FIXTURE_OK", "InstalledLinuxGfVpnPolicySmoke"),
    "byedpi-fixture": ("installed-linux-bye-https-smoke.log",
                       "OZERO_INSTALLED_BYEDPI_POLICY_TUN_HTTPS_OK", "InstalledLinuxByeDpiPolicySmoke"),
    "byedpi-handover": ("handover-installed-linux-bye-https-smoke.log",
                        "OZERO_INSTALLED_BYEDPI_POLICY_TUN_HTTPS_OK", "InstalledLinuxFixtureHandoverSmoke"),
    "singbox-fixture": ("installed-linux-singbox-https-smoke.log",
                        "OZERO_INSTALLED_SINGBOX_POLICY_TUN_FIXTURE_HTTPS_OK", "InstalledLinuxPolicyTunSmoke"),
    "singbox-handover": ("handover-installed-linux-singbox-https-smoke.log",
                         "OZERO_INSTALLED_SINGBOX_POLICY_TUN_FIXTURE_HTTPS_OK", "InstalledLinuxFixtureHandoverSmoke"),
}


BASE_SCENARIOS = frozenset({"policy-ordinary", "policy-groups", "policy-direct-nft", "policy-gfvpn", "fptn", "ipv6-block"})
MASQUE_RECEIPT_TRANSPORTS = {"masque-h2-fixture": "H2", "masque-h3-fixture": "H3"}
MASQUE_TRANSPORT_MARKER = "OZERO_INSTALLED_MASQUE_TRANSPORT_CONFIRMED="


def required_scenarios():
    """Match the workflow conditions that actually execute the HTTPS fixtures."""
    event = os.environ.get("GITHUB_EVENT_NAME")
    ref = os.environ.get("GITHUB_REF")
    full = (event == "push" and ref in {"refs/heads/PC", "refs/heads/PC-grok-bot", "refs/heads/dot"}) or (
        event == "pull_request" and os.environ.get("GITHUB_BASE_REF") == "PC"
    )
    return SCENARIOS if full else {name: SCENARIOS[name] for name in SCENARIOS if name in BASE_SCENARIOS}


def gfvpn_coverage_scenario(vmess, handover, single_vmess, single_trojan, single_hysteria):
    if not any((vmess, single_vmess, single_trojan, single_hysteria)):
        return "gfvpn-handover" if handover else "gfvpn-fixture"
    # The existing TLS validation remains on the uninstrumented package unless
    # CI explicitly requests an additional isolated coverage replay.
    if not os.environ.get(ROOT_ENV):
        return None
    modes = {
        (True, False, True, False, False): "gfvpn-single-vmess",
        (False, False, False, True, False): "gfvpn-single-trojan",
        (False, False, False, False, True): "gfvpn-single-hysteria",
        (True, True, True, False, False): "gfvpn-single-vmess-handover",
        (True, False, False, False, False): "gfvpn-vmess-fixture",
    }
    scenario = modes.get((vmess, handover, single_vmess, single_trojan, single_hysteria))
    require(scenario is not None, "Unsupported gfVPN TLS coverage workload")
    return scenario


def native_proxy_coverage_scenario(engine, transport, handover, automatic):
    if engine == "opera":
        return "opera-auto" if automatic else "opera-handover" if handover else "opera-fixture"
    require(engine == "masque" and transport in ("h2", "h3") and not automatic,
            "Unsupported native proxy coverage workload")
    # Only the two ordinary MASQUE replays request coverage; the original
    # uninstrumented transport and handover validations remain independent.
    if handover or not os.environ.get(ROOT_ENV):
        return None
    return f"masque-{transport}-fixture"


def handover_evidence(lines, scenario):
    if not scenario.endswith("-handover"):
        return True
    engine = "gfvpn" if scenario == "gfvpn-single-vmess-handover" else scenario.removesuffix("-handover")
    pattern = re.compile(
        r"OZERO_FIXTURE_HANDOVER_(OWNER_REJECTED|RELEASED|HTTPS_OK|RESTORED|CLEANUP) engine=" +
        re.escape(engine) + r" attempt=([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"
    )
    matches = [match.groups() for line in lines if (match := pattern.fullmatch(line))]
    if [stage for stage, _ in matches] != ["OWNER_REJECTED", "RELEASED", "HTTPS_OK", "RESTORED", "CLEANUP"]:
        return False
    attempt = matches[1][1]
    return matches[0][1] != attempt and all(value == attempt for _, value in matches[1:])



def workload_evidence(lines, scenario, marker):
    if scenario in BASE_SCENARIOS:
        return marker in lines
    fptn_https = scenario not in {"fptn-fixture", "fptn-handover"} or (
        lines.count("OZERO_INSTALLED_FPTN_NATIVE_TUN_FIXTURE_HTTPS_OK") == 1
    )
    transport = MASQUE_RECEIPT_TRANSPORTS.get(scenario)
    masque_https = transport is None or (
        lines.count(MASQUE_TRANSPORT_MARKER + transport) == 1 and
        sum(line.startswith(MASQUE_TRANSPORT_MARKER) for line in lines) == 1 and
        sum(lines.count(SCENARIOS[name][1]) for name in MASQUE_RECEIPT_TRANSPORTS) == 1
    )
    return (lines.count(marker) == 1 and fptn_https and masque_https and
            lines.count("OZERO_INSTALLED_COVERAGE_WORKLOAD_OK=" + scenario) == 1 and
            handover_evidence(lines, scenario))


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def coverage_child_environment():
    root = os.environ.get(ROOT_ENV)
    return {ROOT_ENV: root} if root else {}


def trusted_root_directory(info):
    return stat.S_ISDIR(info.st_mode) and info.st_uid == 0 and stat.S_IMODE(info.st_mode) == 0o755


def trusted_coverage_agent(info):
    return (stat.S_ISREG(info.st_mode) and info.st_uid == 0
            and stat.S_IMODE(info.st_mode) == 0o444 and info.st_nlink == 1)


def validated_root(root, uid):
    path = Path(root)
    require(path.parent == Path("/var/tmp") and re.fullmatch(r"ozero-installed-coverage\.[a-zA-Z0-9]{6}", path.name)
            and path.resolve(strict=True) == path, "Unexpected installed coverage workspace")
    root_info, agent_info, data_info = (item.lstat() for item in (path, path / "agent.jar", path / "data"))
    require(trusted_root_directory(root_info) and trusted_coverage_agent(agent_info)
            and stat.S_ISDIR(data_info.st_mode) and uid > 0 and data_info.st_uid == uid
            and stat.S_IMODE(data_info.st_mode) == 0o700
            and sha256(path / "agent.jar") == AGENT_SHA256,
            "Installed coverage agent or private output workspace is not trusted")
    require(trusted_root_directory((path / "overlay").lstat()),
            "Installed coverage overlay is not trusted")
    return path


def trusted_overlay_file(path):
    info = path.lstat()
    require(stat.S_ISREG(info.st_mode) and info.st_uid == 0 and info.st_nlink == 1
            and stat.S_IMODE(info.st_mode) == 0o444, "Unexpected installed coverage overlay file")
    return path


def verify_instrumented_jars(app_directory, instrumented_directory):
    originals = production_jars(app_directory)
    instrumented = production_jars(instrumented_directory)
    require([file.name for file in originals] == [file.name for file in instrumented],
            "Instrumented JAR identity differs from the package")
    require(set(instrumented_directory.iterdir()) == set(instrumented),
            "Unexpected offline instrumented files")
    receipt = {}
    for original, modified in zip(originals, instrumented):
        with zipfile.ZipFile(original) as old, zipfile.ZipFile(modified) as new:
            names = old.namelist()
            require(len(names) == len(set(names)) and sorted(names) == sorted(new.namelist()),
                    "Offline instrumentation changed JAR entry identities")
            for name in names:
                if not name.endswith(".class"):
                    require(old.read(name) == new.read(name), "Offline instrumentation changed a package resource")
        receipt[original.name] = {"package": sha256(original), "instrumented": sha256(modified)}
    return receipt


def mount_offline_instrumentation(uid):
    """Only called after the installed fixture verifies its private mount/PID/net namespaces."""
    root = os.environ.get(ROOT_ENV)
    if not root:
        return
    require(os.geteuid() == 0 and os.getpid() == 1, "Offline instrumentation requires an isolated root lab")
    for line in Path("/proc/self/mountinfo").read_text().splitlines():
        tags = line.split(" - ", 1)[0].split()[6:]
        require(not any(tag.startswith("shared:") for tag in tags), "Coverage mount propagation is not private")
    workspace = validated_root(root, uid)
    manifest = json.loads(trusted_overlay_file(workspace / "overlay.json").read_text())
    originals = production_jars(APP_DIRECTORY)
    require(set(manifest) == {jar.name for jar in originals}, "Unexpected coverage overlay identity")
    overlay = workspace / "overlay"
    require(set(overlay.iterdir()) == {overlay / jar.name for jar in originals}, "Unexpected coverage overlay members")
    # Verify every source and destination against the immutable prepared receipt before any bind.
    for jar in originals:
        source = trusted_overlay_file(overlay / jar.name)
        require(jar.stat().st_uid == 0 and manifest[jar.name] ==
                {"package": sha256(jar), "instrumented": sha256(source)}, "Package or offline JAR bytes changed")
    for jar in originals:
        source = overlay / jar.name
        subprocess.run(["/usr/bin/mount", "--bind", str(source), str(jar)], check=True, timeout=10)
        subprocess.run(["/usr/bin/mount", "-o", "remount,bind,ro,nodev,nosuid", str(jar)], check=True, timeout=10)
        require(os.path.samefile(source, jar) and os.statvfs(jar).f_flag & os.ST_RDONLY,
                "Coverage JAR was not privately mounted read-only")


def java_environment(uid, scenario, base_options=""):
    require(scenario in SCENARIOS, "Unknown installed coverage scenario")
    root = os.environ.get(ROOT_ENV)
    if not root:
        return [f"JAVA_TOOL_OPTIONS={base_options}"] if base_options else []
    path = validated_root(root, uid)
    destination = path / "data" / (scenario + ".exec")
    require(not os.path.lexists(destination), "Refusing to reuse installed coverage execution data")
    # The shipped jlink image deliberately has no java.instrument. Offline
    # probes use the identical original class IDs without modifying that runtime.
    options = (f"-Xbootclasspath/a:{path / 'agent.jar'} -Djacoco-agent.destfile={destination} "
               f"-Djacoco-agent.append=false -Djacoco-agent.sessionid={scenario}")
    return ["JAVA_TOOL_OPTIONS=" + " ".join(part for part in (base_options, options) if part)]


def read_exact(stream, size):
    result = stream.read(size)
    require(len(result) == size, "Truncated JaCoCo execution stream")
    return result


def utf(stream):
    size = int.from_bytes(read_exact(stream, 2), "big")
    return read_exact(stream, size).decode("utf-8", errors="strict")


def varint(stream):
    number = 0
    for i in range(4):
        value = read_exact(stream, 1)[0]
        number |= (value & 0x7f) << (7 * i)
        if value < 128:
            return number
    raise RuntimeError("Oversized JaCoCo probe array")


def executed_classes(content, session):
    """Read JaCoCo 0.8.16's header/session/execution blocks, not arbitrary strings.

    Count no coverage ourselves: Gradle's original JaCoCo verifier will merge
    the genuine binary execution data. This only verifies that each expected
    installed workload executed actual probes in its own bounded JVM file.
    """
    require(5 < len(content) <= MAX_EXEC_BYTES, "Missing or oversized installed coverage data")
    stream = io.BytesIO(content)
    require(read_exact(stream, 5) == bytes.fromhex("01c0c01007"), "Unexpected JaCoCo execution format")
    sessions = []
    hits = {}
    classes = set()
    while block := stream.read(1):
        if block == b"\x10":
            sessions.append(utf(stream))
            started, ended = struct.unpack(">qq", read_exact(stream, 16))
            require(0 < started <= ended, "Invalid installed coverage session timing")
        elif block == b"\x11":
            identity = read_exact(stream, 8), utf(stream)
            require(identity not in classes, "Duplicate installed coverage class")
            classes.add(identity)
            size = varint(stream)
            require(0 <= size <= MAX_EXEC_BYTES * 8, "Invalid installed coverage probe count")
            probes = read_exact(stream, (size + 7) // 8)
            if any(probes):
                require(identity[1] not in hits, "Ambiguous executed class identity")
                hits[identity[1]] = identity[0].hex()
        else:
            raise RuntimeError("Unknown JaCoCo execution block")
    require(sessions == [session], "Installed coverage session identity did not match its exact workload")
    return hits


def check_execution(path, scenario, manifest):
    info = path.lstat()
    require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and 5 < info.st_size <= MAX_EXEC_BYTES,
            "Unexpected installed coverage execution file")
    data = path.read_bytes()
    hits = executed_classes(data, scenario)
    verify_hit_identity(hits, manifest, PREFIX + SCENARIOS[scenario][2])
    return hashlib.sha256(data).hexdigest()


def crc_table():
    # Class ID algorithm from JaCoCo v0.8.16 CRC64.classId. It is a short
    # provenance check, not a substitute for the original JaCoCo verifier.
    polynomial = 0xd800000000000000
    values = []
    for value in range(256):
        for _ in range(8):
            value = (value >> 1) ^ (polynomial if value & 1 else 0)
        values.append(value)
    return values


CRC_TABLE = crc_table()


def class_receipt(data):
    require(data.startswith(b"\xca\xfe\xba\xbe") and len(data) > 8, "Invalid production class bytes")
    # JaCoCo's historical Java 9 workaround uses the Java 8 major version
    # only when computing the class identifier, not the SHA-256 receipt.
    identifier = 0
    version9 = data[6:8] == b"\0\x35"
    for offset, byte in enumerate(data):
        if version9 and offset == 7:
            byte = 0x34
        identifier = (identifier >> 8) ^ CRC_TABLE[(identifier ^ byte) & 0xff]
    return {"sha256": hashlib.sha256(data).hexdigest(), "jacoco_id": f"{identifier:016x}"}


def verify_hit_identity(hits, manifest, required):
    require(required in hits, "No actual installed workload probes: " + required)
    for name, identifier in hits.items():
        require(manifest.get(name + ".class", {}).get("jacoco_id") == identifier,
                "Installed execution class ID does not match the verified package")



def production_jars(app_directory):
    jars = []
    for pattern in ("Ozero Desktop-*.jar", "shared-routing-ui-jvm-*.jar"):
        matching = list(app_directory.glob(pattern))
        require(len(matching) == 1 and matching[0].is_file() and not matching[0].is_symlink(),
                "Missing exact installed production class jar")
        jars.extend(matching)
    return jars


def package_class_manifest(app_directory):
    jars = production_jars(app_directory)
    manifest = {}
    for jar in jars:
        with zipfile.ZipFile(jar) as archive:
            for row in archive.infolist():
                name = row.filename
                if not name.endswith(".class"):
                    continue
                require(not name.startswith("/") and ".." not in Path(name).parts and name not in manifest,
                        "Ambiguous packaged class identity")
                manifest[name] = class_receipt(archive.read(row))
    require(manifest, "Installed production class manifest is empty")
    return manifest


def compiled_class_manifest(directories):
    manifest = {}
    for directory in directories:
        if not directory.exists():
            continue
        for path in directory.rglob("*.class"):
            require(path.is_file() and not path.is_symlink(), "Untrusted compiled coverage class")
            identity = path.relative_to(directory).as_posix()
            require(identity not in manifest, "Ambiguous compiled class identity")
            manifest[identity] = class_receipt(path.read_bytes())
    require(manifest, "Same-run compiled class manifest is empty")
    return manifest


def origin():
    run_id = os.environ["GITHUB_RUN_ID"]
    sha = os.environ["GITHUB_SHA"]
    checkout = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    require(run_id.isdecimal() and re.fullmatch(r"[a-f0-9]{40}", sha) and re.fullmatch(r"[a-f0-9]{40}", checkout),
            "Unexpected installed coverage origin")
    return {"run_id": run_id, "workflow_sha": sha, "checkout_sha": checkout}


def write_json(path, value):
    path.write_text(json.dumps(value, sort_keys=True, separators=(",", ":")) + "\n")


def capture(app_directory, package, build_info, output):
    current = origin()
    metadata = dict(line.split("=", 1) for line in build_info.read_text().splitlines())
    require(metadata.get("source_commit") == current["checkout_sha"] and metadata.get("actions_run") == current["run_id"],
            "Installed candidate origin differs from the running workflow")
    output.mkdir(exist_ok=False)
    write_json(output / "origin.json", {**current, "package_sha256": sha256(package)})
    write_json(output / "classes.json", package_class_manifest(app_directory))


def collect(root, logs, output):
    path = validated_root(root, os.getuid())
    scenarios = required_scenarios()
    require(set(item.name for item in (path / "data").iterdir()) == {name + ".exec" for name in scenarios},
            "Installed coverage has missing or unexpected workload files")
    manifest = json.loads((output / "classes.json").read_text())
    # The ordinary policy script runs three distinct full installed scenarios.
    # A marker inside a JVM is not sufficient if an outer peer/cleanup check fails.
    policy_lines = (logs / POLICY_LOG).read_text(errors="replace").splitlines()
    require(policy_lines.count("OZERO_INSTALLED_LINUX_POLICY_LAB_OK") == 3,
            "The three installed policy peer/cleanup workloads did not all complete")
    require(policy_lines.count("OZERO_INSTALLED_DIRECT_UDP_NFT_OK") == 1,
            "The installed Direct UDP nft workload did not complete exactly once")
    receipt = {}
    for scenario, (log, marker, _) in scenarios.items():
        log_path = logs / log
        lines = log_path.read_text(errors="replace").splitlines() if log_path.is_file() else []
        require(workload_evidence(lines, scenario, marker),
                "Missing successful installed traffic assertion: " + scenario)
        source = path / "data" / (scenario + ".exec")
        require(source.lstat().st_uid == os.getuid(), "Unexpected installed coverage execution owner")
        receipt[scenario] = check_execution(source, scenario, manifest)
    for scenario in scenarios:
        shutil.copyfile(path / "data" / (scenario + ".exec"), output / (scenario + ".exec"))
    write_json(output / "completed.json", receipt)



def diagnose(root, logs, captured, diagnostic):
    """Keep verified probe bytes for investigation only, never a completion receipt."""
    path = validated_root(root, os.getuid())
    recorded = json.loads((captured / "origin.json").read_text())
    current = origin()
    require(set(recorded) == {*current, "package_sha256"}
            and {key: recorded[key] for key in current} == current
            and re.fullmatch(r"[a-f0-9]{64}", recorded["package_sha256"]),
            "Installed coverage diagnostic origin does not match this run")
    manifest = json.loads((captured / "classes.json").read_text())
    diagnostic.mkdir(exist_ok=False)
    write_json(diagnostic / "origin.json", recorded)
    write_json(diagnostic / "classes.json", manifest)
    statuses = {}
    for scenario, (log, marker, _) in required_scenarios().items():
        source = path / "data" / (scenario + ".exec")
        log_path = logs / log
        result = {"probe": "missing", "traffic_marker_present": (
            log_path.is_file() and marker in log_path.read_text(errors="replace").splitlines()
        )}
        if os.path.lexists(source):
            target = diagnostic / (scenario + ".exec")
            try:
                require(source.lstat().st_uid == os.getuid(), "Unexpected diagnostic execution owner")
                digest = check_execution(source, scenario, manifest)
                shutil.copyfile(source, target)
                require(check_execution(target, scenario, manifest) == digest,
                        "Installed diagnostic execution digest mismatch")
                result.update(probe="verified", sha256=digest)
            except (OSError, ValueError, RuntimeError):
                target.unlink(missing_ok=True)
                result["probe"] = "invalid"
        statuses[scenario] = result
    # Deliberately omit completed.json: the aggregate can only accept the
    # distinct full receipt artifact after every outer traffic/cleanup assertion.
    write_json(diagnostic / "diagnostic-only.json", {"eligible_for_gate": False, "workloads": statuses})

def verify(receipt_directory, output, compiled_directories):
    recorded = json.loads((receipt_directory / "origin.json").read_text())
    current = origin()
    require(set(recorded) == {*current, "package_sha256"} and
            {k: recorded[k] for k in current} == current and
            re.fullmatch(r"[a-f0-9]{64}", recorded["package_sha256"]),
            "Installed coverage origin does not match the current run")
    packaged = json.loads((receipt_directory / "classes.json").read_text())
    compiled = compiled_class_manifest(compiled_directories)
    require(packaged == compiled, "Installed and same-run compiled production class bytes differ")
    completed = json.loads((receipt_directory / "completed.json").read_text())
    scenarios = required_scenarios()
    require(set(completed) == set(scenarios), "Installed coverage completion receipt is incomplete")
    for scenario, digest in completed.items():
        require(check_execution(receipt_directory / (scenario + ".exec"), scenario, packaged) == digest,
                "Installed coverage execution digest mismatch")
    output.mkdir(parents=True, exist_ok=False)
    for scenario in scenarios:
        shutil.copyfile(receipt_directory / (scenario + ".exec"), output / (scenario + ".exec"))
    # The whole-repository consumer must be able to check these exact verified bytes and their origin.
    write_json(output / "origin.json", recorded)
    write_json(output / "completed.json", completed)
    return len(compiled), len(completed)


def main():
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="action", required=True)
    capture_args = sub.add_parser("capture")
    for name in ("app-directory", "package", "build-info", "output"):
        capture_args.add_argument("--" + name, type=Path, required=True)
    overlay_args = sub.add_parser("prepare-overlay")
    for name in ("app-directory", "instrumented-directory", "output"):
        overlay_args.add_argument("--" + name, type=Path, required=True)
    collect_args = sub.add_parser("collect")
    for name in ("root", "logs", "output"):
        collect_args.add_argument("--" + name, type=Path, required=True)
    diagnostic_args = sub.add_parser("diagnose")
    for name in ("root", "logs", "captured", "diagnostic"):
        diagnostic_args.add_argument("--" + name, type=Path, required=True)
    verify_args = sub.add_parser("verify")
    for name in ("receipt-directory", "output"):
        verify_args.add_argument("--" + name, type=Path, required=True)
    verify_args.add_argument("--classes", type=Path, nargs="+", required=True)
    args = parser.parse_args()
    if args.action == "capture":
        capture(args.app_directory, args.package, args.build_info, args.output)
    elif args.action == "prepare-overlay":
        write_json(args.output, verify_instrumented_jars(args.app_directory, args.instrumented_directory))
    elif args.action == "collect":
        collect(args.root, args.logs, args.output)
    elif args.action == "diagnose":
        diagnose(args.root, args.logs, args.captured, args.diagnostic)
    else:
        classes, workloads = verify(args.receipt_directory, args.output, args.classes)
        print(f"OZERO_REAL_INSTALLED_COVERAGE_VERIFIED {classes} exact classes; {workloads} native workloads")


if __name__ == "__main__":
    main()
