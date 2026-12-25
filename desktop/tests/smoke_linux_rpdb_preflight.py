#!/usr/bin/env python3
import importlib.machinery
import importlib.util
import os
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
    subprocess.run(
        [IP_PATH, *arguments],
        check=True,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )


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


def assert_lan_and_cgnat_rules_are_inert():
    run_ip(["link", "add", "dev", "lan0", "type", "dummy"])
    run_ip(["address", "add", "192.168.1.2/24", "dev", "lan0"])
    run_ip(["link", "set", "dev", "lan0", "up"])
    run_ip(["link", "add", "dev", "tailscale0", "type", "dummy"])
    run_ip(["address", "add", "100.64.0.2/32", "dev", "tailscale0"])
    run_ip(["link", "set", "dev", "tailscale0", "up"])
    run_ip(["route", "add", "100.64.0.0/10", "dev", "tailscale0", "table", "52"])
    run_ip(["-4", "rule", "add", "priority", "9000", "fwmark", "0x80000/0xff0000", "lookup", "52"])
    run_ip(["-4", "rule", "add", "priority", "9001", "lookup", "main", "suppress_prefixlength", "0"])
    try:
        helper.validate_route_network_state(INTERFACE)
    finally:
        run_ip(["-4", "rule", "del", "priority", "9001", "lookup", "main", "suppress_prefixlength", "0"])
        run_ip(["-4", "rule", "del", "priority", "9000", "fwmark", "0x80000/0xff0000", "lookup", "52"])
        run_ip(["route", "del", "100.64.0.0/10", "dev", "tailscale0", "table", "52"])


def inside_namespace():
    if os.geteuid() != 0:
        raise RuntimeError("This route preflight smoke must run as root in its temporary namespace")
    run_ip(["link", "add", "dev", INTERFACE, "type", "dummy"])
    run_ip(["link", "set", "dev", INTERFACE, "up"])
    with mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None):
        helper.validate_route_network_state(INTERFACE)
        assert_preflight_accepts_inert_rules()
        assert_lan_and_cgnat_rules_are_inert()
        assert_preflight_rejects_rule("-4")
        assert_preflight_rejects_rule("-6")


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
