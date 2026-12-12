#!/usr/bin/env python3
"""Exercise the installed WARP helper against a disposable local WireGuard peer.

Only the resolver is simulated. Both encrypted endpoints use the Debian package.
No profile, endpoint, key or namespace name is accepted from the caller.
"""

import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import runpy
import select
import socket
import subprocess
import sys
import time
from types import SimpleNamespace
import uuid


deb = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_helper_cleanup.py"))))
CLIENT = "ozero-lab"
PEER = "lab-peer"
CLIENT_IP = "10.64.0.2"
PEER_IP = "10.64.0.1"
ENDPOINT = "192.0.2.2"
NS_TYPES = ("mnt", "net", "pid")


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def command(*args, data=None):
    # Never include key material in argv, diagnostics or a file.
    return subprocess.run(args, input=data, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                          text=True, timeout=10, check=True).stdout.strip()


def keypair(awg):
    private = command(awg, "genkey")
    return private, command(awg, "pubkey", data=private + "\n")


def request(helper, private, public):
    return {
        "version": helper.PLAN_VERSION, "mode": "warp", "runtimeCommit": helper.AWG_GO_COMMIT,
        "interfaceName": CLIENT, "addresses": [CLIENT_IP + "/32"], "mtu": 1280,
        "fwmark": helper.FWMARK, "tunnelRoutes": ["0.0.0.0/1", "128.0.0.0/1"],
        "bypassRoutes": [ENDPOINT + "/32"], "dnsServers": [PEER_IP],
        "profile": (
            f"[Interface]\nPrivateKey = {private}\nAddress = {CLIENT_IP}/32\nDNS = {PEER_IP}\nMTU = 1280\n"
            f"[Peer]\nPublicKey = {public}\nAllowedIPs = 0.0.0.0/0\n"
            f"Endpoint = {ENDPOINT}:2408\nPersistentKeepalive = 1\n"
        ),
    }


def stop_process(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)


def netns(namespace):
    return deb.IP, "netns", "exec", namespace


def create_pair():
    suffix = uuid.uuid4().hex[:12]
    client, peer = "client-" + suffix, "peer-" + suffix
    for namespace in (client, peer):
        command(deb.IP, "netns", "add", namespace)
        deb.run_ip(namespace, "link", "set", "lo", "up")
    command(deb.IP, "link", "add", "lab0", "netns", client, "type", "veth",
            "peer", "name", "lab1", "netns", peer)
    for namespace, dev, address in ((client, "lab0", "192.0.2.1"), (peer, "lab1", ENDPOINT)):
        deb.run_ip(namespace, "address", "add", address + "/30", "dev", dev)
        deb.run_ip(namespace, "link", "set", dev, "up")
        links = json.loads(deb.run_ip(namespace, "-j", "link", "show"))
        require({link["ifname"] for link in links} == {"lo", dev}, "Unexpected interface in WARP lab")
        for family in ("-4", "-6"):
            require(not deb.run_ip(namespace, family, "route", "show", "default"), "Unexpected external route")
    return client, peer


def start_peer(stack, peer, helper, private, client_public):
    process = subprocess.Popen([*netns(peer), helper.AWG_GO_PATH, "-f", PEER],
                               stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    stack.callback(stop_process, process)
    deadline = time.monotonic() + 10
    while not Path(helper.AWG_SOCKET_DIRECTORY, PEER + ".sock").exists():
        require(process.poll() is None and time.monotonic() < deadline, "Local AmneziaWG peer did not start")
        time.sleep(0.05)
    config = (f"[Interface]\nPrivateKey = {private}\nListenPort = 2408\n"
              f"[Peer]\nPublicKey = {client_public}\nAllowedIPs = {CLIENT_IP}/32\n")
    command(*netns(peer), helper.AWG_PATH, "setconf", PEER, "/dev/stdin", data=config)
    deb.run_ip(peer, "address", "add", PEER_IP + "/32", "dev", PEER)
    deb.run_ip(peer, "link", "set", PEER, "mtu", "1280", "up")
    deb.run_ip(peer, "route", "add", CLIENT_IP + "/32", "dev", PEER)


def handshake(namespace, awg, interface, expected_key):
    fields = command(*netns(namespace), awg, "show", interface, "latest-handshakes").split()
    require(len(fields) == 2 and fields[0] == expected_key, "Unexpected WireGuard peer identity")
    return int(fields[1])


# Only accept a challenge from the assigned tunnel address. A physical fallback
# cannot reach this endpoint: the lab veth has no default route in either netns.
ECHO = """
import socket, sys
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
    sock.settimeout(10)
    sock.bind((sys.argv[1], 30432))
    print("ready", flush=True)
    data, address = sock.recvfrom(128)
    if address[0] != sys.argv[2] or len(data) != 32:
        sys.exit(1)
    sock.sendto(data[::-1], address)
"""
CHALLENGE = """
import os, socket, sys
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
    sock.settimeout(5)
    sock.connect((sys.argv[1], 30432))
    data = os.urandom(32)
    sock.send(data)
    if sock.recv(128) != data[::-1]:
        sys.exit(1)
"""


def verify_traffic(client, peer):
    route = json.loads(deb.run_ip(client, "-j", "route", "get", PEER_IP))
    require(route[0]["dev"] == CLIENT, "Local peer is not reached through the WARP interface")
    server = subprocess.Popen([*netns(peer), sys.executable, "-I", "-c", ECHO, PEER_IP, CLIENT_IP],
                              stdin=subprocess.DEVNULL, stdout=subprocess.PIPE)
    try:
        require(select.select([server.stdout], [], [], 5)[0] and server.stdout.readline() == b"ready\n",
                "Local UDP peer did not become ready")
        command(*netns(client), sys.executable, "-I", "-c", CHALLENGE, PEER_IP)
        require(server.wait(timeout=5) == 0, "UDP peer rejected tunnel traffic")
    finally:
        stop_process(server)
        server.stdout.close()


def assert_clean(client, lease, helper):
    deb.assert_interface_absent(client, CLIENT)
    deb.assert_network_state(client, clean=True)
    deb.assert_state_absent(lease)
    require(not Path(helper.AWG_SOCKET_DIRECTORY, CLIENT + ".sock").exists(), "Client UAPI socket survived cleanup")


def exercise(uid, helper):
    client, peer = create_pair()
    private, public = keypair(helper.AWG_PATH)
    peer_private, peer_public = keypair(helper.AWG_PATH)
    _, wrong_public = keypair(helper.AWG_PATH)
    directory = Path("/run/warp-lab")
    directory.mkdir()
    calls, _, _, release, _, dns_state, shim = deb.write_resolvectl_shim(directory)
    with ExitStack() as stack:
        start_peer(stack, peer, helper, peer_private, public)
        with ExitStack() as session:
            broker = deb.start_broker(client, uid, shim)
            deb.register_broker_cleanup(session, broker, release)
            lease = str(uuid.uuid4())
            started = time.monotonic()
            pending = broker.send_request("start", lease, request(helper, private, wrong_public))
            deb.wait_for_file(dns_state, timeout=40)
            require(handshake(client, helper.AWG_PATH, CLIENT, wrong_public) == 0,
                    "Unexpected handshake with the wrong peer key")
            failed = broker.response_for(pending, timeout=75)
            require(failed.get("ok") is False and failed.get("error_code") == "HELPER_FAILED"
                    and time.monotonic() - started >= helper.AWG_HANDSHAKE_TIMEOUT_SECONDS,
                    "Incorrect peer key did not reach handshake timeout")
            require(["default-route", CLIENT, "yes"] in deb.read_dns_calls(calls), "Timeout preceded DNS setup")
            require(handshake(peer, helper.AWG_PATH, PEER, public) == 0, "Wrong peer key established a session")
            assert_clean(client, lease, helper)
            print("WARP wrong-key timeout and rollback passed", flush=True)
            for attempt in range(2):
                lease = str(uuid.uuid4())
                active = broker.request("start", lease, request(helper, private, peer_public), timeout=100)
                require(active.get("ok") is True and active.get("result") == {"ready": "READY"},
                        "WARP broker did not confirm the local peer")
                deb.assert_network_state(client, clean=False)
                require(handshake(client, helper.AWG_PATH, CLIENT, peer_public) > 0, "No client handshake")
                verify_traffic(client, peer)
                require(handshake(peer, helper.AWG_PATH, PEER, public) > 0, "No peer handshake")
                if attempt == 0:
                    deb.stop_lease_twice(broker, lease)
                    assert_clean(client, lease, helper)
                    print("WARP bidirectional tunnel and repeated Stop passed", flush=True)
        assert_clean(client, lease, helper)
        print("WARP reconnect, bidirectional tunnel and broker EOF cleanup passed", flush=True)


def isolated(uid, descriptors):
    require(os.getpid() == 1 and len(descriptors) == len(NS_TYPES), "Missing private PID namespace")
    for kind, fd in zip(NS_TYPES, descriptors):
        require(os.fstat(fd).st_ino != os.stat("/proc/self/ns/" + kind).st_ino,
                "Failed to isolate " + kind + " namespace")
        os.close(fd)
    require(socket.if_nameindex() == [(1, "lo")], "Network namespace is not empty")
    for line in Path("/proc/self/mountinfo").read_text().splitlines():
        tags = line.split(" - ", 1)[0].split()[6:]
        require(not any(tag.startswith("shared:") for tag in tags), "Mount propagation is not private")
    require(Path("/var/run").resolve() == Path("/run"), "Unexpected runtime directory alias")
    # Namespace handles, resolver shim, UAPI sockets and journals die with PID 1.
    command("/usr/bin/mount", "-n", "-t", "tmpfs", "-o", "mode=0755,nosuid,nodev", "tmpfs", "/run")
    require(not any(Path("/run").iterdir()), "Private runtime directory is not empty")
    # Ubuntu links /etc/resolv.conf into /run. Create the bind targets only
    # inside this verified, empty tmpfs, never by following the host's symlink.
    resolver_dir = Path("/run/systemd/resolve")
    resolver_dir.mkdir(parents=True)
    for name in ("stub-resolv.conf", "resolv.conf"):
        (resolver_dir / name).touch(exist_ok=False)
    helper = SimpleNamespace(**runpy.run_path(deb.HELPER))
    helper.validate_installation(require_warp=True)
    helper.validate_warp_runtime()
    helper.ensure_awg_uapi_directory()
    exercise(uid, helper)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--owner-uid", type=int, required=True)
    args = parser.parse_args()
    require(os.geteuid() == 0 and args.owner_uid > 0, "Requires root with a non-root caller UID")
    require(Path("/dev/net/tun").is_char_device(), "Linux TUN is unavailable")
    with ExitStack() as stack:
        descriptors = []
        for kind in NS_TYPES:
            fd = os.open("/proc/self/ns/" + kind, os.O_RDONLY)
            stack.callback(os.close, fd)
            descriptors.append(fd)
        # No privileged network operation runs until unshare succeeds and all
        # three namespace identities have been checked against the parent.
        subprocess.run([
            "/usr/bin/unshare", "--mount", "--net", "--pid", "--fork", "--kill-child",
            "--mount-proc", "--propagation", "private", "--",
            sys.executable, "-I", "-B", "-c",
            'import runpy, sys; runpy.run_path(sys.argv[1])["isolated"](int(sys.argv[2]), list(map(int, sys.argv[3:])))',
            str(Path(__file__).resolve()), str(args.owner_uid), *map(str, descriptors),
        ], check=True, pass_fds=descriptors, timeout=300,
           env={"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "LC_ALL": "C", "HOME": "/"})


if __name__ == "__main__":
    main()
