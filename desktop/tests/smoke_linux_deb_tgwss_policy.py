#!/usr/bin/python3
"""Installed secondary TGWSS full-fallback lab; real package, no external providers.

Public-looking destinations exist only on the isolated WireGuard peer.
This is not a live Telegram DC/WSS release attestation.
"""
import argparse
from contextlib import ExitStack
import ipaddress
import json
import os
from pathlib import Path
import pwd
import runpy
import select
import socket
import subprocess
from types import SimpleNamespace

policy = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_policy.py"))))
lab = policy.lab
require = policy.require
CLIENT_V6, PEER_V6 = "fd64:252::2", "fd64:252::1"
DESTINATIONS = ((socket.AF_INET, "93.184.216.34"), (socket.AF_INET6, "2606:4700:4700::1111"))
BRIDGE_DESTINATIONS = ((socket.AF_INET, "198.51.100.69"), (socket.AF_INET6, "2001:db8::69"))
PORT = 18080
RUN = ("/usr/bin/python3", "-I", "-B")


def marker(source, grouped):
    address = ipaddress.ip_address(source)
    if address in (ipaddress.ip_address(lab.CLIENT_IP), ipaddress.ip_address(CLIENT_V6)):
        return b"tg-warp"
    require(address == ipaddress.ip_address("192.0.2.129" if grouped else "192.0.2.1"),
            "Unexpected source at isolated TGWSS peer")
    return b"tg-physical"


def serve_peer(grouped=False):
    require(os.geteuid() != 0, "The isolated TGWSS peer must be unprivileged")
    with ExitStack() as stack:
        listeners = {}
        destinations = DESTINATIONS + (BRIDGE_DESTINATIONS if grouped else ())
        for family, address in destinations:
            tcp = stack.enter_context(socket.socket(family, socket.SOCK_STREAM))
            tcp.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            tcp.bind((address, PORT))
            tcp.listen(8)
            listeners[tcp] = ("tcp", address in {item[1] for item in BRIDGE_DESTINATIONS})
            udp = stack.enter_context(socket.socket(family, socket.SOCK_DGRAM))
            udp.bind((address, PORT))
            listeners[udp] = ("udp", address in {item[1] for item in BRIDGE_DESTINATIONS})
        print("ready", flush=True)
        while True:
            readable, _, _ = select.select(listeners, [], [], 180)
            require(readable, "Isolated TGWSS peer timed out")
            for listener in readable:
                protocol, bridge = listeners[listener]
                if protocol == "tcp":
                    client, source = listener.accept()
                    with client, client.makefile("rb") as stream:
                        client.settimeout(8)
                        require(stream.readline(256) == b"GET /ozero-vpn-smoke HTTP/1.1\r\n",
                                "Unexpected isolated TGWSS request")
                        for _ in range(32):
                            if stream.readline(2048) == b"\r\n":
                                break
                        else:
                            raise RuntimeError("Malformed isolated TGWSS HTTP headers")
                        body = marker(source[0], grouped)
                        client.sendall(b"HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: %d\r\n\r\n%s"
                                       % (len(body), body))
                else:
                    payload, source = listener.recvfrom(128)
                    require(payload == b"telegram-udp", "Unexpected isolated TGWSS datagram")
                    body = marker(source[0], grouped)
                    listener.sendto(body + b":" + payload, source)
                version = "4" if listener.family == socket.AF_INET else "6"
                print(("bridge-" if bridge else "") + body.decode("ascii") + version + "-" + protocol,
                      flush=True)


def start_telegram_peer(stack, namespace, name, grouped):
    process = subprocess.Popen(
        [*lab.netns(namespace), "/usr/sbin/runuser", "-u", name, "--", *RUN, "-c",
         'import runpy,sys; runpy.run_path(sys.argv[1])["serve_peer"](bool(int(sys.argv[2])))',
         str(Path(__file__).resolve()), str(int(grouped))],
        stdout=subprocess.PIPE, text=True,
    )
    stack.callback(process.stdout.close)
    stack.callback(lab.stop_process, process)
    require(select.select([process.stdout], [], [], 10)[0] and process.stdout.readline() == "ready\n",
            "Isolated Telegram fallback peer did not start")
    return process


def write_profile(uid, private, peer_public):
    path = policy.LAB / "tgwss-profile.conf"
    profile = (
        f"[Interface]\nPrivateKey = {private}\nAddress = {lab.CLIENT_IP}/32, {CLIENT_V6}/128\n"
        f"DNS = {lab.PEER_IP}\nMTU = 1280\n[Peer]\nPublicKey = {peer_public}\n"
        f"AllowedIPs = 0.0.0.0/0, ::/0\nEndpoint = {lab.ENDPOINT}:2408\nPersistentKeepalive = 1\n"
    )
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w", encoding="ascii") as file:
        os.fchown(file.fileno(), uid, pwd.getpwuid(uid).pw_gid)
        file.write(profile)


def exercise(uid, launcher, grouped=False):
    user = pwd.getpwuid(uid)
    client, server = lab.create_pair()
    if grouped:
        # 192.0.2.1 is the native Bridge return port; never occupy it
        # on the physical client. Retain the primary SOCKS/peer at .2.
        for namespace, device, old, new in ((client, "lab0", "192.0.2.1/30", "192.0.2.129/24"),
                                            (server, "lab1", "192.0.2.2/30", "192.0.2.2/24")):
            lab.deb.run_ip(namespace, "address", "del", old, "dev", device)
            lab.deb.run_ip(namespace, "address", "add", new, "dev", device)
    policy.LAB.mkdir()
    (policy.LAB / "client-netns").write_text(lab.command(*lab.netns(client), "/usr/bin/readlink", "/proc/self/ns/net"))
    calls, state = policy.install_private_resolver()
    helper = SimpleNamespace(**runpy.run_path(lab.deb.HELPER))
    helper.validate_installation(require_warp=True)
    helper.validate_warp_runtime()
    helper.ensure_awg_uapi_directory()
    client_private, client_public = lab.keypair(helper.AWG_PATH)
    peer_private, peer_public = lab.keypair(helper.AWG_PATH)
    write_profile(uid, client_private, peer_public)
    with ExitStack() as stack:
        lab.start_peer(stack, server, helper, peer_private, client_public, (CLIENT_V6, PEER_V6))
        for family, address in DESTINATIONS + (BRIDGE_DESTINATIONS if grouped else ()):
            if family == socket.AF_INET:
                lab.deb.run_ip(server, "address", "add", address + "/32", "dev", "lo")
                # Deliberate physical decoy only for the scoped TGWSS target.
                if (family, address) in DESTINATIONS:
                    lab.deb.run_ip(client, "route", "add", address + "/32", "via", lab.ENDPOINT, "dev", "lab0")
            else:
                lab.deb.run_ip(server, "-6", "address", "add", address + "/128", "dev", "lo", "nodad")
        for namespace in (client, server):
            for family in ("-4", "-6"):
                require(not lab.deb.run_ip(namespace, family, "route", "show", "default"),
                        "An external route entered the isolated TGWSS lab")
        tg_peer = start_telegram_peer(stack, server, user.pw_name, grouped)
        upstream = policy.start_service(stack, server, user.pw_name, "peer", uid)
        resolver = policy.start_service(stack, client, user.pw_name, "stub", uid)
        policy.wait_ipv6_ready(client)
        baseline = lab.deb.network_policy_state(client)
        def link_ids():
            return {(link["ifname"], link["ifindex"]) for link in json.loads(lab.deb.run_ip(client, "-j", "link", "show"))}
        baseline_links = link_ids()
        def bridge_host_state():
            keys = ("net.ipv4.ip_forward", "net.ipv4.conf.all.accept_redirects",
                    "net.ipv4.conf.default.forwarding", "net.ipv4.conf.lab0.forwarding",
                    "net.ipv6.conf.all.forwarding", "net.ipv6.conf.default.forwarding",
                    "net.ipv6.conf.lab0.forwarding", "net.ipv6.conf.lab0.accept_ra")
            values = {key: lab.command(*lab.netns(client), "/usr/sbin/sysctl", "-n", key).strip() for key in keys}
            tables = lab.command(*lab.netns(client), "/usr/sbin/nft", "list", "tables").splitlines()
            return values, sorted(tables)
        baseline_bridge = bridge_host_state() if grouped else None
        result = subprocess.run(
            [*lab.netns(client), "/usr/sbin/runuser", "-u", user.pw_name, "--", "/usr/bin/env",
             "HOME=" + user.pw_dir, *policy.coverage_java_environment(user, "tgwss-grouped" if grouped else "tgwss-secondary"),
             "OZERO_INSTALLED_POLICY_LAB=1",
             "OZERO_INSTALLED_POLICY_TGWSS_SECONDARY=1",
             "OZERO_INSTALLED_POLICY_TGWSS_GROUPED=" + str(int(grouped)),
             "/usr/bin/xvfb-run", "-a", launcher, "--linux-installed-vpn-smoke"],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=240,
        )
        print(result.stdout, flush=True)
        result.check_returncode()
        for expected in ("OZERO_INSTALLED_TGWSS_SECONDARY_IPV4_IPV6_TCP_UDP_OK",
                         "OZERO_INSTALLED_TGWSS_SECONDARY_FAILURE_GUARD_OK",
                         "OZERO_INSTALLED_TGWSS_SECONDARY_TRAFFIC_CLEANUP_OK",
                         "OZERO_INSTALLED_LINUX_POLICY_TUN_OK"):
            require(expected in result.stdout.splitlines(), "Missing installed TGWSS assertion " + expected)
        if grouped:
            for marker in ("OZERO_INSTALLED_TGWSS_SHARED_WARP_BRIDGE_IPV4_IPV6_TCP_UDP_OK",
                           "OZERO_INSTALLED_TGWSS_BRIDGE_LOCAL_PROBE_ONLY_OK"):
                require(marker in result.stdout.splitlines(), "Missing installed WARP Bridge assertion " + marker)
        require(upstream.wait(timeout=5) == 0, "Primary SOCKS peer did not receive its existing markers")
        require(resolver.poll() is None and select.select([resolver.stdout], [], [], 5)[0]
                and resolver.stdout.readline() == "forwarded\n", "Primary DNS did not use the controlled stub")
        require(tg_peer.poll() is None, "The controlled TGWSS fallback peer exited unexpectedly")
        lab.stop_process(tg_peer)
        events = tg_peer.stdout.read().splitlines()
        expected = ["tg-physical4-tcp", "tg-warp4-tcp", "tg-warp4-udp", "tg-warp6-tcp", "tg-warp6-udp"]
        if grouped:
            expected += ["bridge-tg-warp4-tcp", "bridge-tg-warp4-udp",
                         "bridge-tg-warp6-tcp", "bridge-tg-warp6-udp"]
        require(events == expected, "Unexpected TGWSS path or duplicate/physical fallback traffic: " + repr(events))
        policy.verify_cleanup(client, calls, state)
        lab.deb.assert_classifier_auxiliary_clean(client)
        for family in ("-4", "-6"):
            require(not lab.deb.route_table_routes(client, family, 20281), "Scoped WARP relay left a route table")
        if grouped:
            for family, return_address in (("-4", "192.0.2.1/32"), ("-6", "2001:db8::1/128")):
                for table in (20300, 20310, 20311, 20312):
                    require(not lab.deb.route_table_routes(client, family, table),
                            "Shared WARP Bridge left a route or probe table")
                require(not json.loads(lab.deb.run_ip(client, "-j", family, "route", "show",
                                                       "table", "main", "exact", return_address)),
                        "Shared WARP Bridge left a return-host route")
            require(bridge_host_state() == baseline_bridge, "Shared WARP Bridge left host forwarding or nft state")
        require(link_ids() == baseline_links, "Installed TGWSS policy left or replaced an original interface")
        require(lab.deb.network_policy_state(client) == baseline, "Installed TGWSS policy left routing state behind")
    print("OZERO_INSTALLED_LINUX_TGWSS_GROUPED_LAB_OK" if grouped else
          "OZERO_INSTALLED_LINUX_TGWSS_SECONDARY_LAB_OK", flush=True)


def isolated(uid, launcher, descriptors, grouped=False):
    policy.isolated(uid, launcher, descriptors, scenario=lambda owner, launch: exercise(owner, launch, grouped))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--owner-uid", type=int, required=True)
    parser.add_argument("--launcher", required=True)
    parser.add_argument("--grouped", action="store_true")
    args = parser.parse_args()
    require(os.geteuid() == 0 and args.owner_uid > 0, "Requires root with an unprivileged caller")
    require(Path(args.launcher).is_absolute() and Path(args.launcher).name == "Ozero", "Expected installed Ozero")
    with ExitStack() as stack:
        descriptors = []
        for kind in lab.NS_TYPES:
            fd = os.open("/proc/self/ns/" + kind, os.O_RDONLY)
            stack.callback(os.close, fd)
            descriptors.append(fd)
        subprocess.run(
            ["/usr/bin/unshare", "--mount", "--net", "--pid", "--fork", "--kill-child", "--mount-proc",
             "--propagation", "private", "--", *RUN, "-c",
             'import runpy,sys; runpy.run_path(sys.argv[1])["isolated"]('
             'int(sys.argv[2]),sys.argv[3],list(map(int,sys.argv[5:])),bool(int(sys.argv[4])))',
             str(Path(__file__).resolve()), str(args.owner_uid), args.launcher, str(int(args.grouped)),
             *map(str, descriptors)],
            check=True, pass_fds=descriptors, timeout=300,
            env={"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "LC_ALL": "C.UTF-8", "HOME": "/",
                 **policy.coverage_child_environment()},
        )


if __name__ == "__main__":
    main()
