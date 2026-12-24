#!/usr/bin/env python3
"""Exercise the installed DEB in disposable Linux network namespaces."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import pwd
import re
import shutil
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, str(Path(__file__).resolve().parent))
import smoke_linux_deb_replay as replay
from isolated_linux_resolver import isolated_resolver

LIFECYCLE_STAGES = frozenset((
    "startup", "loopback-namespace-validated", "pkexec-authorization-available",
    "pkexec-authorization-unavailable", "initial-network-snapshot-captured",
    "direct-loopback-probe-passed", "initial-cycle", "reconnect-cycle", "connect-started",
    "connect-failed", "helper-diagnostic-captured", "helper-diagnostic-unavailable",
    "connect-completed", "bundled-sing-box-connected", "tunnel-route-verified",
    "ipv6-tunnel-route-verified", "ipv4-marker-request-started", "ipv4-marker-socket-connected",
    "ipv4-marker-response-verified", "ipv6-marker-request-started", "ipv6-marker-socket-connected",
    "ipv6-marker-response-verified", "marker-traffic-through-tunnel-verified", "dns-request-started",
    "dns-tcp-through-tunnel-verified", "disconnect-completed", "disconnect-failed", "network-restoration-verified",
    "reconnect-and-cleanup-verified", "helper-process-exit-verified", "cleanup-verified",
    "network-mismatch-links", "network-mismatch-ipv4-routes", "network-mismatch-ipv6-routes",
    "network-mismatch-ipv4-rules", "network-mismatch-ipv6-rules",
))


def resolver_diagnostic_label(output):
    # The private helper detail may contain runtime or machine information.
    # Never echo it, an address, the interface, or stderr into the public summary.
    prefix = "OZERO_INSTALLED_LINUX_HELPER_DIAGNOSTIC="
    detail = next((line[len(prefix):].lower() for line in output.splitlines() if line.startswith(prefix)), "")
    categories = (
        ("activation retry failed", "activation-retry"),
        ("systemd-resolved/d-bus timed out", "bus-timeout"),
        ("timed out after", "command-timeout"),
        ("systemd-resolved/d-bus is unavailable", "bus-unavailable"),
        ("could not execute", "exec-failure"),
        ("excessive output", "output-limit"),
        ("invalid json", "invalid-json"),
        ("unexpected json", "unexpected-json"),
        ("incomplete resolvectl", "incomplete-status"),
        ("malformed resolvectl", "malformed-status"),
        ("unexpected resolvectl", "unexpected-status"),
        ("invalid resolvectl", "invalid-status"),
        ("duplicate resolvectl", "duplicate-section"),
        ("resolver status unavailable", "command-failed"),
    )
    for label in (
        "device-missing", "path-missing", "connection-refused", "connection-reset",
        "link-query", "global-query", "not-connected", "unsupported",
    ):
        if f"(resolver status unavailable: {label})" in detail:
            return label
    return next((label for marker, label in categories if marker in detail), "unclassified")


def resolver_failed_operation(output):
    """A fixed label for the exact failed call, never its arguments, exit text or environment."""
    prefix = "OZERO_INSTALLED_LINUX_HELPER_DIAGNOSTIC="
    detail = next((line[len(prefix):].lower() for line in output.splitlines() if line.startswith(prefix)), "")
    operations = {
        "--json=short status": "inspect-json", "status": "inspect-text", "dns": "apply-dns",
        "domain": "apply-domain", "default-route": "apply-default", "revert": "restore-link",
    }
    for command, label in operations.items():
        if ": resolvectl " + command + " exited with status " in detail:
            return label
    return None


def lifecycle_failure_diagnostics(status, output):
    prefix = "OZERO_INSTALLED_LINUX_VPN_STAGE="
    stages = [line[len(prefix):] for line in output.splitlines()
              if line.startswith(prefix) and line[len(prefix):] in LIFECYCLE_STAGES]
    marker = "present" if replay.VPN_MARKER in output.splitlines() else "missing"
    codes = frozenset((
        "ROUTING_POLICY_UNVERIFIED", "SESSION_ACTIVE", "STALE_SESSION", "INSTALLATION_INVALID",
        "ENGINE_START_FAILED", "VPN_HANDOVER_FAILED", "ROUTE_SETUP_FAILED", "TUN_UNAVAILABLE",
        "FPTN_TUN_ADDRESS_CONFLICT",
        "ROUTES_UNAVAILABLE", "STATE_UNAVAILABLE", "DNS_SETUP_FAILED", "START_CANCELLED",
        "ROUTE_CONFLICT", "RESOLVER_ACCESS_DENIED", "RESOLVER_UNAVAILABLE", "TOOL_UNSUPPORTED",
        "WORKER_START_FAILED", "DNS_REVERSE_MAPPING_INVALID", "SYSTEM_DIRECTORY_UNAVAILABLE",
        "SYSTEM_COMPONENT_UNTRUSTED", "SYSTEM_COMPONENT_UNAVAILABLE", "ROUTE_TABLE_IN_USE",
        "PORT_IN_USE", "DEPENDENCY_MISSING", "DNS_REDIRECT_FAILED", "HELPER_FAILED", "WARP_HANDSHAKE_TIMEOUT",
    ))
    prefix = "OZERO_INSTALLED_VPN_CODE "
    reported_codes = [line[len(prefix):] for line in output.splitlines()
                      if line.startswith(prefix) and line[len(prefix):] in codes]
    code = reported_codes[-1] if reported_codes else "unavailable"
    summary = "exit={} marker={} stage={} code={}".format(
        "zero" if status == 0 else "nonzero", marker, stages[-1] if stages else "unavailable", code,
    )
    if stages and stages[-1] == "disconnect-failed":
        kinds = {"unavailable", "io", "state", "interrupted", "other"}
        prefix = "OZERO_INSTALLED_VPN_STOP_KIND "
        reported_kinds = [line[len(prefix):] for line in output.splitlines()
                          if line.startswith(prefix) and line[len(prefix):] in kinds]
        summary += " stop-kind=" + (reported_kinds[-1] if reported_kinds else "unavailable")
    if code == "RESOLVER_UNAVAILABLE":
        summary += " resolver=" + resolver_diagnostic_label(output)
        operation = resolver_failed_operation(output)
        if operation:
            summary += " resolver-op=" + operation
    return summary


def resolver_status_probe(namespace=None, address=None):
    # A post-failure observation only: never used to decide whether a scenario passed.
    # Keep stdout out of memory (it contains DNS names/addresses), and never publish stderr.
    prefix = [replay.IP, "netns", "exec", namespace] if namespace else []
    environment = ["LC_ALL=C"] + (["DBUS_SYSTEM_BUS_ADDRESS=" + address] if address else [])
    command = replay.sudo(*prefix, "/usr/bin/env", *environment, "/usr/bin/resolvectl", "status")
    try:
        result = subprocess.run(
            command, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
            check=False, timeout=5,
        )
    except subprocess.TimeoutExpired:
        return "probe-timeout"
    except OSError:
        return "probe-unavailable"
    if result.returncode == 0:
        return "ok"
    stderr = result.stderr.lower()
    labels = (
        (b"no such device", "device-missing"), (b"not known", "not-known"),
        (b"no such file or directory", "path-missing"), (b"permission denied", "permission"),
        (b"access denied", "permission"), (b"connection refused", "connection-refused"),
        (b"connection reset", "connection-reset"), (b"timed out", "timeout"),
        (b"failed to get link data", "link-query"), (b"failed to get global data", "global-query"),
        (b"not connected", "not-connected"), (b"not supported", "unsupported"),
        (b"rate limit", "rate-limited"), (b"start-limit-hit", "start-limit"),
    )
    return next((label for marker, label in labels if marker in stderr), "unclassified")


def sha_argument(value):
    if not re.fullmatch(r"[0-9a-f]{40}", value):
        raise argparse.ArgumentTypeError("Expected a full lowercase Git SHA")
    return value


def resolver_snapshot():
    path = Path("/etc/resolv.conf")
    return str(path.resolve()), hashlib.sha256(path.read_bytes()).digest()


def package_owner():
    uid = os.getuid()
    if uid == 0:
        uid = int(os.environ.get("SUDO_UID", "0"))
    if uid == 0:
        raise ValueError("Run as a normal user or through sudo from a normal user")
    return pwd.getpwuid(uid)


def desktop_errors(home):
    directory = home / "state" / "ozero" / "logs"
    return [
        line
        for suffix in ("", ".1")
        for path in [directory / ("desktop.log" + suffix)]
        if path.is_file()
        for line in path.read_text(encoding="utf-8", errors="replace").splitlines()
        if "ERROR" in line
    ]


def namespace_resources(namespace):
    links = json.loads(replay.managed_ip(namespace, "-j", "link", "show"))
    return {
        "links": sorted((link["ifname"], link.get("mtu"), tuple(sorted(link.get("flags", []))))
                        for link in links),
        "listeners": replay.run_privileged(
            replay.IP, "netns", "exec", namespace, "ss", "-H", "-lntu"
        ).strip(),
    }


def await_namespace_exit(namespace, resolver):
    deadline = time.monotonic() + 5
    while True:
        pids = replay.run_privileged(replay.IP, "netns", "pids", namespace).split()
        if resolver.process.poll() is not None:
            raise RuntimeError("Private resolver exited")
        if not (set(pids) - {str(resolver.pid)}):
            return
        if time.monotonic() >= deadline:
            raise RuntimeError("Namespace processes remained after the launcher exited")
        time.sleep(0.1)


def remove_policy_fixture(namespace, fixture):
    if fixture == "effective-ipv4":
        family, prefix = "-4", replay.POLICY_PREFIX
    elif fixture == "effective-ipv6":
        family, prefix = "-6", "2001:db8:ffff::/48"
    else:
        raise ValueError("Unknown policy fixture")
    replay.managed_ip(namespace, family, "route", "del", prefix, "dev", "lo", "table", replay.POLICY_TABLE)
    replay.managed_ip(namespace, family, "rule", "del", "priority", replay.POLICY_PRIORITY, "table", replay.POLICY_TABLE)


def verify_restored(namespace, baseline, resources, dns_before, leases_before, resolver):
    await_namespace_exit(namespace, resolver)
    resolver.verify_state()
    if replay.routing_policy_snapshot(namespace) != baseline:
        raise RuntimeError("IPv4 or IPv6 routing policy was not restored")
    if namespace_resources(namespace) != resources:
        raise RuntimeError("Namespace interfaces or listeners were not restored")
    if resolver_snapshot() != dns_before:
        raise RuntimeError("System resolver configuration changed")
    if replay.lease_snapshot() != leases_before:
        raise RuntimeError("Installed helper lease state changed")


def failure_reason(error):
    # Only fixed labels reach the public job log. Never print child output or paths.
    message = str(error)
    reasons = {
        "Expected the installed app to refuse": "unexpected-success",
        "Installed app did not capture": "diagnostic-missing",
        "Installed helper did not report": "policy-diagnostic-missing",
        "Expected ROUTING_POLICY_UNVERIFIED helper refusal": "typed-code-lost",
        "Installed app did not report the explicit": "typed-code-missing",
        "Installed app did not persist": "policy-log-missing",
        "Installed app refusal did not identify": "ipv6-detail-missing",
        "Policy refusal stage had unexpected": "unexpected-policy-log",
        "IPv4 or IPv6 routing policy was not restored": "routing-not-restored",
        "Namespace interfaces or listeners were not restored": "resources-not-restored",
        "System resolver configuration changed": "resolver-changed",
        "Private resolver dependencies unavailable": "resolver-dependencies-missing",
        "Private resolver bus did not start": "resolver-bus-start-failed",
        "Private resolver did not start": "resolver-start-failed",
        "Private resolver exited": "resolver-exited",
        "Private resolver state was not restored": "resolver-state-not-restored",
        "Installed helper lease state changed": "lease-state-changed",
        "Installed launcher timed out": "launcher-timeout",
        "Privileged setup command": "ip-command-failed",
        "Installed VPN lifecycle did not complete": "lifecycle-incomplete",
        "Unexpected installed application errors": "unexpected-app-log",
        "Missing repeated lifecycle evidence": "lifecycle-evidence-missing",
        "Namespace processes remained": "processes-remain",
        "Installed managed-handover route query failed": "route-query-failed",
    }
    return next((reason for prefix, reason in reasons.items() if message.startswith(prefix)), "other")


def run_phase(namespace, launcher, owner, home, fixture, steps, resolver):
    command = resolver.launcher_command(replay.launcher_command(namespace, launcher, home, owner.pw_name))
    status, output, timeout = replay.run_capture(command, timeout=180)
    if timeout:
        raise RuntimeError("Installed launcher timed out")
    lines = desktop_errors(home)
    if fixture:
        replay.assess_policy_refusal(
            status, output, lines,
            expected_detail=("No active tunnel was identified for IPv6 priority 9000"
                             if fixture == "effective-ipv6" else None),
        )
        steps.append({"name": "expected-refusal", "status": "passed"})
        return
    if status != 0 or replay.VPN_MARKER not in output:
        summary = lifecycle_failure_diagnostics(status, output)
        print("lifecycle-diagnostic: " + summary, flush=True)
        if " code=RESOLVER_UNAVAILABLE " in summary:
            # Probe the exact failing namespace first, then the runner. Both are read-only.
            isolated = resolver_status_probe(namespace, resolver.address)
            host = resolver_status_probe()
            print(f"post-failure-resolver: namespace={isolated} runner={host}", flush=True)
        raise RuntimeError("Installed VPN lifecycle did not complete")
    if any(label != "expected_loopback_baseline" for label, _ in replay.classify_logged_errors(lines)):
        raise RuntimeError("Unexpected installed application errors")
    steps.append({"name": "installed-client", "status": "passed"})
    for stage in (
        "ipv4-marker-response-verified", "ipv6-marker-response-verified",
        "dns-tcp-through-tunnel-verified", "network-restoration-verified",
    ):
        marker = "OZERO_INSTALLED_LINUX_VPN_STAGE=" + stage
        if output.splitlines().count(marker) < 2:
            raise RuntimeError("Missing repeated lifecycle evidence: " + stage)
        steps.append({"name": stage, "status": "passed"})
    steps.append({"name": "local-traffic", "status": "passed"})
    steps.append({"name": "helper-exit-verified", "status": "passed"})


def exercise(launcher, owner, root, fixture, steps, retry_steps, progress):
    home = root / "home"
    home.mkdir(mode=0o700)
    (home / "tmp").mkdir(mode=0o700)
    if os.geteuid() == 0:
        os.chown(home, owner.pw_uid, owner.pw_gid)
        os.chown(home / "tmp", owner.pw_uid, owner.pw_gid)
    dns_before = resolver_snapshot()
    leases_before = replay.lease_snapshot()
    progress["phase"] = "namespace-setup"
    namespace = replay.create_namespace()
    try:
        progress["phase"] = "loopback-setup"
        replay.setup_loopback_namespace(namespace)
        progress["phase"] = "resolver-setup"
        with isolated_resolver(namespace, root) as resolver:
            progress["phase"] = "baseline-snapshot"
            clean = replay.routing_policy_snapshot(namespace)
            clean_resources = namespace_resources(namespace)
            if fixture:
                progress["phase"] = "policy-fixture"
                replay.install_policy_fixture(namespace, fixture)
            progress["phase"] = "policy-snapshot"
            baseline = replay.routing_policy_snapshot(namespace)
            resources = namespace_resources(namespace)
            progress["phase"] = "installed-refusal" if fixture else "installed-lifecycle"
            run_phase(namespace, launcher, owner, home, fixture, steps, resolver)
            progress["phase"] = "restore-check"
            verify_restored(namespace, baseline, resources, dns_before, leases_before, resolver)
            steps.append({"name": "routing-interfaces-ports-processes-restored", "status": "passed"})
            steps.append({"name": "resolver-and-leases-restored", "status": "passed"})
            if fixture:
                progress["phase"] = "fixture-removal"
                remove_policy_fixture(namespace, fixture)
                verify_restored(namespace, clean, clean_resources, dns_before, leases_before, resolver)
                steps.append({"name": "fixture-removed", "status": "passed"})
                logs = home / "state" / "ozero" / "logs"
                if logs.exists():
                    logs.rename(home / "refusal-logs")
                progress["phase"] = "retry-lifecycle"
                run_phase(namespace, launcher, owner, home, None, retry_steps, resolver)
                progress["phase"] = "retry-restore"
                verify_restored(namespace, clean, clean_resources, dns_before, leases_before, resolver)
                retry_steps.append({"name": "same-namespace-home-restored", "status": "passed"})
    finally:
        try:
            replay.cleanup_namespace(namespace)
        except Exception:
            progress["phase"] = "namespace-cleanup"
            raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--launcher", type=Path, required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--sha", type=sha_argument, required=True)
    parser.add_argument("--cycles", type=int, default=2,
                        help="Even number of connections, using two per isolated lifecycle run")
    args = parser.parse_args()
    if args.cycles < 2 or args.cycles > 30 or args.cycles % 2:
        parser.error("--cycles must be even and between 2 and 30")
    launcher = args.launcher.resolve(strict=True)
    if not launcher.is_file() or not os.access(launcher, os.X_OK):
        parser.error("--launcher must be an executable installed package launcher")
    if not shutil.which("sudo") or not shutil.which("runuser"):
        parser.error("sudo and runuser are required")
    owner = package_owner()
    args.output_dir.mkdir(parents=True, exist_ok=True)
    scenarios = []
    cases = [("sing-box-lifecycle", None, None)] * (args.cycles // 2) + [
        ("ipv4-policy-refusal", "effective-ipv4", "sing-box-retry-ipv4"),
        ("ipv6-policy-refusal", "effective-ipv6", "sing-box-retry-ipv6"),
    ]
    with tempfile.TemporaryDirectory(prefix="ozero-deb-acceptance-") as temporary:
        root = Path(temporary)
        root.chmod(0o755)
        for index, (name, fixture, retry_name) in enumerate(cases):
            result = {"name": name, "engine": "sing-box", "status": "failed", "steps": []}
            if name == "sing-box-lifecycle":
                result["iteration"] = index + 1
            retry = {"name": retry_name, "engine": "sing-box", "status": "failed", "steps": []} if retry_name else None
            stage = root / str(index)
            stage.mkdir(mode=0o755)
            progress = {"phase": "preflight"}
            try:
                exercise(launcher, owner, stage, fixture, result["steps"], retry["steps"] if retry else None, progress)
                result["status"] = "passed"
                if retry:
                    retry["status"] = "passed"
            except Exception as error:
                reason = failure_reason(error)
                if progress["phase"] == "resolver-setup" and reason == "other":
                    reason = "resolver-setup-failed"
                failure = {"name": "scenario-failure", "status": "failed",
                           "phase": progress["phase"], "reason": reason}
                if retry and progress["phase"] in ("retry-lifecycle", "retry-restore"):
                    result["status"] = "passed"
                    retry["steps"].append(failure)
                    failed_name = retry_name
                else:
                    result["steps"].append(failure)
                    failed_name = name
                print(failed_name + ": " + failure["phase"] + "/" + failure["reason"], flush=True)
            scenarios.append(result)
            if retry:
                scenarios.append(retry)
            print(name + ": " + result["status"], flush=True)
    passed = all(item["status"] == "passed" for item in scenarios)
    report = {"schemaVersion": 1, "sha": args.sha,
              "mode": "installed-deb", "status": "passed" if passed else "failed",
              "scenarios": scenarios}
    (args.output_dir / "linux-deb-acceptance.json").write_text(
        json.dumps(report, indent=2) + "\n", encoding="utf-8")
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
