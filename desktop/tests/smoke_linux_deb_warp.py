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
import re
import runpy
import select
import signal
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
SERVICE_IP = "198.51.100.50"
ENDPOINT = "192.0.2.2"
BRIDGE_CLIENT = "192.0.2.129"
BRIDGE_ENDPOINT = "192.0.2.130"
NS_TYPES = ("mnt", "net", "pid")


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def reset_child_signals():
    # util-linux 2.37 unshare --fork leaves these ignored in its child.
    # https://github.com/util-linux/util-linux/blob/v2.37.2/sys-utils/unshare.c#L532-L546
    signal.signal(signal.SIGTERM, signal.SIG_DFL)
    signal.signal(signal.SIGINT, signal.SIG_DFL)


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


def create_bridge_pair():
    """Create an isolated physical pair outside the reserved Bridge return pool."""
    client, peer = create_pair()
    for namespace, device, old, new in ((client, "lab0", "192.0.2.1", BRIDGE_CLIENT),
                                        (peer, "lab1", ENDPOINT, BRIDGE_ENDPOINT)):
        deb.run_ip(namespace, "address", "del", old + "/30", "dev", device)
        deb.run_ip(namespace, "address", "add", new + "/30", "dev", device)
    return client, peer


def start_peer(stack, peer, helper, private, client_public, ipv6_addresses=None):
    process = subprocess.Popen([*netns(peer), helper.AWG_GO_PATH, "-f", PEER],
                               stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    stack.callback(stop_process, process)
    deadline = time.monotonic() + 10
    while not Path(helper.AWG_SOCKET_DIRECTORY, PEER + ".sock").exists():
        require(process.poll() is None and time.monotonic() < deadline, "Local AmneziaWG peer did not start")
        time.sleep(0.05)
    allowed = CLIENT_IP + "/32"
    if ipv6_addresses is not None:
        allowed += ", " + ipv6_addresses[0] + "/128"
    config = (f"[Interface]\nPrivateKey = {private}\nListenPort = 2408\n"
              f"[Peer]\nPublicKey = {client_public}\nAllowedIPs = {allowed}\n")
    command(*netns(peer), helper.AWG_PATH, "setconf", PEER, "/dev/stdin", data=config)
    deb.run_ip(peer, "address", "add", PEER_IP + "/32", "dev", PEER)
    deb.run_ip(peer, "address", "add", SERVICE_IP + "/32", "dev", "lo")
    deb.run_ip(peer, "link", "set", PEER, "mtu", "1280", "up")
    deb.run_ip(peer, "route", "add", CLIENT_IP + "/32", "dev", PEER)
    if ipv6_addresses is not None:
        client_v6, peer_v6 = ipv6_addresses
        deb.run_ip(peer, "-6", "address", "add", peer_v6 + "/128", "dev", PEER, "nodad")
        deb.run_ip(peer, "-6", "route", "add", client_v6 + "/128", "dev", PEER)


def handshake(namespace, awg, interface, expected_key):
    fields = command(*netns(namespace), awg, "show", interface, "latest-handshakes").split()
    require(len(fields) == 2 and fields[0] == expected_key, "Unexpected WireGuard peer identity")
    return int(fields[1])


def require_client_peer_routes(client, awg, expected_key):
    # A handshake can still succeed when an addconf update clears AllowedIPs.
    fields = command(*netns(client), awg, "show", CLIENT, "allowed-ips").split()
    require(fields == [expected_key, "0.0.0.0/0"], "WARP peer routes changed during keepalive setup")


def require_handshake_timeout(failed, elapsed, timeout):
    require(failed.get("ok") is False and failed.get("error_code") == "WARP_HANDSHAKE_TIMEOUT"
            and elapsed >= timeout, "Incorrect peer key did not reach handshake timeout")


def active_dns(calls, state):
    mutations = [call for call in calls if call and call[0] in {"dns", "domain", "default-route", "revert"}]
    require(mutations == [["dns", CLIENT, PEER_IP], ["domain", CLIENT, "~."], ["default-route", CLIENT, "yes"]]
            and state == [CLIENT, PEER_IP], "Missing or unexpected WARP DNS configuration")
    return state[1]


def dns_answer(query, name):
    labels = [label.encode("ascii") for label in name.split(".")]
    question = b"".join(bytes([len(label)]) + label for label in labels) + bytes.fromhex("0000010001")
    require(query[2:12] == bytes.fromhex("01000001000000000000") and query[12:] == question,
            "Unexpected DNS query through WARP")
    return (query[:2] + bytes.fromhex("81800001000100000000") + question +
            bytes.fromhex("c00c00010001000000000004") + socket.inet_aton(SERVICE_IP))


def serve_probe(name):
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as dns, socket.socket() as listener:
        dns.settimeout(10)
        dns.bind((PEER_IP, 53))
        listener.settimeout(10)
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listener.bind((SERVICE_IP, 30432))
        listener.listen(1)
        print("ready", flush=True)
        query, source = dns.recvfrom(4096)
        require(source[0] == CLIENT_IP, "DNS bypassed the tunnel")
        dns.sendto(dns_answer(query, name), source)
        connection, source = listener.accept()
        with connection:
            connection.settimeout(5)
            require(source[0] == CLIENT_IP, "TCP bypassed the tunnel")
            data = connection.recv(32, socket.MSG_WAITALL)
            require(len(data) == 32, "Incomplete TCP challenge")
            connection.sendall(data[::-1])


def send_probe(name):
    addresses = socket.getaddrinfo(name + ".", 30432, socket.AF_INET, socket.SOCK_STREAM)
    require([entry[4] for entry in addresses] == [(SERVICE_IP, 30432)], "Unexpected tunnel DNS answer")
    with socket.create_connection(addresses[0][4], timeout=5) as connection:
        data = os.urandom(32)
        connection.sendall(data)
        with connection.makefile("rb") as reader:
            require(reader.read(32) == data[::-1], "Invalid TCP challenge response")


def verify_traffic(client, peer, directory, dns_server):
    for destination, device in ((dns_server, CLIENT), (SERVICE_IP, CLIENT), (ENDPOINT, "lab0")):
        route = json.loads(deb.run_ip(client, "-j", "route", "get", destination))
        require(route[0]["dev"] == device, "Unexpected WARP traffic route")
    name = uuid.uuid4().hex + ".test"
    resolver = directory / "probe-resolv.conf"
    resolver.write_text(f"nameserver {dns_server}\noptions timeout:2 attempts:1\n", encoding="ascii")
    probe = [sys.executable, "-I", "-B", "-c",
             'import runpy, sys; runpy.run_path(sys.argv[1])[sys.argv[2]](sys.argv[3])', str(Path(__file__).resolve())]
    server = subprocess.Popen([*netns(peer), *probe, "serve_probe", name],
                              stdin=subprocess.DEVNULL, stdout=subprocess.PIPE)
    try:
        require(select.select([server.stdout], [], [], 5)[0] and server.stdout.readline() == b"ready\n",
                "Local DNS and TCP peer did not become ready")
        command(*netns(client), "/usr/bin/unshare", "--mount", "--propagation", "private", "--",
                "/bin/sh", "-eu", "-c",
                'test -f /etc/resolv.conf; mount -n --bind "$1" /etc/resolv.conf; shift; exec "$@"',
                "warp-probe", str(resolver), *probe, "send_probe", name)
        require(server.wait(timeout=5) == 0, "Peer rejected tunnel traffic")
    finally:
        stop_process(server)
        server.stdout.close()


def require_ready(response):
    code = response.get("error_code")
    safe_code = code if isinstance(code, str) and re.fullmatch(r"[A-Z0-9_]{1,64}", code) else "INVALID_RESPONSE"
    require(response.get("ok") is True and response.get("result") == {"ready": "READY"},
            f"WARP broker did not confirm the local peer ({safe_code})")


def assert_clean(client, lease, helper, baseline, shim, dns_state):
    deb.assert_interface_absent(client, CLIENT)
    deb.assert_network_state(client, clean=True)
    deb.assert_state_absent(lease)
    require(deb.network_policy_state(client) == baseline, "Routing policy changed after WARP cleanup")
    require(not Path(helper.AWG_SOCKET_DIRECTORY, CLIENT + ".sock").exists(), "Client UAPI socket survived cleanup")
    status = json.loads(command(*netns(client), str(shim), "--json=short", "status"))
    require(status == {"Interfaces": []} and not dns_state.exists(), "Resolved link DNS survived cleanup")


def warp_child_identity(helper, lease):
    state = json.loads((deb.STATE_DIRECTORY / (lease + ".json")).read_text(encoding="utf-8"))
    pid, ticks = state["pid"], state["startTicks"]
    require(state["mode"] == "warp" and pid and ticks and helper.proc_start_ticks(pid) == ticks,
            "The installed WARP broker did not retain a live child identity")
    return pid, ticks


def require_reaped(helper, identity):
    # A zombie retains its /proc start time until its parent consumes the exit status.
    pid, ticks = identity
    require(helper.proc_start_ticks(pid) != ticks, "The installed WARP helper left an unreaped child")


def verify_wrong_peer_timeout(client, peer, helper, broker, private, public, wrong_public, calls, dns_state):
    lease = str(uuid.uuid4())
    started = time.monotonic()
    pending = broker.send_request("start", lease, request(helper, private, wrong_public))
    try:
        deb.wait_for_file(dns_state, timeout=40)
    except RuntimeError as failure:
        response = broker.response_for(pending, timeout=15)
        raise RuntimeError(f"WARP failed before DNS setup: {response.get('error_code')}") from failure
    require(handshake(client, helper.AWG_PATH, CLIENT, wrong_public) == 0,
            "Unexpected handshake with the wrong peer key")
    wrong_child = warp_child_identity(helper, lease)
    failed = broker.response_for(pending, timeout=75)
    require_handshake_timeout(failed, time.monotonic() - started, helper.AWG_HANDSHAKE_TIMEOUT_SECONDS)
    require_reaped(helper, wrong_child)
    require(["default-route", CLIENT, "yes"] in deb.read_dns_calls(calls), "Timeout preceded DNS setup")
    require(handshake(peer, helper.AWG_PATH, PEER, public) == 0, "Wrong peer key established a session")
    return lease


def verify_pending_stop(helper, broker, private, wrong_public, dns_state):
    cancelled_lease = str(uuid.uuid4())
    pending = broker.send_request("start", cancelled_lease, request(helper, private, wrong_public))
    deb.wait_for_file(dns_state, timeout=40)
    cancelled_child = warp_child_identity(helper, cancelled_lease)
    stop = broker.send_request("stop", cancelled_lease, None)
    require(broker.response_for(pending, timeout=15).get("ok") is False, "Cancelled WARP reported READY")
    require(broker.response_for(stop, timeout=5).get("ok") is True, "Pending WARP stop failed")
    require_reaped(helper, cancelled_child)
    return cancelled_lease


def exercise(uid, helper):
    client, peer = create_pair()
    baseline = deb.network_policy_state(client)
    private, public = keypair(helper.AWG_PATH)
    peer_private, peer_public = keypair(helper.AWG_PATH)
    _, wrong_public = keypair(helper.AWG_PATH)
    directory = Path("/run/warp-lab")
    directory.mkdir()
    calls, _, _, release, _, dns_state, shim = deb.write_resolvectl_shim(directory, expire_removed_links=True)
    with ExitStack() as stack:
        start_peer(stack, peer, helper, peer_private, public)
        with ExitStack() as session:
            broker = deb.start_broker(client, uid, shim)
            deb.register_broker_cleanup(session, broker, release)
            lease = verify_wrong_peer_timeout(
                client, peer, helper, broker, private, public, wrong_public, calls, dns_state,
            )
            assert_clean(client, lease, helper, baseline, shim, dns_state)
            print("WARP wrong-key timeout and rollback passed", flush=True)

            cancelled_lease = verify_pending_stop(
                helper, broker, private, wrong_public, dns_state,
            )
            assert_clean(client, cancelled_lease, helper, baseline, shim, dns_state)

            # Before any correct peer or application traffic exists, verify the full-tunnel
            # path can prime an idle peer without changing the user's saved zero interval.
            idle = request(helper, private, peer_public)
            idle["profile"] = idle["profile"].replace("PersistentKeepalive = 1\n", "PersistentKeepalive = 0\n")
            idle_lease = str(uuid.uuid4())
            require_ready(broker.request("start", idle_lease, idle, timeout=100))
            idle_child = warp_child_identity(helper, idle_lease)
            require(handshake(client, helper.AWG_PATH, CLIENT, peer_public) > 0,
                    "Idle full-tunnel peer had no handshake")
            require(handshake(peer, helper.AWG_PATH, PEER, public) > 0, "No full-tunnel peer handshake")
            require_client_peer_routes(client, helper.AWG_PATH, peer_public)
            keepalive = command(*netns(client), helper.AWG_PATH, "show", CLIENT, "persistent-keepalive").split()
            require(len(keepalive) == 2 and keepalive[0] == peer_public and keepalive[1] in {"off", "0"},
                    "Full-tunnel startup changed the saved zero keepalive interval")
            deb.stop_lease_twice(broker, idle_lease)
            require_reaped(helper, idle_child)
            assert_clean(client, idle_lease, helper, baseline, shim, dns_state)
            print("OZERO_INSTALLED_WARP_IDLE_FULL_HANDSHAKE_RESTORED_OK", flush=True)

            # Use a new lease and a real peer. With no external client traffic and no explicit
            # keepalive the bridge must establish a handshake, yet leave the saved interval off.
            bridge = request(helper, private, peer_public)
            bridge.update(egressOnly=True, tunnelRoutes=[])
            bridge["profile"] = bridge["profile"].replace("PersistentKeepalive = 1\n", "")
            bridge_lease = str(uuid.uuid4())
            active = broker.request("start", bridge_lease, bridge, timeout=100)
            require_ready(active)
            require(handshake(client, helper.AWG_PATH, CLIENT, peer_public) > 0, "Idle egress-only peer had no handshake")
            require_client_peer_routes(client, helper.AWG_PATH, peer_public)
            keepalive = command(*netns(client), helper.AWG_PATH, "show", CLIENT, "persistent-keepalive").split()
            require(len(keepalive) == 2 and keepalive[0] == peer_public and keepalive[1] in {"off", "0"},
                    "WARP startup changed the saved keepalive interval")
            deb.stop_lease_twice(broker, bridge_lease)
            assert_clean(client, bridge_lease, helper, baseline, shim, dns_state)
            print("Idle egress-only WARP handshake, restored keepalive and cleanup passed", flush=True)
            for attempt in range(2):
                lease = str(uuid.uuid4())
                offset = len(deb.read_dns_calls(calls))
                active = broker.request("start", lease, request(helper, private, peer_public), timeout=100)
                require_ready(active)
                deb.assert_network_state(client, clean=False)
                require(handshake(client, helper.AWG_PATH, CLIENT, peer_public) > 0, "No client handshake")
                require_client_peer_routes(client, helper.AWG_PATH, peer_public)
                dns = active_dns(deb.read_dns_calls(calls)[offset:], json.loads(dns_state.read_text()))
                verify_traffic(client, peer, directory, dns)
                require(handshake(peer, helper.AWG_PATH, PEER, public) > 0, "No peer handshake")
                if attempt == 0:
                    deb.stop_lease_twice(broker, lease)
                    assert_clean(client, lease, helper, baseline, shim, dns_state)
                    print("WARP tunnel DNS, TCP and repeated Stop passed", flush=True)
        assert_clean(client, lease, helper, baseline, shim, dns_state)
        print("WARP reconnect, tunnel DNS, TCP and broker EOF cleanup passed", flush=True)


def prepare_resolver(runtime, etc):
    # Only create bind targets in the verified empty runtime tmpfs.
    resolver_dir = runtime / "systemd/resolve"
    resolver_dir.mkdir(parents=True)
    targets = [resolver_dir / name for name in ("stub-resolv.conf", "resolv.conf")]
    targets[0].write_text("nameserver 127.0.0.53\n", encoding="ascii")
    targets[1].write_text("nameserver 192.0.2.1\n", encoding="ascii")
    if (etc / "resolv.conf").resolve() == targets[0]:
        return
    # Overlay the lab resolver directory so the simulated stub remains private.
    layer = deb.resolver_layer(runtime, targets[0])
    command("/usr/bin/mount", "-n", "-t", "overlay", "-o", f"ro,lowerdir={layer}:{etc}", "overlay", str(etc))


def isolated(uid, descriptors, scenario=exercise):
    require(os.getpid() == 1 and len(descriptors) == len(NS_TYPES), "Missing private PID namespace")
    for kind, fd in zip(NS_TYPES, descriptors):
        require(os.fstat(fd).st_ino != os.stat("/proc/self/ns/" + kind).st_ino,
                "Failed to isolate " + kind + " namespace")
        os.close(fd)
    reset_child_signals()
    require(socket.if_nameindex() == [(1, "lo")], "Network namespace is not empty")
    for line in Path("/proc/self/mountinfo").read_text().splitlines():
        tags = line.split(" - ", 1)[0].split()[6:]
        require(not any(tag.startswith("shared:") for tag in tags), "Mount propagation is not private")
    require(Path("/var/run").resolve() == Path("/run"), "Unexpected runtime directory alias")
    # Namespace handles, resolver shim, UAPI sockets and journals die with PID 1.
    command("/usr/bin/mount", "-n", "-t", "tmpfs", "-o", "mode=0755,nosuid,nodev", "tmpfs", "/run")
    require(not any(Path("/run").iterdir()), "Private runtime directory is not empty")
    prepare_resolver(Path("/run"), Path("/etc"))
    helper = SimpleNamespace(**runpy.run_path(deb.HELPER))
    require(helper.warp_dns_backend() == "resolved", "Isolated resolver fixture is not active")
    helper.validate_installation(require_warp=True)
    helper.validate_warp_runtime()
    helper.ensure_awg_uapi_directory()
    scenario(uid, helper)


def owner_uid():
    parser = argparse.ArgumentParser()
    parser.add_argument("--owner-uid", type=int, required=True)
    args = parser.parse_args()
    require(os.geteuid() == 0 and args.owner_uid > 0, "Requires root with a non-root caller UID")
    require(Path("/dev/net/tun").is_char_device(), "Linux TUN is unavailable")
    return args.owner_uid


def launch_isolated(uid, script, channels=()):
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
            str(Path(script).resolve()), str(uid), *map(str, descriptors + list(channels)),
        ], check=True, pass_fds=descriptors + list(channels), timeout=300,
           env={"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "LC_ALL": "C", "HOME": "/"})


if __name__ == "__main__":
    launch_isolated(owner_uid(), __file__)
