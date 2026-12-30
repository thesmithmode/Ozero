#!/usr/bin/env python3
"""Replay installed Debian VPN checks in isolated, non-fail-fast scenarios."""

import argparse
import json
import os
from pathlib import Path
import pwd
import re
import signal
import subprocess
import sys
import tempfile
import time
import uuid

import smoke_linux_deb_helper_cleanup as helper_smoke


IP = "/usr/sbin/ip"
HELPER_CLEANUP_SMOKE = Path(__file__).with_name("smoke_linux_deb_helper_cleanup.py")
POLICY_PRIORITY = "9000"
POLICY_TABLE = "2022"
POLICY_PREFIX = "198.51.100.0/24"
VPN_MARKER = "OZERO_INSTALLED_LINUX_VPN_LIFECYCLE_OK"
EXPECTED_POLICY_DIAGNOSTIC = "An earlier routing policy rule can bypass the Ozero tunnel"
EXPECTED_POLICY_LOG_MESSAGE = "Обнаружено раннее правило маршрутизации без подтверждённого активного VPN."
POLICY_CODE_MARKER = "OZERO_INSTALLED_VPN_CODE ROUTING_POLICY_UNVERIFIED"
DEFAULT_TIMEOUT_SECONDS = 180
MANAGED_UUID = "12345678-1234-4234-8234-123456789abc"
MANAGED_INTERFACE = "nm-wg"
TAILSCALE_ROUTE_TABLE = "52"
TAILSCALE_MARK = "0x80000/0xff0000"
TAILSCALE_IPV4_ROUTE = "100.64.0.0/10"
TAILSCALE_IPV6_ROUTE = "fd7a:115c:a1e0::/48"
RULESET_DIRECTORY = Path("/usr/lib/ozero/rulesets")
SINGBOX_EXECUTABLE = Path("/usr/libexec/ozero/sing-box")
EXPECTED_BUNDLED_RULESETS = 38
EXPECTED_REGIONAL_GEOIP_RULESETS = 250
EXPECTED_REGIONAL_GEOSITE_RULESETS = 2


def sanitized(value, replacements=()):
    text = str(value)
    for original, replacement in replacements:
        if original:
            text = text.replace(str(original), replacement)
    text = re.sub(r"(?i)(password|token|secret|privatekey)=\S+", r"\1=<redacted>", text)
    return "\n".join(
        "CHILD_OUTPUT " + line if line.lstrip().startswith("::") else line
        for line in text.splitlines()
    )


def classify_policy_errors(lines, *, typed_policy_marker=False):
    classified = []
    expected_group = False
    for line in lines:
        message = line.split("] ", 1)[-1]
        if is_loopback_singbox_error(line):
            classified.append(("expected_loopback_baseline", line))
        elif EXPECTED_POLICY_DIAGNOSTIC in line:
            expected_group = True
            classified.append(("expected_policy_refusal", line))
        elif "errorCode=ROUTING_POLICY_UNVERIFIED" in line:
            expected_group = True
            classified.append(("expected_policy_refusal", line))
        elif typed_policy_marker and EXPECTED_POLICY_LOG_MESSAGE in line:
            expected_group = True
            classified.append(("expected_policy_refusal", line))
        elif "errorCode=null" in line:
            expected_group = True
            classified.append(("typed_code_missing", line))
        elif "Linux helper reported a failed operation" in message:
            expected_group = True
            classified.append(("expected_policy_refusal", line))
        elif expected_group and (
            message.startswith("failure:")
            or message.startswith("caused by:")
            or message.startswith("suppressed:")
            or message.startswith("  at ")
        ):
            classified.append(("expected_policy_refusal", line))
        else:
            expected_group = False
            classified.append(("unexpected", line))
    return classified


def is_loopback_singbox_error(line):
    return "[sing-box]" in line and "ERROR" in line and "missing default interface" in line


def classify_logged_errors(lines):
    classified = []
    for line in lines:
        if is_loopback_singbox_error(line):
            classified.append(("expected_loopback_baseline", line))
        elif "errorCode=null" in line:
            classified.append(("typed_code_missing", line))
        elif "errorCode=ROUTING_POLICY_UNVERIFIED" in line:
            classified.append(("expected_policy_refusal", line))
        else:
            classified.append(("unexpected", line))
    return classified


def assess_policy_refusal(status, output, lines, *, expected_detail=None):
    if status == 0:
        raise RuntimeError("Expected the installed app to refuse the unmanaged routing policy")
    if "OZERO_INSTALLED_LINUX_VPN_STAGE=helper-diagnostic-captured" not in output:
        raise RuntimeError("Installed app did not capture the expected helper failure diagnostic")
    if EXPECTED_POLICY_DIAGNOSTIC not in output:
        raise RuntimeError("Installed helper did not report ROUTING_POLICY_UNVERIFIED")
    all_diagnostics = output + "\n" + "\n".join(lines)
    if "errorCode=null" in all_diagnostics:
        raise RuntimeError(
            "Expected ROUTING_POLICY_UNVERIFIED helper refusal reached the app, "
            "but the app surfaced errorCode=null; the typed code was lost"
        )
    if POLICY_CODE_MARKER not in output.splitlines():
        raise RuntimeError("Installed app did not report the explicit ROUTING_POLICY_UNVERIFIED code marker")
    if not any("ERROR" in line and EXPECTED_POLICY_LOG_MESSAGE in line for line in lines):
        raise RuntimeError("Installed app did not persist the known localized policy refusal as an ERROR log")
    if expected_detail is not None and expected_detail not in all_diagnostics:
        raise RuntimeError("Installed app refusal did not identify the expected IPv6 effective lookup")
    unexpected = [
        line for label, line in classify_policy_errors(lines, typed_policy_marker=True)
        if label == "unexpected"
    ]
    if unexpected:
        raise RuntimeError("Policy refusal stage had unexpected persistent ERROR entries")
    return "installed app surfaced ROUTING_POLICY_UNVERIFIED for the expected helper refusal"


def kill_process_group(process):
    if process.poll() is not None:
        return
    try:
        os.killpg(process.pid, signal.SIGTERM)
    except ProcessLookupError:
        return
    try:
        process.wait(timeout=3)
    except subprocess.TimeoutExpired:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        process.wait(timeout=5)


def run_capture(command, *, timeout, env=None):
    process = subprocess.Popen(
        command,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        env=env,
        start_new_session=True,
    )
    try:
        output, _ = process.communicate(timeout=timeout)
        return process.returncode, output, False
    except subprocess.TimeoutExpired:
        kill_process_group(process)
        output, _ = process.communicate()
        return process.returncode or 124, output + "\nREPLAY_STAGE_TIMEOUT\n", True


def sudo(*arguments):
    return ["sudo", "-n", *map(str, arguments)]


def run_privileged(*arguments, timeout=20):
    status, output, timed_out = run_capture(sudo(*arguments), timeout=timeout)
    if status != 0:
        detail = " timed out" if timed_out else " failed"
        raise RuntimeError("Privileged setup command" + detail + ": " + " ".join(map(str, arguments)))
    return output


def create_namespace():
    name = "ozero-rp-" + uuid.uuid4().hex[:8]
    run_privileged(IP, "netns", "add", name)
    return name


def namespace_pids(namespace):
    try:
        output = run_privileged(IP, "netns", "pids", namespace, timeout=10)
    except RuntimeError:
        return []
    return [pid for pid in output.split() if pid.isdigit()]


def cleanup_namespace(namespace):
    pids = namespace_pids(namespace)
    if pids:
        run_capture(sudo("kill", "-TERM", *pids), timeout=5)
        time.sleep(0.2)
        remaining = namespace_pids(namespace)
        if remaining:
            run_capture(sudo("kill", "-KILL", *remaining), timeout=5)
    status, output, timed_out = run_capture(sudo(IP, "netns", "del", namespace), timeout=15)
    if timed_out or status != 0:
        raise RuntimeError("Could not remove the isolated network namespace")


def setup_loopback_namespace(namespace):
    run_privileged(IP, "netns", "exec", namespace, IP, "link", "set", "lo", "up")


def validate_ruleset_manifests(bundled, regional):
    if len(bundled) != EXPECTED_BUNDLED_RULESETS:
        raise RuntimeError("Installed package has an unexpected bundled rule-set count")
    if len(regional) != EXPECTED_REGIONAL_GEOIP_RULESETS + EXPECTED_REGIONAL_GEOSITE_RULESETS:
        raise RuntimeError("Installed package has an unexpected regional rule-set count")
    if len(set(bundled)) != len(bundled) or len(set(regional)) != len(regional):
        raise RuntimeError("Installed package has duplicate rule-set filenames")
    if set(bundled) & set(regional):
        raise RuntimeError("Installed package has overlapping rule-set manifests")


def validate_regional_rulesets(regional):
    regional_geoip = {name for name in regional if re.fullmatch(r"region-geoip-[a-z]{2}\.srs", name)}
    regional_geosite = {name for name in regional if name.startswith("region-geosite-") and name.endswith(".srs")}
    if len(regional_geoip) != EXPECTED_REGIONAL_GEOIP_RULESETS or regional_geosite != {
        "region-geosite-cn.srs",
        "region-geosite-ir.srs",
    }:
        raise RuntimeError("Installed package has unexpected regional GeoIP or CN/IR GeoSite files")


def validate_packaged_rulesets(bundled, regional):
    validate_ruleset_manifests(bundled, regional)
    validate_regional_rulesets(regional)
    files = bundled + regional
    if any(Path(name).name != name or not name.endswith(".srs") for name in files):
        raise RuntimeError("Installed package has an invalid rule-set filename")
    return files


def packaged_ruleset_check_config(bundled_names, regional_names, ruleset_directory=RULESET_DIRECTORY):
    bundled = sorted(bundled_names)
    regional = sorted(regional_names)
    files = validate_packaged_rulesets(bundled, regional)
    rulesets = []
    references = []
    for index, name in enumerate(files):
        tag = "ozero-package-check-{:03d}".format(index)
        rulesets.append({
            "type": "local",
            "tag": tag,
            "format": "binary",
            "path": str(ruleset_directory / name),
        })
        references.append(tag)
    document = {
        "log": {"disabled": True},
        "outbounds": [{"type": "direct", "tag": "direct"}],
        "route": {
            "rule_set": rulesets,
            "rules": [{"rule_set": references, "action": "route", "outbound": "direct"}],
            "final": "direct",
        },
    }
    return document, len(files)


def check_packaged_rulesets(stage_home):
    bundled_manifest_path = RULESET_DIRECTORY / "manifest.json"
    regional_manifest_path = RULESET_DIRECTORY / "regions-manifest.json"
    try:
        bundled = json.loads(bundled_manifest_path.read_text(encoding="utf-8"))
        regional = json.loads(regional_manifest_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as failure:
        raise RuntimeError("Installed package rule-set manifests are unavailable") from failure
    if not isinstance(bundled, dict) or not isinstance(regional, dict):
        raise RuntimeError("Installed package rule-set manifests are invalid")
    document, count = packaged_ruleset_check_config(bundled, regional)
    expected_files = set(bundled) | set(regional)
    if any(not (RULESET_DIRECTORY / name).is_file() for name in expected_files):
        raise RuntimeError("Installed package is missing a manifested rule-set file")

    config = stage_home / "packaged-ruleset-check.json"
    config.write_text(json.dumps(document, separators=(",", ":")) + "\n", encoding="utf-8")
    environment = os.environ.copy()
    environment["LD_LIBRARY_PATH"] = "/usr/libexec/ozero"
    command = [str(SINGBOX_EXECUTABLE), "check", "-c", str(config)]
    status, _, timed_out = run_capture(command, timeout=120, env=environment)
    if timed_out:
        raise RuntimeError("Installed sing-box rule-set decoder check timed out")
    if status != 0:
        raise RuntimeError("Installed sing-box rejected one or more packaged rule-sets")
    return (
        "installed native sing-box accepted all {} SRS files ({} bundled + {} regional: "
        "{} GeoIP and {} CN/IR GeoSite) in one check".format(
            count,
            EXPECTED_BUNDLED_RULESETS,
            EXPECTED_REGIONAL_GEOIP_RULESETS + EXPECTED_REGIONAL_GEOSITE_RULESETS,
            EXPECTED_REGIONAL_GEOIP_RULESETS,
            EXPECTED_REGIONAL_GEOSITE_RULESETS,
        )
    )


def install_unmanaged_policy_fixture(namespace):
    run_privileged(
        IP, "netns", "exec", namespace, IP, "-4", "rule", "add",
        "priority", POLICY_PRIORITY, "table", POLICY_TABLE,
    )
    run_privileged(
        IP, "netns", "exec", namespace, IP, "-4", "route", "add",
        POLICY_PREFIX, "dev", "lo", "table", POLICY_TABLE,
    )


def install_policy_fixture(namespace, fixture):
    if fixture == "effective-ipv4":
        install_unmanaged_policy_fixture(namespace)
        return
    if fixture == "harmless-empty-and-nop":
        for family in ("-4", "-6"):
            run_privileged(
                IP, "netns", "exec", namespace, IP, family, "rule", "add",
                "priority", "9000", "table", "2022",
            )
            run_privileged(
                IP, "netns", "exec", namespace, IP, family, "rule", "add",
                "priority", "9010", "nop",
            )
        return
    if fixture == "effective-ipv6":
        run_privileged(
            IP, "netns", "exec", namespace, IP, "-6", "rule", "add",
            "priority", "9000", "table", "2022",
        )
        run_privileged(
            IP, "netns", "exec", namespace, IP, "-6", "route", "add",
            "2001:db8:ffff::/48", "dev", "lo", "table", "2022",
        )
        return
    if fixture == "tailscale-no-exit":
        for family in ("-4", "-6"):
            run_privileged(
                IP, "netns", "exec", namespace, IP, family, "rule", "add",
                "priority", "5210", "fwmark", TAILSCALE_MARK, "lookup", "main",
            )
            run_privileged(
                IP, "netns", "exec", namespace, IP, family, "rule", "add",
                "priority", "5230", "fwmark", TAILSCALE_MARK, "lookup", "default",
            )
            run_privileged(
                IP, "netns", "exec", namespace, IP, family, "rule", "add",
                "priority", "5250", "fwmark", TAILSCALE_MARK, "unreachable",
            )
            run_privileged(
                IP, "netns", "exec", namespace, IP, family, "rule", "add",
                "priority", "5270", "lookup", TAILSCALE_ROUTE_TABLE,
            )
        run_privileged(
            IP, "netns", "exec", namespace, IP, "-4", "route", "add", TAILSCALE_IPV4_ROUTE,
            "dev", "lo", "table", TAILSCALE_ROUTE_TABLE,
        )
        run_privileged(
            IP, "netns", "exec", namespace, IP, "-6", "route", "add", TAILSCALE_IPV6_ROUTE,
            "dev", "lo", "table", TAILSCALE_ROUTE_TABLE,
        )
        return
    raise ValueError("Unknown installed app policy fixture")


def write_nmcli_shim(directory):
    calls = directory / "nmcli-calls.jsonl"
    generic_vpn = directory / "generic-vpn"
    shim = directory / "nmcli"
    shim.write_text(
        "#!/usr/bin/python3\n"
        "import json, os, subprocess, sys\n"
        f"calls = {str(calls)!r}\n"
        f"generic_vpn = {str(generic_vpn)!r}\n"
        f"connection_uuid = {MANAGED_UUID!r}\n"
        f"interface = {MANAGED_INTERFACE!r}\n"
        f"prefix = {POLICY_PREFIX!r}\n"
        f"priority = {POLICY_PRIORITY!r}\n"
        f"table = {POLICY_TABLE!r}\n"
        "arguments = sys.argv[1:]\n"
        "with open(calls, 'a', encoding='utf-8') as stream:\n"
        "    stream.write(json.dumps(arguments) + '\\n')\n"
        "show = ['--terse', '--escape', 'no', '--fields', 'UUID,TYPE,DEVICE', 'connection', 'show', '--active']\n"
        "def ip(*values):\n"
        "    result = subprocess.run(['/usr/sbin/ip', *values], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)\n"
        "    if result.returncode:\n"
        "        sys.exit(result.returncode)\n"
        "if arguments == show:\n"
        "    if os.path.exists('/sys/class/net/' + interface):\n"
        "        kind = 'vpn' if os.path.exists(generic_vpn) else 'wireguard'\n"
        "        print(connection_uuid + ':' + kind + ':' + interface)\n"
        "elif arguments == ['--escape', 'no', '--get-values', 'IP4.ADDRESS,IP6.ADDRESS', "
        "'connection', 'show', '--active', 'uuid', connection_uuid]:\n"
        "    pass\n"
        "elif arguments == ['connection', 'down', 'uuid', connection_uuid]:\n"
        "    ip('-4', 'route', 'del', prefix, 'dev', interface, 'table', table)\n"
        "    ip('-4', 'rule', 'del', 'priority', priority, 'table', table)\n"
        "    ip('link', 'del', 'dev', interface)\n"
        "elif arguments == ['connection', 'up', 'uuid', connection_uuid]:\n"
        "    ip('link', 'add', 'dev', interface, 'type', 'wireguard')\n"
        "    ip('link', 'set', 'dev', interface, 'up')\n"
        "    ip('-4', 'rule', 'add', 'priority', priority, 'table', table)\n"
        "    ip('-4', 'route', 'add', prefix, 'dev', interface, 'table', table)\n"
        "else:\n"
        "    sys.exit(2)\n",
        encoding="utf-8",
    )
    shim.chmod(0o755)
    return calls, shim


def start_managed_broker(namespace, uid, resolvectl_shim, overlay_root, stderr_path):
    stderr_stream = stderr_path.open("wb")
    try:
        process = subprocess.Popen(
            sudo(
            "env", "PKEXEC_UID=" + str(uid), IP, "netns", "exec", namespace,
            "/usr/bin/unshare", "--mount", "--propagation", "private", "--",
            "/bin/sh", "-eu", "-c",
            'root="$4"; '
            'mkdir -p "$root/lower" "$root/merged" "$root/upper" "$root/work"; '
            'mount --bind /usr/bin "$root/lower"; '
            'mount -t overlay overlay -o "lowerdir=$root/lower,upperdir=$root/upper,workdir=$root/work" "$root/merged"; '
            'mount --bind "$root/merged" /usr/bin; '
            + helper_smoke.RESOLVER_MOUNT_SCRIPT + 'exec "$2" session',
            "ozero-managed-handover",
            str(resolvectl_shim),
            helper_smoke.HELPER,
            str(resolvectl_shim.with_name("stub-resolv.conf")),
            str(overlay_root),
        ),
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=stderr_stream,
            env=dict(os.environ, PKEXEC_UID=str(uid)),
            bufsize=0,
            start_new_session=True,
        )
    finally:
        stderr_stream.close()
    broker = helper_smoke.BrokerProcess(process)
    try:
        authorization = broker.read_frame()
        ready = broker.read_frame()
    except Exception:
        kill_process_group(process)
        raise
    if authorization != {"event": "authorized", "version": 1, "uid": uid}:
        kill_process_group(process)
        raise RuntimeError("Installed helper did not authorize the managed-handover broker")
    if ready != {"event": "ready", "version": 1, "uid": uid}:
        kill_process_group(process)
        raise RuntimeError("Installed helper managed-handover broker did not become ready")
    return broker


def managed_foreign_state(namespace):
    routes = managed_route_table(namespace, "-4", helper_smoke.FOREIGN_ROUTE_TABLE)
    rules = json.loads(managed_ip(namespace, "-4", "-j", "rule", "show"))
    return (
        any(route.get("dst") == POLICY_PREFIX and route.get("dev") == MANAGED_INTERFACE for route in routes),
        any(rule.get("priority", rule.get("pref")) == int(POLICY_PRIORITY) for rule in rules),
    )


def managed_route_plan(*, consent, namespace):
    plan = {
        "version": 1,
        "mode": "routes",
        "interfaceName": "ozero-fptn",
        "addresses": [],
        "mtu": 1500,
        "fwmark": 438,
        "tunnelRoutes": [helper_smoke.ROUTE_PREFIX],
        "bypassRoutes": [],
        "externalTunnel": True,
        "dnsServers": ["192.0.2.53"],
        "consentHandover": consent,
    }
    if consent:
        links = json.loads(managed_ip(namespace, "-j", "link", "show", "dev", MANAGED_INTERFACE))
        if len(links) != 1 or type(links[0].get("ifindex")) is not int:
            raise RuntimeError("Managed VPN fixture interface identity is unavailable")
        plan["handoverIdentity"] = {
            "interfaceName": MANAGED_INTERFACE,
            "interfaceIndex": links[0]["ifindex"],
            "manager": "network-manager",
        }
    return plan


def assert_handover_declined(response):
    if response.get("ok") is not False or response.get("error_code") != "ROUTE_CONFLICT":
        raise RuntimeError("Declined managed VPN handover did not return ROUTE_CONFLICT")


def assert_dns_handover_failure(response):
    if response.get("ok") is not False or response.get("error_code") != "RESOLVER_UNAVAILABLE":
        raise RuntimeError("DNS setup failure did not return RESOLVER_UNAVAILABLE")


def assert_dns_rollback_calls(resolver_calls):
    expected = (
        ["dns", "ozero-fptn", "192.0.2.53"],
        ["domain", "ozero-fptn", "~."],
        ["revert", "ozero-fptn"],
    )
    if any(operation not in resolver_calls for operation in expected):
        raise RuntimeError("DNS handover failure did not apply, fail, and revert resolver settings")
    positions = [resolver_calls.index(operation) for operation in expected]
    if positions != sorted(positions):
        raise RuntimeError("DNS handover failure did not revert resolver settings after the failed operation")


def managed_ip(namespace, *arguments):
    return run_privileged(IP, "netns", "exec", namespace, IP, *arguments).strip()


def routing_policy_snapshot(namespace):
    # Netlink may return routes in a different order after a tunnel is removed.
    # Preserve every field and duplicate, and retain rule order because it is significant.
    def routes(family):
        entries = json.loads(managed_ip(namespace, "-j", family, "route", "show", "table", "all"))
        if not isinstance(entries, list) or not all(isinstance(entry, dict) for entry in entries):
            raise RuntimeError("Invalid routing snapshot")
        return sorted(json.dumps(entry, sort_keys=True, separators=(",", ":")) for entry in entries)

    def table52(family):
        entries = managed_route_table(namespace, family, TAILSCALE_ROUTE_TABLE)
        if not isinstance(entries, list) or not all(isinstance(entry, dict) for entry in entries):
            raise RuntimeError("Invalid table 52 routing snapshot")
        return sorted(json.dumps(entry, sort_keys=True, separators=(",", ":")) for entry in entries)

    return {
        family: {
            "rules": json.loads(managed_ip(namespace, "-j", family, "rule", "show")),
            "routes": routes(family),
            "table52": table52(family),
        }
        for family in ("-4", "-6")
    }


def managed_route_table(namespace, family, table):
    process = subprocess.run(
        sudo(IP, "netns", "exec", namespace, IP, "-j", family, "route", "show", "table", str(table)),
        check=False,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        timeout=10,
    )
    if process.returncode == 2 and process.stderr == helper_smoke.MISSING_ROUTE_TABLE_STDERR.get(family):
        if process.stdout in helper_smoke.MISSING_ROUTE_TABLE_STDOUT:
            return []
    if process.returncode != 0:
        raise RuntimeError("Installed managed-handover route query failed")
    routes = json.loads(process.stdout or b"[]")
    if not isinstance(routes, list):
        raise RuntimeError("Installed managed-handover route query returned invalid JSON")
    return routes


def assert_managed_network_state(namespace, *, clean):
    routes = managed_route_table(namespace, "-4", helper_smoke.ROUTE_TABLE)
    for family in ("-4", "-6"):
        rules = json.loads(managed_ip(namespace, "-j", family, "rule", "show"))
        reserved = [
            rule for rule in rules
            if rule.get("priority", rule.get("pref")) in {10000, 10001, 19000}
        ]
        if clean and reserved:
            raise RuntimeError("Installed helper left reserved routing rules after handover cleanup")
        if not clean and not reserved:
            raise RuntimeError("Installed helper did not install its handover routing policy")
    if clean and routes:
        raise RuntimeError("Installed helper left routes after managed handover cleanup")
    if not clean and not routes:
        raise RuntimeError("Installed helper did not install tunnel routes after handover")


def assert_managed_interface_absent(namespace, interface_name):
    links = json.loads(managed_ip(namespace, "-j", "link", "show"))
    if any(link.get("ifname") == interface_name for link in links):
        raise RuntimeError("Installed helper left its tunnel interface after cleanup")


def assert_managed_state_absent(*lease_ids):
    for lease_id in lease_ids:
        run_privileged("test", "!", "-e", helper_smoke.STATE_DIRECTORY / (lease_id + ".json"))


def lease_snapshot():
    code = (
        "from pathlib import Path; "
        "p=Path('/run/ozero-vpn'); "
        "print('\\n'.join(sorted(x.name for x in p.glob('*.json'))) if p.is_dir() else '')"
    )
    status, output, timed_out = run_capture(sudo("/usr/bin/python3", "-c", code), timeout=10)
    if timed_out or status != 0:
        raise RuntimeError("Could not inspect installed helper lease state")
    return {line for line in output.splitlines() if line.strip()}


def launcher_command(namespace, launcher, stage_home, user_name):
    xdg_state = stage_home / "state"
    environment = [
        "HOME=" + str(stage_home),
        "XDG_STATE_HOME=" + str(xdg_state),
        "XDG_CONFIG_HOME=" + str(stage_home / "config"),
        "XDG_CACHE_HOME=" + str(stage_home / "cache"),
        "XDG_DATA_HOME=" + str(stage_home / "data"),
        "XDG_CURRENT_DESKTOP=X-Cinnamon",
        "XDG_SESSION_DESKTOP=cinnamon",
        "XDG_SESSION_TYPE=x11",
        "TMPDIR=" + str(stage_home / "tmp"),
    ]
    return sudo(
        IP, "netns", "exec", namespace,
        "runuser", "-u", user_name, "--", "env", *environment,
        "bash", "-c", 'xvfb-run -a "$1" --linux-installed-vpn-smoke',
        "ozero-installed-replay", str(launcher),
    )


def copy_desktop_logs(stage_home, output_dir, replacements):
    output_dir.mkdir(parents=True, exist_ok=True)
    source = stage_home / "state" / "ozero" / "logs"
    copied = []
    for suffix in ("", ".1"):
        source_file = source / ("desktop.log" + suffix)
        if source_file.is_file():
            target = output_dir / ("desktop.log" + suffix)
            target.write_text(
                sanitized(source_file.read_text(encoding="utf-8", errors="replace"), replacements),
                encoding="utf-8",
            )
            copied.append(target)
    return copied


def error_lines(log_paths):
    return [
        line for path in log_paths
        for line in path.read_text(encoding="utf-8", errors="replace").splitlines()
        if "ERROR" in line
    ]


def prepare_managed_overlay(fixture_dir, overlay_root):
    overlay_upper = overlay_root / "upper"
    fixture_dir.mkdir(mode=0o755, parents=True, exist_ok=True)
    os.chmod(fixture_dir, 0o755)
    overlay_root.mkdir(mode=0o755, parents=True, exist_ok=True)
    os.chmod(overlay_root, 0o755)
    nmcli_calls, nmcli_shim = write_nmcli_shim(fixture_dir)
    resolver_files = helper_smoke.write_resolvectl_shim(fixture_dir)
    resolver_calls, _, _, _, fail_domain, dns_state, resolvectl_shim = resolver_files
    overlay_upper.mkdir(mode=0o755)
    run_privileged("chown", "-R", "0:0", overlay_root)
    run_privileged("install", "-o", "root", "-g", "root", "-m", "0755", nmcli_shim, overlay_upper / "nmcli")
    run_privileged("chown", "root:root", overlay_root, overlay_upper)
    run_privileged("chmod", "0755", overlay_root, overlay_upper)
    return nmcli_calls, resolver_calls, fail_domain, dns_state, resolvectl_shim


def install_generic_handover_routes(namespace):
    managed_ip(namespace, "link", "set", "dev", "ozero-fptn", "mtu", "1500", "up")
    managed_ip(namespace, "tuntap", "add", "dev", MANAGED_INTERFACE, "mode", "tun")
    managed_ip(namespace, "link", "set", "dev", MANAGED_INTERFACE, "up")
    managed_ip(namespace, "-4", "rule", "add", "priority", POLICY_PRIORITY, "table", POLICY_TABLE)
    managed_ip(
        namespace, "-4", "route", "add", POLICY_PREFIX, "dev", MANAGED_INTERFACE,
        "table", POLICY_TABLE,
    )


def assert_generic_handover_unchanged(namespace, generic_id, dns_state, nmcli_calls):
    assert_managed_state_absent(generic_id)
    if managed_foreign_state(namespace) != (True, True) or dns_state.exists():
        raise RuntimeError("Unverified generic VPN was changed during handover")
    generic_calls = helper_smoke.read_dns_calls(nmcli_calls)
    address_query = [
        "--escape", "no", "--get-values", "IP4.ADDRESS,IP6.ADDRESS",
        "connection", "show", "--active", "uuid", MANAGED_UUID,
    ]
    if address_query not in generic_calls:
        raise RuntimeError("Unverified generic VPN identity was not inspected")
    if ["connection", "down", "uuid", MANAGED_UUID] in generic_calls:
        raise RuntimeError("Unverified generic VPN was disconnected")


def activate_managed_wireguard_fixture(namespace):
    managed_ip(namespace, "link", "set", "dev", MANAGED_INTERFACE, "up")
    managed_ip(
        namespace, "-4", "route", "add", POLICY_PREFIX, "dev", MANAGED_INTERFACE,
        "table", POLICY_TABLE,
    )
    if managed_foreign_state(namespace) != (True, True):
        raise RuntimeError("The managed VPN fixture was not fully installed")


def assert_declined_handover_unchanged(namespace, route_id, dns_state, nmcli_calls):
    if managed_foreign_state(namespace) != (True, True):
        raise RuntimeError("Declined managed VPN handover changed its interface, route, or policy rule")
    assert_managed_network_state(namespace, clean=True)
    assert_managed_state_absent(route_id)
    if dns_state.exists():
        raise RuntimeError("Declined managed VPN handover changed DNS state")
    nm_calls = helper_smoke.read_dns_calls(nmcli_calls)
    if ["connection", "down", "uuid", MANAGED_UUID] in nm_calls:
        raise RuntimeError("Declined managed VPN handover disconnected the active connection")


def assert_failed_handover_rolled_back(namespace, route_id, dns_state, nmcli_calls, resolver_calls):
    assert_managed_network_state(namespace, clean=True)
    assert_managed_state_absent(route_id)
    if managed_foreign_state(namespace) != (True, True):
        raise RuntimeError("DNS failure did not restore the managed VPN interface, route, and rule")
    if dns_state.exists():
        raise RuntimeError("DNS failure left the Ozero resolver state applied")
    failed_calls = helper_smoke.read_dns_calls(nmcli_calls)
    if ["connection", "down", "uuid", MANAGED_UUID] not in failed_calls:
        raise RuntimeError("DNS failure was injected before managed handover")
    if ["connection", "up", "uuid", MANAGED_UUID] not in failed_calls:
        raise RuntimeError("DNS failure did not restore the managed VPN connection")
    assert_dns_rollback_calls(helper_smoke.read_dns_calls(resolver_calls))


def assert_handover_connected(namespace, nmcli_calls):
    assert_managed_network_state(namespace, clean=False)
    if managed_foreign_state(namespace) != (False, False):
        raise RuntimeError("Managed VPN routes remained after successful handover")
    if managed_route_table(namespace, "-4", helper_smoke.ROUTE_TABLE) == []:
        raise RuntimeError("Ozero tunnel routes were not activated after managed handover")
    nm_down = helper_smoke.read_dns_calls(nmcli_calls)
    if ["connection", "down", "uuid", MANAGED_UUID] not in nm_down:
        raise RuntimeError("The installed helper did not disconnect the managed VPN fixture")


def assert_managed_wireguard_restored(namespace, nmcli_calls):
    nm_calls = helper_smoke.read_dns_calls(nmcli_calls)
    if ["connection", "up", "uuid", MANAGED_UUID] not in nm_calls:
        raise RuntimeError("The installed helper did not restore the managed VPN fixture")
    restored = managed_route_table(namespace, "-4", helper_smoke.FOREIGN_ROUTE_TABLE)
    if not any(route.get("dev") == MANAGED_INTERFACE for route in restored):
        raise RuntimeError("The managed VPN WireGuard route was not restored")


def assert_handover_tunnel_clean(namespace, tunnel_id, route_id, dns_state):
    assert_managed_state_absent(tunnel_id, route_id)
    assert_managed_interface_absent(namespace, "ozero-fptn")
    if not managed_route_table(namespace, "-4", helper_smoke.FOREIGN_ROUTE_TABLE):
        raise RuntimeError("The helper EOF cleanup removed the restored managed VPN fixture")
    if dns_state.exists():
        raise RuntimeError("Clean retry DNS state remained after route stop")


class Replay:
    def __init__(self, launcher, output_dir):
        self.launcher = launcher.resolve(strict=True)
        self.output_dir = output_dir.resolve()
        self.output_dir.mkdir(parents=True, exist_ok=True)
        self.uid = os.getuid()
        self.user_name = pwd.getpwuid(self.uid).pw_name
        self.home = Path(pwd.getpwuid(self.uid).pw_dir)
        self.results = []
        self.stage_home_root = None

    def safe(self, value):
        replacements = [
            (str(self.launcher), "<launcher>"),
            (str(self.home), "<runner-home>"),
            (self.user_name, "<runner-user>"),
            (str(self.output_dir), "<output-dir>"),
        ]
        if self.stage_home_root is not None:
            replacements.append((str(self.stage_home_root), "<stage-temp>"))
        return sanitized(value, replacements)

    def record(self, name, action):
        result = {"name": name, "status": "failed", "details": ""}
        log = self.output_dir / (name + ".log")
        before_leases = None
        try:
            before_leases = lease_snapshot()
            result["details"] = action(log)
            result["status"] = "passed"
        except Exception as failure:
            result["details"] = self.safe(type(failure).__name__ + ": " + str(failure))
            with log.open("a", encoding="utf-8") as stream:
                stream.write("\nREPLAY_SCENARIO_FAILURE=" + result["details"] + "\n")
        try:
            after_leases = lease_snapshot()
            if before_leases is not None:
                leaked = sorted(after_leases - before_leases)
                if leaked:
                    result["status"] = "failed"
                    result["details"] += "; helper lease residue detected"
                    with log.open("a", encoding="utf-8") as stream:
                        stream.write("\nHELPER_LEASE_RESIDUE=" + ", ".join(leaked) + "\n")
        except Exception as failure:
            result["status"] = "failed"
            result["details"] += "; lease cleanup verification failed: " + type(failure).__name__
        self.results.append(result)
        print(name + ": " + result["status"] + (" — " + result["details"] if result["details"] else ""), flush=True)

    def helper_cleanup(self, log):
        status, output, timed_out = run_capture(
            sudo(sys.executable, HELPER_CLEANUP_SMOKE, "--owner-uid", str(self.uid)),
            timeout=300,
        )
        log.write_text(self.safe(output), encoding="utf-8")
        if timed_out or status != 0 or "OZERO_LINUX_DEB_HELPER_CLEANUP_OK" not in output:
            raise RuntimeError("Installed helper rollback/conflict replay did not complete successfully")
        return "installed helper rollback and unmanaged real-TUN conflict"

    def managed_handover(self, log):
        namespace = None
        broker = None
        active_ids = []
        overlay_root = self.stage_home_root / "managed-overlay"
        fixture_dir = self.stage_home_root / "managed-fixture"
        stderr_path = self.stage_home_root / "managed-helper-stderr.log"
        release = self.stage_home_root / "managed-release"
        try:
            nmcli_calls, resolver_calls, fail_domain, dns_state, resolvectl_shim = prepare_managed_overlay(
                fixture_dir, overlay_root,
            )
            namespace = create_namespace()
            setup_loopback_namespace(namespace)
            broker = start_managed_broker(namespace, self.uid, resolvectl_shim, overlay_root, stderr_path)
            tunnel_id = str(uuid.uuid4())
            tunnel = broker.request(
                "start",
                tunnel_id,
                {"version": 1, "mode": "fptn-tun", "interfaceName": "ozero-fptn"},
            )
            if tunnel.get("ok") is not True:
                raise RuntimeError("Installed helper could not create the handover target TUN")
            active_ids.append(tunnel_id)
            install_generic_handover_routes(namespace)
            # A generic VPN row cannot establish ownership of this persistent TUN.
            generic_vpn = fixture_dir / "generic-vpn"
            generic_vpn.touch()
            generic_id = str(uuid.uuid4())
            generic = broker.request("start", generic_id, managed_route_plan(consent=True, namespace=namespace))
            assert_handover_declined(generic)
            assert_generic_handover_unchanged(namespace, generic_id, dns_state, nmcli_calls)
            generic_vpn.unlink()
            managed_ip(namespace, "link", "del", "dev", MANAGED_INTERFACE)
            managed_ip(namespace, "link", "add", "dev", MANAGED_INTERFACE, "type", "wireguard")
            activate_managed_wireguard_fixture(namespace)

            route_id = str(uuid.uuid4())
            declined = broker.request("start", route_id, managed_route_plan(consent=False, namespace=namespace))
            assert_handover_declined(declined)
            assert_declined_handover_unchanged(namespace, route_id, dns_state, nmcli_calls)

            fail_domain.touch()
            failed = broker.request("start", route_id, managed_route_plan(consent=True, namespace=namespace))
            assert_dns_handover_failure(failed)
            assert_failed_handover_rolled_back(namespace, route_id, dns_state, nmcli_calls, resolver_calls)

            fail_domain.unlink()
            started = broker.request("start", route_id, managed_route_plan(consent=True, namespace=namespace))
            if started.get("ok") is not True:
                raise RuntimeError("Clean retry did not connect after managed handover DNS rollback")
            active_ids.append(route_id)
            assert_handover_connected(namespace, nmcli_calls)

            stopped = broker.request("stop", route_id, None)
            if stopped.get("ok") is not True:
                raise RuntimeError("Installed helper could not stop the route lease after handover")
            active_ids.remove(route_id)
            assert_managed_network_state(namespace, clean=True)
            if managed_foreign_state(namespace) != (True, True):
                raise RuntimeError("The managed VPN fixture was not restored after Ozero stopped")
            assert_managed_wireguard_restored(namespace, nmcli_calls)

            stopped_tunnel = broker.request("stop", tunnel_id, None)
            if stopped_tunnel.get("ok") is not True:
                raise RuntimeError("Installed helper could not stop the handover test TUN")
            active_ids.remove(tunnel_id)
            release.touch()
            helper_smoke.close_broker(broker, release)
            broker = None
            assert_handover_tunnel_clean(namespace, tunnel_id, route_id, dns_state)
            return (
                "installed helper refused without consent, rolled back failed DNS handover, "
                "retried cleanly, and restored NetworkManager"
            )
        finally:
            self._cleanup_managed_handover(
                log, broker, active_ids, release, namespace, overlay_root, stderr_path, sys.exc_info()[1],
            )

    def _cleanup_managed_handover(
        self, log, broker, active_ids, release, namespace, overlay_root, stderr_path, failure_before_cleanup,
    ):
        cleanup_errors = []
        if broker is not None:
            for lease_id in reversed(active_ids):
                try:
                    broker.request("stop", lease_id, None, timeout=15)
                except Exception as failure:
                    cleanup_errors.append("lease stop: " + type(failure).__name__)
            try:
                release.touch()
                helper_smoke.close_broker(broker, release)
            except Exception as failure:
                cleanup_errors.append("broker stop: " + type(failure).__name__)
                kill_process_group(broker.process)
        if namespace is not None:
            try:
                cleanup_namespace(namespace)
            except Exception as failure:
                cleanup_errors.append("namespace cleanup: " + type(failure).__name__)
        remove_status, _, remove_timeout = run_capture(sudo("rm", "-rf", overlay_root), timeout=15)
        if remove_timeout or remove_status != 0:
            cleanup_errors.append("overlay cleanup failed")
        if stderr_path.is_file():
            with log.open("a", encoding="utf-8") as stream:
                stream.write("\nBROKER_STDERR_BEGIN\n")
                stream.write(self.safe(stderr_path.read_text(encoding="utf-8", errors="replace")))
                stream.write("\nBROKER_STDERR_END\n")
        if cleanup_errors:
            with log.open("a", encoding="utf-8") as stream:
                stream.write("\nCLEANUP_ERRORS=" + ", ".join(cleanup_errors) + "\n")
            original = (
                " after " + type(failure_before_cleanup).__name__ + ": " + str(failure_before_cleanup)
                if failure_before_cleanup is not None else ""
            )
            raise RuntimeError("Managed handover cleanup was incomplete" + original)

    def launcher_stage(self, log, *, policy_fixture=None):
        namespace = None
        stage_name = policy_fixture or "clean"
        stage_home = self.stage_home_root / stage_name
        stage_home.mkdir(mode=0o700, parents=True, exist_ok=True)
        (stage_home / "tmp").mkdir(mode=0o700, exist_ok=True)
        replacements = (
            (str(self.launcher), "<launcher>"),
            (str(self.home), "<runner-home>"),
            (self.user_name, "<runner-user>"),
        )
        command_output = ""
        status = 1
        timed_out = False
        copied_logs = []
        baseline_policy = None
        final_policy = None
        try:
            namespace = create_namespace()
            setup_loopback_namespace(namespace)
            if policy_fixture is not None:
                install_policy_fixture(namespace, policy_fixture)
            baseline_policy = routing_policy_snapshot(namespace)
            command = launcher_command(namespace, self.launcher, stage_home, self.user_name)
            status, command_output, timed_out = run_capture(command, timeout=180)
        finally:
            log.write_text(sanitized(command_output, replacements), encoding="utf-8")
            try:
                if namespace is not None and baseline_policy is not None:
                    final_policy = routing_policy_snapshot(namespace)
            finally:
                try:
                    if namespace is not None:
                        cleanup_namespace(namespace)
                finally:
                    copied_logs = copy_desktop_logs(
                        stage_home,
                        self.output_dir / "logs" / stage_name,
                        replacements,
                    )
        lines = error_lines(copied_logs)
        report_errors(
            self.output_dir,
            stage_name,
            lines,
            policy_conflict=policy_fixture in {"effective-ipv4", "effective-ipv6"},
            typed_policy_marker=POLICY_CODE_MARKER in command_output.splitlines(),
        )
        if baseline_policy is not None and final_policy != baseline_policy:
            raise RuntimeError("Installed app changed pre-existing IPv4 or IPv6 routing policy")

        return self.assess_launcher_stage(policy_fixture, status, command_output, timed_out, lines)

    def assess_launcher_stage(self, policy_fixture, status, command_output, timed_out, lines):
        if timed_out:
            raise RuntimeError("Installed launcher scenario timed out")
        if policy_fixture in {"effective-ipv4", "effective-ipv6"}:
            expected_detail = (
                "No active tunnel was identified for IPv6 priority 9000"
                if policy_fixture == "effective-ipv6" else None
            )
            return assess_policy_refusal(status, command_output, lines, expected_detail=expected_detail)

        if status != 0 or VPN_MARKER not in command_output:
            raise RuntimeError("Installed app VPN lifecycle and traffic smoke did not complete")
        classified = classify_logged_errors(lines)
        unexpected = [line for label, line in classified if label == "unexpected"]
        if unexpected:
            raise RuntimeError("Successful installed VPN lifecycle logged unexpected ERROR entries")
        if policy_fixture == "harmless-empty-and-nop":
            return (
                "installed app routed controlled IPv4 and IPv6 traffic while preserving empty custom lookups "
                "and inert nop rules"
            )
        if policy_fixture == "tailscale-no-exit":
            return (
                "installed app routed controlled IPv4/IPv6 traffic and preserved Tailscale's "
                "5210/5230/5250/5270 rules and non-exit table 52 routes"
            )
        return "installed app connected, routed IPv4/IPv6 traffic, disconnected, and restored namespace; " + \
            str(sum(label == "expected_loopback_baseline" for label, _ in classified)) + \
            " loopback-only sing-box ERROR logged as expected baseline"

    def run(self):
        with tempfile.TemporaryDirectory(prefix="ozero-linux-deb-replay-") as temporary:
            self.stage_home_root = Path(temporary)
            self.record(
                "package-srs-native-decoder",
                lambda log: self.package_ruleset_decoder(log),
            )
            self.record("helper-cleanup", self.helper_cleanup)
            self.record("managed-handover", self.managed_handover)
            self.record(
                "app-policy-conflict",
                lambda log: self.launcher_stage(log, policy_fixture="effective-ipv4"),
            )
            self.record(
                "app-harmless-policy-traffic",
                lambda log: self.launcher_stage(log, policy_fixture="harmless-empty-and-nop"),
            )
            self.record(
                "app-ipv6-effective-policy-refusal",
                lambda log: self.launcher_stage(log, policy_fixture="effective-ipv6"),
            )
            self.record(
                "app-tailscale-mesh-traffic",
                lambda log: self.launcher_stage(log, policy_fixture="tailscale-no-exit"),
            )
            self.record("app-vpn-lifecycle", lambda log: self.launcher_stage(log))
        return self.write_summary()

    def package_ruleset_decoder(self, log):
        result = check_packaged_rulesets(self.stage_home_root)
        log.write_text(result + "\n", encoding="utf-8")
        return result

    def write_summary(self):
        summary = {
            "formatVersion": 1,
            "launcher": "<installed-package-launcher>",
            "environment": "Ubuntu 22.04 CI approximation of Mint; isolated network namespaces",
            "scope": [
                "Installed helper non-destructive conflict with a real unmanaged TUN",
                "Installed helper rejected an unverified generic VPN, refused WireGuard handover without consent, "
                "restored after DNS rollback, and retried",
                "Installed app routed IPv4 and IPv6 with empty custom lookup and inert nop rules preserved",
                "Installed app refused an effective IPv6 lookup without mutating foreign policy",
                "Installed app routed controlled IPv4/IPv6 traffic with non-exit Tailscale RPDB rules and table 52",
                "Installed native sing-box decoded all 38 bundled and 252 regional SRS files in one check",
                "Installed app clean traffic and lifecycle in a fresh loopback-only namespace",
                "Full Karing UI integration is not exercised",
            ],
            "scenarios": self.results,
            "passed": sum(result["status"] == "passed" for result in self.results),
            "failed": sum(result["status"] != "passed" for result in self.results),
        }
        (self.output_dir / "summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
        lines = [
            "Installed Debian VPN replay",
            "Environment: Ubuntu 22.04 CI approximation of Mint; isolated network namespaces",
            "Scope: helper real-TUN conflict, managed handover consent/DNS rollback/retry, native SRS decoding, "
            "app RPDB refusal, preserved Tailscale mesh policy with IPv4/IPv6 traffic, clean lifecycle",
            "Not exercised: full Karing UI integration; handover is exercised through the installed helper broker",
            "Scenarios:",
        ]
        lines.extend(
            "- {name}: {status} — {details}".format(**result)
            for result in self.results
        )
        lines.append("Totals: {passed} passed, {failed} failed".format(**summary))
        (self.output_dir / "summary.txt").write_text("\n".join(lines) + "\n", encoding="utf-8")
        return summary["failed"] == 0


def report_errors(output_dir, scenario, lines, *, policy_conflict=False, typed_policy_marker=False):
    if not lines:
        (output_dir / (scenario + "-errors.txt")).write_text("No persistent ERROR entries.\n", encoding="utf-8")
        return
    classified = (
        classify_policy_errors(lines, typed_policy_marker=typed_policy_marker)
        if policy_conflict
        else classify_logged_errors(lines)
    )
    report = "\n".join(f"[{label}] {line}" for label, line in classified) + "\n"
    (output_dir / (scenario + "-errors.txt")).write_text(report, encoding="utf-8")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--launcher", type=Path, required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    arguments = parser.parse_args(argv)
    if os.geteuid() == 0:
        parser.error("run as the normal package owner; the harness uses passwordless sudo")
    if not arguments.launcher.is_file() or not os.access(arguments.launcher, os.X_OK):
        parser.error("--launcher must be an executable installed package launcher")
    if not shutil_which("sudo") or not shutil_which("runuser"):
        parser.error("sudo and runuser are required")

    replay = Replay(arguments.launcher, arguments.output_dir)
    passed = replay.run()
    return 0 if passed else 1


def shutil_which(program):
    for directory in os.environ.get("PATH", "").split(os.pathsep):
        candidate = Path(directory) / program
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return str(candidate)
    return None


if __name__ == "__main__":
    sys.exit(main())
