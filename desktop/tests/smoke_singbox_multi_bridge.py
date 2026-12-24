#!/usr/bin/env python3
"""Prove two simultaneous native sing-box Bridge outbounds use different isolated peers.

Run only in a throwaway network namespace; even an unexpected cleanup failure
cannot change the CI host's route tables. This tests the actual native engine,
not provider credentials or a live FPTN/URnetwork account.
"""

import argparse
import json
import os
from pathlib import Path
import sys
import tempfile
import time
import subprocess

from smoke_singbox_bridge_fakeip import (
    NETWORK_HELPER as helper, build_config, dns_query, fetch, interface_exists,
    namespace_exists, run, start_http, stop_process, wait_for_http, wait_for_interface_up,
    verify_bridge_egress_route, verify_bridge_slots_clean, recent_process_log,
    install_tunnel_capture_guard, remove_tunnel_capture_guard, assert_blocked,
    FAKE_IPV4_RANGE, DNS_IPV4, TUN_IPV4,
)

PEERS = (
    ("ozero-group-peer-a", "ozbh8101", "ozbp8101", "10.251.1.1", "10.251.1.2",
     "first.test", b"ozero-native-group-first"),
    ("ozero-group-peer-b", "ozbh8102", "ozbp8102", "10.251.2.1", "10.251.2.2",
     "second.test", b"ozero-native-group-second"),
)
TUN = "ozero-grptest"
TABLES = (20300, 20301)


def create_peer(peer, created):
    namespace, host, device, host_ip, peer_ip, _, _ = peer
    if namespace_exists(namespace):
        raise RuntimeError("A group smoke peer namespace already exists")
    run(["ip", "netns", "add", namespace])
    created.append(namespace)
    run(["ip", "link", "add", host, "type", "veth", "peer", "name", device])
    run(["ip", "link", "set", device, "netns", namespace])
    run(["ip", "addr", "add", host_ip + "/24", "dev", host])
    run(["ip", "link", "set", host, "up"])
    run(["ip", "-n", namespace, "addr", "add", peer_ip + "/24", "dev", device])
    run(["ip", "-n", namespace, "link", "set", device, "up"])
    run(["ip", "-n", namespace, "link", "set", "lo", "up"])
    run(["ip", "-n", namespace, "route", "add", "172.20.0.0/30", "via", host_ip])


def group_config():
    config = build_config(TUN, "bridge", PEERS[0][1], TABLES[0], 18000)
    config["log"]["level"] = "warn"
    # Match the production outbound shape: interface-bound, distinct table/rule
    # pairs, and automatic native Bridge interface names.
    config["outbounds"][0].pop("bridge_name")
    config["outbounds"].insert(1, {
        "type": "bridge", "tag": "bridge2", "interface": PEERS[1][1],
        "iproute2_table_index": TABLES[1], "iproute2_rule_index": 18002,
    })
    config["inbounds"][0]["address"] = [TUN_IPV4]
    config["dns"]["servers"][1]["predefined"] = {peer[5]: [peer[4]] for peer in PEERS}
    config["dns"]["rules"] = [{"domain": [peer[5] for peer in PEERS], "action": "route", "server": "fakeip"}]
    config["route"]["rules"] = [
        {"protocol": ["dns"], "action": "hijack-dns"},
        {"port": [53], "action": "hijack-dns"},
        {"action": "resolve", "server": "hosts"},
        {"domain": [PEERS[0][5]], "action": "route", "outbound": "bridge", "preferred_by": ["bridge"]},
        {"domain": [PEERS[1][5]], "action": "route", "outbound": "bridge2", "preferred_by": ["bridge2"]},
    ]
    return config


def observe_egress(table, peer, process, log):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        if process.poll() is not None:
            break
        try:
            rules = helper.bridge_route_table_rules(table, 4)
            matched = [
                rule["iif"] for rule in rules
                if rule.get("iif") and str(rule.get("table", rule.get("lookup"))) == str(table)
            ]
            if len(matched) == 1 and interface_exists(matched[0]):
                verify_bridge_egress_route(peer[4], matched[0], peer[1], table, 4, log_file=log)
                return matched[0]
        except RuntimeError:
            pass
        time.sleep(0.15)
    raise RuntimeError(f"Bridge table {table} did not bind {peer[1]}: {recent_process_log(log)}")


def fetch_exact(fake_ip, peer):
    deadline = time.monotonic() + 12
    while time.monotonic() < deadline:
        try:
            response = fetch(fake_ip, peer[5])
        except OSError:
            time.sleep(0.2)
            continue
        if response.endswith(peer[6]):
            return
        if response:
            raise RuntimeError(f"Traffic for {peer[5]} reached the wrong peer: {response[-250:]!r}")
        time.sleep(0.2)
    raise RuntimeError(f"Traffic for {peer[5]} did not recover through its selected native Bridge")


def inside(executable):
    helper.validate_bridge_route_tables_available({"bridgeRouteTables": list(TABLES)})
    created = []
    servers = []
    process = None
    guard = []
    routes = []
    # No host Internet route exists in this namespace. A dummy default gives
    # sing-box's normal interface discovery an isolated, harmless device.
    run(["ip", "link", "set", "lo", "up"])
    run(["ip", "link", "add", "ozdummy0", "type", "dummy"])
    run(["ip", "addr", "add", "198.51.100.1/24", "dev", "ozdummy0"])
    run(["ip", "link", "set", "ozdummy0", "up"])
    run(["ip", "route", "add", "default", "dev", "ozdummy0"])
    try:
        for peer in PEERS:
            create_peer(peer, created)
            server = start_http(peer[0], peer[4], peer[6])
            servers.append(server)
            wait_for_http(server, peer[4])
        with tempfile.TemporaryDirectory(prefix="ozero-multi-bridge-") as directory, tempfile.TemporaryFile(mode="w+b") as log:
            settings = Path(directory) / "config.json"
            settings.write_text(json.dumps(group_config()))
            run([executable, "check", "-c", str(settings)])
            process = subprocess.Popen([executable, "run", "-c", str(settings)],
                                       stdin=subprocess.DEVNULL, stdout=log, stderr=subprocess.STDOUT)
            try:
                wait_for_interface_up(TUN, process, log)
                install_tunnel_capture_guard(guard, TUN)
                for prefix in [FAKE_IPV4_RANGE, DNS_IPV4 + "/32"]:
                    run(["ip", "-4", "route", "add", prefix, "dev", TUN])
                    routes.append(prefix)
                bridge_names = [observe_egress(table, peer, process, log) for table, peer in zip(TABLES, PEERS)]
                if len(set(bridge_names)) != len(TABLES):
                    raise RuntimeError("The native Bridge outbounds unexpectedly share one interface")
                fake_ips = [dns_query(peer[5], 1, DNS_IPV4) for peer in PEERS]
                for fake_ip, peer in zip(fake_ips, PEERS):
                    fetch_exact(fake_ip, peer)
                # A different egress becoming unavailable must not silently substitute another.
                run(["ip", "link", "set", PEERS[1][1], "down"])
                assert_blocked(fake_ips[1], PEERS[1][5], process)
                fetch_exact(fake_ips[0], PEERS[0])
                run(["ip", "link", "set", PEERS[1][1], "up"])
                observe_egress(TABLES[1], PEERS[1], process, log)
                fetch_exact(fake_ips[1], PEERS[1])
            except Exception as failure:
                raise RuntimeError(f"{failure}; sing-box: {recent_process_log(log)}") from failure
            finally:
                for prefix in reversed(routes):
                    run(["ip", "-4", "route", "del", prefix, "dev", TUN], check=False)
                stop_process(process)
                for table in reversed(TABLES):
                    helper.cleanup_bridge_route_table(table)
                    verify_bridge_slots_clean(table, 18000 + (table - TABLES[0]) * 2)
                remove_tunnel_capture_guard(guard, TUN)
                if any(interface_exists(name) for name in (TUN, "bridge0", "bridge1")):
                    raise RuntimeError("Native Bridge or policy TUN interface remains after stop")
    finally:
        for process in reversed(servers):
            stop_process(process)
        for namespace in reversed(created):
            run(["ip", "netns", "del", namespace], check=False)
    print("OZERO_NATIVE_MULTI_BRIDGE_TRAFFIC_AND_CLEANUP_OK")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--singbox", required=True)
    parser.add_argument("--inside", action="store_true")
    arguments = parser.parse_args()
    executable = str(Path(arguments.singbox).resolve())
    if arguments.inside:
        inside(executable)
        return
    if os.geteuid() != 0:
        raise SystemExit("The native multi-Bridge smoke requires an isolated root CI runner")
    namespace = "ozero-native-group-test"
    if namespace_exists(namespace):
        raise RuntimeError("Refusing to reuse an existing native smoke namespace")
    run(["ip", "netns", "add", namespace])
    try:
        result = subprocess.run(
            ["ip", "netns", "exec", namespace, sys.executable, str(Path(__file__).resolve()),
             "--singbox", executable, "--inside"], check=False,
        )
        if result.returncode:
            raise RuntimeError(f"Native multi-Bridge smoke failed with status {result.returncode}")
    finally:
        run(["ip", "netns", "del", namespace])


if __name__ == "__main__":
    main()
