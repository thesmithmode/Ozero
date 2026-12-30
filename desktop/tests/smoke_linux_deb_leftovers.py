#!/usr/bin/env python3
"""Fail if a removed or purged Ozero package left network state or files behind.

Checks interfaces, policy rules, the Ozero route table, the nftables DNS table, the
runtime lease directory and package-owned paths. Run as root after apt purge.
"""

import argparse
import importlib.machinery
import importlib.util
import json
import os
import subprocess
import sys
from pathlib import Path

HELPER_SOURCE = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
PACKAGE_PATHS = (
    "/opt/ozero",
    "/usr/libexec/ozero",
    "/usr/share/polkit-1/actions/org.ozero.vpn.policy",
    "/usr/share/applications/ozero-Ozero.desktop",
    "/usr/share/icons/hicolor/192x192/apps/ozero-Ozero.png",
    "/usr/share/icons/hicolor/scalable/apps/ozero-Ozero.svg",
)


def load_helper_constants():
    loader = importlib.machinery.SourceFileLoader("ozero_helper_constants", str(HELPER_SOURCE))
    spec = importlib.util.spec_from_loader(loader.name, loader)
    module = importlib.util.module_from_spec(spec)
    loader.exec_module(module)
    return module


def ip_json(*arguments):
    result = subprocess.run(["ip", "-j", *arguments], capture_output=True, text=True, timeout=10, check=False)
    if result.returncode != 0:
        return []
    return json.loads(result.stdout or "[]")


def route_leftovers(helper):
    reserved = {helper.BYPASS_PRIORITY, helper.MARK_PRIORITY, helper.TUNNEL_PRIORITY}
    for family in ("-4", "-6"):
        for rule in ip_json(family, "rule", "show"):
            if rule.get("priority") in reserved or str(rule.get("table")) == str(helper.ROUTE_TABLE):
                yield f"policy rule {rule} remains"
        if ip_json(family, "route", "show", "table", str(helper.ROUTE_TABLE)):
            yield f"route table {helper.ROUTE_TABLE} ({family}) is not empty"


def find_leftovers(helper, removed):
    problems = []
    for link in ip_json("link", "show"):
        name = link.get("ifname", "")
        if name.startswith("ozero"):
            problems.append(f"interface {name} remains")
    problems.extend(route_leftovers(helper))
    nft = getattr(helper, "NFT_PATH", "/usr/sbin/nft")
    if os.path.exists(nft):
        table = getattr(helper, "NFT_DNS_TABLE", "ozero_dns")
        listed = subprocess.run([nft, "list", "table", "inet", table], capture_output=True, timeout=10, check=False)
        if listed.returncode == 0:
            problems.append(f"nftables table inet {table} remains")
    state = Path(helper.STATE_DIRECTORY)
    if state.is_dir():
        leases = sorted(path.name for path in state.iterdir() if path.suffix == ".json")
        if leases:
            problems.append(f"lease files remain in {state}: {leases}")
    if removed:
        for path in PACKAGE_PATHS:
            if os.path.lexists(path):
                problems.append(f"package path {path} remains")
    return problems


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--after-purge", action="store_true", help="also require package files to be gone")
    args = parser.parse_args(argv)
    problems = find_leftovers(load_helper_constants(), args.after_purge)
    for problem in problems:
        print(f"::error title=Ozero leftover::{problem}")
    if problems:
        return 1
    print("OZERO_NO_LEFTOVERS_OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
