#!/usr/bin/env python3
import importlib.machinery
import importlib.util
import os
from pathlib import Path
import subprocess
import sys
import uuid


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
    priorities = []
    try:
        for priority in range(9000, 9011):
            run_ip([family, "rule", "add", "priority", str(priority), "table", "2022"])
            priorities.append(priority)
        before = (
            helper.query_ip_json([family, "rule", "show"]),
            helper.query_ip_json([family, "route", "show", "table", "2022"], allow_missing=True),
            helper.query_ip_json([family, "route", "show", "table", str(helper.ROUTE_TABLE)], allow_missing=True),
        )
        try:
            helper.validate_route_network_state(INTERFACE)
        except helper.HelperError as failure:
            if "Disconnect the other VPN and retry" not in str(failure):
                raise RuntimeError("The early policy rule failed for an unexpected reason") from failure
        else:
            raise RuntimeError("The Karing-like policy rules bypassed the Ozero tunnel preflight")
        after = (
            helper.query_ip_json([family, "rule", "show"]),
            helper.query_ip_json([family, "route", "show", "table", "2022"], allow_missing=True),
            helper.query_ip_json([family, "route", "show", "table", str(helper.ROUTE_TABLE)], allow_missing=True),
        )
        if after != before:
            raise RuntimeError("The route preflight changed existing policy rules or routes")
    finally:
        for priority in reversed(priorities):
            run_ip([family, "rule", "del", "priority", str(priority), "table", "2022"])


def inside_namespace():
    if os.geteuid() != 0:
        raise RuntimeError("This route preflight smoke must run as root in its temporary namespace")
    run_ip(["link", "add", "dev", INTERFACE, "type", "dummy"])
    run_ip(["link", "set", "dev", INTERFACE, "up"])
    helper.validate_route_network_state(INTERFACE)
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
    print("Linux RPDB preflight smoke passed: Karing-like IPv4/IPv6 rules were rejected without route changes")


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, subprocess.SubprocessError, helper.HelperError) as failure:
        detail = "Linux RPDB preflight smoke failed: " + type(failure).__name__ + ": " + str(failure)
        annotation = detail.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
        print(f"::error title=Linux RPDB preflight smoke::{annotation[:2048]}")
        print(detail, file=sys.stderr)
        sys.exit(1)
