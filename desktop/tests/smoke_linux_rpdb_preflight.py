#!/usr/bin/env python3
import importlib.machinery
import importlib.util
import json
import os
import errno
import socket
from pathlib import Path
import subprocess
import sys
import uuid
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_rpdb_smoke", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)
IP_PATH = "/usr/sbin/ip"
INTERFACE = "ozero-rpdb"


def run_ip(arguments):
    return subprocess.run(
        [IP_PATH, *arguments],
        check=True,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    ).stdout


def assert_preflight_rejects_rule(family):
    run_ip([family, "rule", "add", "priority", "1000", "table", "main"])
    try:
        try:
            helper.validate_route_network_state(INTERFACE)
        except helper.HelperError as failure:
            if "An earlier routing policy rule can bypass the Ozero tunnel" not in str(failure):
                raise RuntimeError("The early policy rule failed for an unexpected reason") from failure
        else:
            raise RuntimeError("An early main-table rule bypassed the Ozero tunnel preflight")
    finally:
        run_ip([family, "rule", "del", "priority", "1000", "table", "main"])


def assert_preflight_accepts_inert_rules():
    run_ip(["-4", "rule", "add", "priority", "9001", "lookup", "2022", "suppress_prefixlength", "0"])
    run_ip(["-4", "rule", "add", "priority", "9010", "nop"])
    run_ip(["-4", "rule", "add", "priority", "9002", "goto", "9010"])
    try:
        helper.validate_route_network_state(INTERFACE)
    finally:
        run_ip(["-4", "rule", "del", "priority", "9002", "goto", "9010"])
        run_ip(["-4", "rule", "del", "priority", "9010", "nop"])
        run_ip(["-4", "rule", "del", "priority", "9001", "lookup", "2022", "suppress_prefixlength", "0"])


def configure_foreign_lan_and_cgnat_routes():
    # A route lookup with iif set exercises forwarding, which Debian disables
    # by default. Only enable it inside the disposable smoke network namespace.
    Path("/proc/sys/net/ipv4/ip_forward").write_text("1\n", encoding="ascii")
    run_ip(["link", "add", "dev", "lan0", "type", "dummy"])
    run_ip(["address", "add", "192.168.1.2/24", "dev", "lan0"])
    run_ip(["link", "set", "dev", "lan0", "up"])
    run_ip(["route", "add", "192.168.2.0/24", "via", "192.168.1.1", "dev", "lan0"])
    run_ip(["link", "add", "dev", "tailscale0", "type", "dummy"])
    run_ip(["address", "add", "100.64.0.2/32", "dev", "tailscale0"])
    run_ip(["link", "set", "dev", "tailscale0", "up"])
    run_ip(["-6", "address", "add", "fd00:1::2/128", "dev", "tailscale0", "nodad"])
    run_ip(["-6", "address", "add", "fd89::1/126", "dev", INTERFACE, "nodad"])
    run_ip(["route", "add", "100.64.0.0/10", "dev", "tailscale0", "table", "52"])
    run_ip(["-4", "rule", "add", "priority", "9000", "not", "fwmark", "0x80000/0xff0000", "lookup", "52"])
    run_ip(["-4", "rule", "add", "priority", "9001", "lookup", "main", "suppress_prefixlength", "0"])
    try:
        helper.validate_route_network_state(INTERFACE)
    except helper.ResidualRoutingPolicyError:
        pass
    else:
        raise RuntimeError("A routed LAN or CGNAT lookup was incorrectly treated as inert")
    if not helper.validate_route_network_state(INTERFACE, early_capture=True):
        raise RuntimeError("The routed foreign lookup did not request the early capture")


def install_early_capture_routes(plan):
    operations = helper.planned_route_operations(plan, early_capture=True)
    early = [op for op in operations if op["kind"].startswith("early_")]
    run_ip(["route", "add", "default", "dev", INTERFACE, "table", str(helper.ROUTE_TABLE)])
    run_ip(["-6", "route", "add", "2000::/3", "dev", INTERFACE, "table", str(helper.ROUTE_TABLE)])
    run_ip(["route", "add", "203.0.113.0/24", "dev", "tailscale0", "table", str(helper.TGWSS_ROUTE_TABLE)])
    run_ip(["rule", "add", "priority", str(helper.TGWSS_MARK_PRIORITY), "fwmark", str(helper.TGWSS_FWMARK),
            "lookup", str(helper.TGWSS_ROUTE_TABLE)])
    run_ip(["rule", "add", "priority", str(helper.MARK_PRIORITY), "fwmark", str(helper.FWMARK), "lookup", "main"])
    run_ip(["rule", "add", "priority", str(helper.TUNNEL_PRIORITY), "lookup", str(helper.ROUTE_TABLE)])
    for operation in early:
        run_ip(helper.early_local_rule_command(operation, "add"))

    for family in (4, 6):
        helper.require_early_local_guard(plan, family, include_capture=True)
        rules = helper.query_ip_json(["-N", "-" + str(family), "rule", "show"])
        for operation in (op for op in early if op["family"] == family):
            matches = [rule for rule in rules if helper.retained_early_local_rule_matches(rule, operation, family)]
            if len(matches) != 1:
                raise RuntimeError(f"An early local routing rule did not round-trip: {operation}")
    return early


def assert_bridge_probe_remains_local():
    probe = {"slot": 0, "interfaceName": "tailscale0", "early": True}
    for kind in ("guard", "local"):
        run_ip(helper.bridge_probe_route_command(probe, kind, "add"))
    run_ip(helper.bridge_probe_rule_command(probe, "add"))
    probe_result = json.loads(run_ip(["-j", "-6", "route", "get", "2000::", "oif", "tailscale0"]))
    if len(probe_result) != 1 or probe_result[0].get("type") != "local":
        raise RuntimeError("The owned IPv6 Bridge probe did not reach its local route")
    ordinary = json.loads(run_ip(["-j", "-6", "route", "get", "2000::"]))
    if len(ordinary) != 1 or ordinary[0].get("dev") != INTERFACE:
        raise RuntimeError("The Bridge probe exception captured ordinary local traffic")
    run_ip(helper.bridge_probe_rule_command(probe, "del"))
    for kind in ("local", "guard"):
        run_ip(helper.bridge_probe_route_command(probe, kind, "del"))


def ipv4_route_device(address, *selectors):
    result = json.loads(run_ip(["-j", "-4", "route", "get", address, *selectors]))
    if len(result) != 1 or not isinstance(result[0].get("dev"), str):
        raise RuntimeError("Route lookup did not report one device")
    return result[0]["dev"]


def assert_ipv4_capture_and_exemptions():
    # Unmarked LAN and CGNAT traffic must reach the policy classifier,
    # so even a BLOCK rule can evaluate it. Exemptions retain old routing.
    expected = [
        ("192.168.1.9", (), INTERFACE),
        ("192.168.2.9", (), INTERFACE),
        ("100.64.0.6", (), INTERFACE),
        ("8.8.8.8", (), INTERFACE),
        ("100.64.0.5", (), "tailscale0"),  # explicit endpoint bypass
        ("192.168.1.9", ("mark", str(helper.FWMARK)), "lan0"),
        ("192.168.1.9", ("mark", str(helper.FWMARK), "oif", "lan0"), "lan0"),
        ("203.0.113.6", ("mark", str(helper.TGWSS_FWMARK)), "tailscale0"),
        ("100.64.0.6", ("from", "192.168.1.9", "iif", "lan0"), "tailscale0"),
    ]
    for destination, selectors, expected_device in expected:
        actual = ipv4_route_device(destination, *selectors)
        if actual != expected_device:
            raise RuntimeError(f"Route {destination} {selectors}: expected {expected_device}, got {actual}")


def send_bound(address, interface, mark=0):
    # IPv4 can synthesize an on-link route for a bound socket even after
    # an unreachable RPDB action. Route queries cannot test the OUTPUT hook.
    # Verify actual packet delivery to the kernel, including exemptions and rollback.
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, interface.encode() + bytes(1))
        if mark:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_MARK, mark)
        try:
            return sock.sendto(b"probe", (address, 51423)) == 5
        except OSError as exc:
            if exc.errno not in (errno.EPERM, errno.EACCES, errno.ENETUNREACH, errno.EHOSTUNREACH):
                raise
            return False


def assert_bound_egress_guard(plan):
    owner = str(uuid.uuid4())
    guarded_plan = dict(plan, interfaceName=INTERFACE)
    digest = helper.apply_bound_egress(guarded_plan, owner)
    try:
        helper.require_bound_egress({"earlyLocalCapture": True, "uuid": owner, "boundGuardFingerprint": digest})
        for address, output in (("192.168.1.9", "lan0"), ("100.64.0.6", "tailscale0")):
            if send_bound(address, output):
                raise RuntimeError(f"Bound UDP packet to {address} bypassed the classifier via {output}")
        if not send_bound("192.168.1.9", "lan0", helper.FWMARK) or not send_bound("100.64.0.5", "tailscale0"):
            raise RuntimeError("The packet guard rejected an explicit Direct or endpoint exception")
    finally:
        helper.remove_owned_nft_table(helper.bound_egress_handle, owner, digest)


def assert_lan_and_cgnat_routes_are_captured():
    configure_foreign_lan_and_cgnat_routes()
    plan = {"bridgeRouteTables": [], "tunnelRoutes": ["0.0.0.0/1", "128.0.0.0/1", "2000::/3"],
            "bypassRoutes": ["100.64.0.5/32"], "bypassLan": False, "dnsServers": []}
    early = install_early_capture_routes(plan)
    assert_bridge_probe_remains_local()
    assert_ipv4_capture_and_exemptions()
    assert_bound_egress_guard(plan)
    for operation in reversed(early):
        run_ip(helper.early_local_rule_command(operation, "del"))
    if not send_bound("192.168.1.9", "lan0") or not send_bound("100.64.0.6", "tailscale0"):
        raise RuntimeError("Removing the guard did not restore bound UDP output")
    if ipv4_route_device("100.64.0.6") != "tailscale0" or ipv4_route_device("192.168.1.9") != "lan0":
        raise RuntimeError("Removing the early rules did not restore the original route precedence")


def inside_namespace():
    if os.geteuid() != 0:
        raise RuntimeError("This route preflight smoke must run as root in its temporary namespace")
    if os.path.samefile("/proc/self/ns/net", "/proc/1/ns/net"):
        raise RuntimeError("Refusing to change routing or forwarding in the initial network namespace")
    run_ip(["link", "set", "dev", "lo", "up"])
    run_ip(["link", "add", "dev", INTERFACE, "type", "dummy"])
    run_ip(["link", "set", "dev", INTERFACE, "up"])
    with mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None):
        helper.validate_route_network_state(INTERFACE)
        assert_preflight_accepts_inert_rules()
        assert_preflight_rejects_rule("-4")
        assert_preflight_rejects_rule("-6")
        assert_lan_and_cgnat_routes_are_captured()


def main():
    if len(sys.argv) == 2 and sys.argv[1] == "--inside":
        inside_namespace()
        return
    namespace = "ozero-rpdb-" + uuid.uuid4().hex[:12]
    try:
        subprocess.run([IP_PATH, "netns", "add", namespace], check=True)
        result = subprocess.run(
            [IP_PATH, "netns", "exec", namespace, sys.executable, str(Path(__file__).resolve()), "--inside"],
            check=False,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        if result.returncode != 0:
            output = (result.stdout or "")[-8000:]
            raise RuntimeError(
                f"The isolated Linux RPDB preflight smoke failed with exit {result.returncode}:\n{output}"
            )
    finally:
        subprocess.run(
            [IP_PATH, "netns", "del", namespace],
            check=False,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
    print("Linux RPDB preflight smoke passed: standard rules were accepted and earlier IPv4/IPv6 rules were rejected")


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, subprocess.SubprocessError, helper.HelperError) as failure:
        detail = "Linux RPDB preflight smoke failed: " + type(failure).__name__ + ": " + str(failure)
        annotation = detail.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
        print(f"::error title=Linux RPDB preflight smoke::{annotation[:2048]}")
        print(detail, file=sys.stderr)
        sys.exit(1)
