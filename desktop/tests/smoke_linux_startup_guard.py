#!/usr/bin/python3
"""Installed helper + real sing-box packet guard across candidate failure and retry.

No provider or external network. The peer, candidate proxy, helper journals and
test processes are in a verified private mount/network/PID namespace. This
proves the root guard for local-proxy policy candidates, not yet all-engine
bootstrap or GUI admission.
"""
import argparse
from contextlib import ExitStack
import errno
import ipaddress
import json
import os
from pathlib import Path
import pwd
import runpy
import select
import selectors
import socket
import socketserver
import subprocess
import time
from types import SimpleNamespace
import uuid


policy = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_policy.py"))))
lab, require, RUN = policy.lab, policy.require, policy.RUN
deb = lab.deb
DESTINATIONS = ("203.0.113.70", "2001:db8:70::70")
PORT = 18443
PAYLOAD = b"probe"
PHYSICAL, TUNNEL = b"physical", b"tunnel"
TABLE = "ozero_startup_guard"
PEER_COUNTER_TABLE = "ozero_startup_decoy_observer"
TUN = "ozero-sbox"
BLOCKED_ERRORS = {errno.EACCES, errno.EPERM, errno.ENETUNREACH, errno.EHOSTUNREACH,
                  errno.ECONNREFUSED, errno.ETIMEDOUT, errno.ECONNRESET, errno.EPIPE}


def exact_read(stream, size):
    result = bytearray()
    while len(result) < size:
        part = stream.recv(size - len(result))
        if not part:
            raise EOFError("Incomplete synthetic marker")
        result.extend(part)
    return bytes(result)


def family_of(address):
    return socket.AF_INET6 if ":" in address else socket.AF_INET


def serve_physical():
    require(os.geteuid() > 0, "Physical peer must be unprivileged")
    with ExitStack() as stack:
        selector = stack.enter_context(selectors.DefaultSelector())
        for address in DESTINATIONS:
            for kind in (socket.SOCK_STREAM, socket.SOCK_DGRAM):
                listener = stack.enter_context(socket.socket(family_of(address), kind))
                listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                listener.bind((address, PORT))
                listener.setblocking(False)
                if kind == socket.SOCK_STREAM:
                    listener.listen(32)
                selector.register(listener, selectors.EVENT_READ, ("listen" if kind == socket.SOCK_STREAM else "udp", address))
        print("ready", flush=True)
        while True:
            for key, _ in selector.select(timeout=300):
                channel = key.fileobj
                mode, address = key.data
                if mode == "listen":
                    client, _ = channel.accept()
                    client.setblocking(False)
                    selector.register(client, selectors.EVENT_READ, ("tcp", address))
                    stack.callback(client.close)
                    print("physical-accept-" + str(ipaddress.ip_address(address).version), flush=True)
                elif mode == "udp":
                    data, source = channel.recvfrom(2048)
                    require(data == PAYLOAD, "Unexpected physical UDP marker")
                    print("physical-udp-" + str(ipaddress.ip_address(address).version), flush=True)
                    channel.sendto(PHYSICAL, source)
                else:
                    data = channel.recv(2048)
                    if not data:
                        selector.unregister(channel)
                        channel.close()
                        continue
                    # Any data after the gate is installed is a failure even
                    # if the socket was established before the gate.
                    print("physical-tcp-" + str(ipaddress.ip_address(address).version), flush=True)
                    try:
                        channel.sendall(PHYSICAL)
                    except OSError:
                        selector.unregister(channel)
                        channel.close()


class LocalMarkerSocks(socketserver.BaseRequestHandler):
    def handle(self):
        sock = self.request
        sock.settimeout(2)
        try:
            version, count = exact_read(sock, 2)
            require(version == 5 and 0 in exact_read(sock, count), "Expected local SOCKS5 greeting")
            sock.sendall(b"\x05\x00")
            version, command, reserved, kind = exact_read(sock, 4)
            # UDP traffic is only a decoy in this fixture. It may be blocked,
            # but it must never reach the physical peer.
            if command == 3:
                sock.sendall(b"\x05\x07\x00\x01" + b"\0" * 6)
                return
            require(version == 5 and command == 1 and reserved == 0 and kind in (1, 4),
                    "Unexpected local SOCKS CONNECT")
            address = str(ipaddress.ip_address(exact_read(sock, 4 if kind == 1 else 16)))
            port = int.from_bytes(exact_read(sock, 2), "big")
            require(address in DESTINATIONS and port == PORT, "Unexpected local SOCKS target")
            sock.sendall(b"\x05\x00\x00\x01" + b"\0" * 6)
            require(exact_read(sock, len(PAYLOAD)) == PAYLOAD, "Unexpected tunnel marker")
            sock.sendall(TUNNEL)
        except (EOFError, OSError):
            # A retired classifier can close a connection during startup or
            # explicit Stop; the actual physical-peer assertions remain.
            return


def serve_socks():
    require(os.geteuid() > 0, "Local marker proxy must be unprivileged")
    with socketserver.ThreadingTCPServer(("127.0.0.1", 0), LocalMarkerSocks) as server:
        server.daemon_threads = True
        print("port=" + str(server.server_address[1]), flush=True)
        server.serve_forever()


def request_marker(address, expected, udp=False):
    require(os.geteuid() > 0, "Application probes must be unprivileged")
    expected = expected.encode("ascii")
    with socket.socket(family_of(address), socket.SOCK_DGRAM if udp else socket.SOCK_STREAM) as channel:
        channel.settimeout(.8)
        try:
            channel.connect((address, PORT))
            channel.sendall(PAYLOAD)
            actual = channel.recv(128) if udp else exact_read(channel, len(expected) if expected != b"blocked" else 1)
        except (socket.timeout, EOFError):
            if expected == b"blocked":
                return
            raise
        except OSError as failure:
            if expected == b"blocked" and failure.errno in BLOCKED_ERRORS:
                return
            raise
        require(expected != b"blocked" and actual == expected, "Unexpected marker delivery")


def continuous_decoy():
    require(os.geteuid() > 0, "Continuous decoy must be unprivileged")
    # The TCP socket is already physically established before the gate; no
    # blanket ct established allowance may let it send after startup locks.
    with ExitStack() as stack:
        established = stack.enter_context(socket.create_connection((DESTINATIONS[0], PORT), timeout=2))
        established.settimeout(.08)
        established.sendall(PAYLOAD)
        require(exact_read(established, len(PHYSICAL)) == PHYSICAL, "Existing physical stream is unavailable")
        udp = [stack.enter_context(socket.socket(family_of(address), socket.SOCK_DGRAM)) for address in DESTINATIONS]
        for channel in udp:
            channel.settimeout(.08)
        print("ready", flush=True)
        require(input() == "go", "Continuous decoy was not released by the guard fixture")
        attempts = 0
        while True:
            for channel, address in zip(udp, DESTINATIONS):
                try:
                    channel.sendto(PAYLOAD, (address, PORT))
                except OSError as failure:
                    if failure.errno not in BLOCKED_ERRORS:
                        raise
            try:
                established.sendall(PAYLOAD)
            except (socket.timeout, BrokenPipeError):
                pass
            except OSError as failure:
                if failure.errno not in BLOCKED_ERRORS:
                    raise
            attempts += 1
            if attempts % 5 == 0:
                print("attempts=" + str(attempts), flush=True)
            time.sleep(.03)


def worker_command(namespace, user, action, *args):
    return [*lab.netns(namespace), "/usr/sbin/runuser", "-u", user, "--", *RUN, "-c",
            'import runpy,sys; runpy.run_path(sys.argv[1])[sys.argv[2]](*sys.argv[3:])',
            str(Path(__file__).resolve()), action, *args]


def start_worker(stack, namespace, user, action, *, continuous=False, output=None):
    process = subprocess.Popen(worker_command(namespace, user, action),
                               stdin=subprocess.PIPE if continuous else subprocess.DEVNULL,
                               stdout=output if output is not None else subprocess.PIPE,
                               stderr=subprocess.DEVNULL, text=True)
    if process.stdout is not None:
        stack.callback(process.stdout.close)
    if process.stdin is not None:
        stack.callback(process.stdin.close)
    stack.callback(lab.stop_process, process)
    return process


def wait_worker(process, prefix):
    require(select.select([process.stdout], [], [], 10)[0], "Synthetic worker did not become ready")
    result = process.stdout.readline().strip()
    require(result.startswith(prefix), "Synthetic worker returned unexpected readiness")
    return result


def await_decoy_progress(process, previous):
    deadline = time.monotonic() + 10
    unread = getattr(process, "decoy_progress_buffer", b"")
    while time.monotonic() < deadline:
        require(process.poll() is None, "The continuous decoy process exited")
        if not select.select([process.stdout], [], [], .5)[0]:
            continue
        chunk = os.read(process.stdout.fileno(), 65536)
        require(chunk, "The independent decoy closed its progress stream")
        unread += chunk
        lines = unread.split(b"\n")
        unread = lines.pop()
        counts = []
        for line in lines:
            require(line.startswith(b"attempts="), "Unexpected decoy progress marker")
            counts.append(int(line.split(b"=", 1)[1]))
        process.decoy_progress_buffer = unread
        if counts and max(counts) > previous:
            return max(counts)
    raise RuntimeError("Continuous decoy stopped attempting both packet families")


def probe(namespace, user, expected):
    for address in DESTINATIONS:
        subprocess.run(worker_command(namespace, user, "request_marker", address, expected),
                       check=True, timeout=5)


def probe_physical_udp(namespace, user):
    for address in DESTINATIONS:
        command = [*lab.netns(namespace), "/usr/sbin/runuser", "-u", user, "--", *RUN, "-c",
                   'import runpy,sys; runpy.run_path(sys.argv[1])["request_marker"](sys.argv[2],"physical",True)',
                   str(Path(__file__).resolve()), address]
        subprocess.run(command, check=True, timeout=5)


def install_peer_packet_counter(namespace):
    rules = f"""
table inet {PEER_COUNTER_TABLE} {{
 counter ipv4 {{ }}
 counter ipv6 {{ }}
 chain input {{
  type filter hook input priority -10; policy accept;
  ip daddr {DESTINATIONS[0]} tcp dport {PORT} counter name ipv4
  ip daddr {DESTINATIONS[0]} udp dport {PORT} counter name ipv4
  ip6 daddr {DESTINATIONS[1]} tcp dport {PORT} counter name ipv6
  ip6 daddr {DESTINATIONS[1]} udp dport {PORT} counter name ipv6
 }}
}}
"""
    lab.command(*lab.netns(namespace), "/usr/sbin/nft", "-f", "-", data=rules)


def peer_packets(namespace):
    snapshot = json.loads(lab.command(*lab.netns(namespace), "/usr/sbin/nft", "-j", "list",
                                      "table", "inet", PEER_COUNTER_TABLE))
    counts = {}
    for row in snapshot["nftables"]:
        if "counter" not in row:
            continue
        obj = row["counter"]
        name = obj["name"]
        count = obj["packets"]
        require(obj["family"] == "inet" and obj["table"] == PEER_COUNTER_TABLE and name in ("ipv4", "ipv6")
                and name not in counts and type(count) is int and count >= 0, "Invalid physical peer packet counter")
        counts[name] = count
    require(set(counts) == {"ipv4", "ipv6"}, "Missing independent physical peer packet counters")
    return counts["ipv4"], counts["ipv6"]


def require_no_physical_delivery(log, baseline, peer, baseline_packets):
    require(packet_count(log) == baseline and peer_packets(peer) == baseline_packets,
            "Physical packets reached the independent decoy during startup/fallback")



def gate_snapshot(namespace):
    result = subprocess.run([*lab.netns(namespace), "/usr/sbin/nft", "-j", "list", "table", "inet", TABLE],
                            capture_output=True, text=True, timeout=10)
    if result.returncode == 1 and "No such file or directory" in result.stderr and not result.stdout.strip():
        return None
    result.check_returncode()
    return json.loads(result.stdout)


def assert_guard(namespace, lease_id, phase):
    state = json.loads((deb.STATE_DIRECTORY / (lease_id + ".json")).read_text())
    require(state["guardStatus"] == phase and state["phase"] == "active", "Wrong installed startup guard phase")
    snapshot = gate_snapshot(namespace)
    if phase == "blocked":
        require(snapshot is not None and state["routeUuid"] is None, "Startup packet gate is unavailable")
        entries = [row for row in snapshot["nftables"] if "metainfo" not in row]
        require(len(entries) == 7 and len(state["fingerprint"]) == 64,
                "Startup packet gate readback is incomplete")
    else:
        require(snapshot is None and state["routeUuid"] is not None, "Route handoff did not retire the exact packet gate")


def new_lease(broker, request, expected=True):
    lease_id = str(uuid.uuid4())
    response_id = broker.send_request("start", lease_id, request)
    result = broker.response_for(response_id, deb.BROKER_REQUEST_TIMEOUT_SECONDS)
    require(result.get("ok") is expected, "Unexpected installed startup lease outcome: " +
            broker.diagnostic_for(response_id))
    return lease_id, result.get("result", {})


def packet_count(log):
    lines = log.read_text().splitlines()
    require(lines and lines[0] == "ready", "Physical peer did not start")
    return len(lines) - 1


def candidate(broker, namespace, user, guard, socks_port, kill=False, fail_domain=None, route_first=False):
    addresses = ["10.89.0.1/30", "fd89::1/126"]
    tun, _ = new_lease(broker, {"version": 1, "mode": "singbox-tun", "interfaceName": TUN,
                                "addresses": addresses, "mtu": 1280})
    config = {"version": 1, "mode": "singbox-run",
              "config": json.dumps(deb.classifier_smoke_config(socks_port, addresses))}
    plan = dict(deb.route_plan(), interfaceName=TUN, addresses=addresses, mtu=1280,
                tunnelRoutes=["0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"],
                dnsServers=["1.1.1.1"], startupGuardId=guard)
    if route_first:
        # Same ordering as the deferred marked ByeDPI production policy: root
        # routes first; then the local proxy and real classifier are attached.
        route, _ = new_lease(broker, plan)
        assert_guard(namespace, guard, "blocked")
        probe(namespace, user, "blocked")
        run, result = new_lease(broker, config)
    else:
        run, result = new_lease(broker, config)
        assert_guard(namespace, guard, "blocked")
    if fail_domain is not None:
        fail_domain.touch()
    try:
        if not route_first:
            route, _ = new_lease(broker, plan, expected=fail_domain is None)
        if fail_domain is not None:
            assert_guard(namespace, guard, "blocked")
            deb.assert_state_absent(route)
            print("OZERO_INSTALLED_STARTUP_ROUTE_FAILURE_RETAINED_GATE_OK", flush=True)
        else:
            assert_guard(namespace, guard, "handed-off")
            for address in DESTINATIONS:
                require(f"dev {TUN}" in deb.run_ip(namespace, "-" + str(ipaddress.ip_address(address).version),
                                                   "route", "get", address), "Candidate route is not protected")
            probe(namespace, user, "tunnel")
            print("OZERO_INSTALLED_STARTUP_HANDOFF_ACTUAL_TUNNEL_TRAFFIC_OK", flush=True)
            if route_first:
                print("OZERO_INSTALLED_STARTUP_DEFERRED_CLASSIFIER_HANDOFF_OK", flush=True)
            # A live candidate owns its own route; guard Stop cannot remove protection.
            require(broker.request("stop", guard, None).get("ok") is False, "Guard Stop bypassed candidate ownership")
            if kill:
                deb.kill_installed_classifier(namespace, result["pid"])
                deb.await_classifier_exit(broker, run)
                probe(namespace, user, "blocked")
                print("OZERO_INSTALLED_STARTUP_CANDIDATE_SIGKILL_RETAINED_ROUTE_OK", flush=True)
            deb.stop_lease_twice(broker, route)
            assert_guard(namespace, guard, "blocked")
    finally:
        if fail_domain is not None:
            fail_domain.unlink(missing_ok=True)
        deb.stop_lease_twice(broker, run)
        deb.stop_lease_twice(broker, tun)
    assert_guard(namespace, guard, "blocked")
    deb.assert_interface_absent(namespace, TUN)
    deb.assert_classifier_auxiliary_clean(namespace)


def exercise(uid, launcher):
    user = pwd.getpwuid(uid).pw_name
    client, peer = lab.create_pair()
    for namespace, device, address in ((client, "lab0", "2001:db8:5::1"), (peer, "lab1", "2001:db8:5::2")):
        deb.run_ip(namespace, "-6", "address", "add", address + "/64", "dev", device, "nodad")
    for address in DESTINATIONS:
        family = ipaddress.ip_address(address).version
        deb.run_ip(peer, "-" + str(family), "address", "add", address + ("/32" if family == 4 else "/128"), "dev", "lo")
    deb.run_ip(client, "-4", "route", "add", "default", "via", lab.ENDPOINT, "dev", "lab0")
    deb.run_ip(client, "-6", "route", "add", "default", "via", "2001:db8:5::2", "dev", "lab0")
    for family in ("-4", "-6"):
        require(not deb.run_ip(peer, family, "route", "show", "default"), "Physical decoy has an external gateway")
    install_peer_packet_counter(peer)
    directory = Path("/run/ozero-startup-lab")
    directory.mkdir()
    lab.prepare_resolver(Path("/run"), Path("/etc"))
    _, _, _, release, fail_domain, dns_state, shim = deb.write_resolvectl_shim(directory)
    log = directory / "physical.log"
    with ExitStack() as stack:
        stream = stack.enter_context(log.open("w"))
        physical = start_worker(stack, peer, user, "serve_physical", output=stream)
        deadline = time.monotonic() + 10
        while not log.read_text().startswith("ready\n"):
            require(physical.poll() is None and time.monotonic() < deadline, "Physical marker peer failed")
            time.sleep(.05)
        socks = start_worker(stack, client, user, "serve_socks")
        socks_port = int(wait_worker(socks, "port=").split("=", 1)[1])
        baseline = deb.network_policy_state(client)
        probe(client, user, "physical")
        probe_physical_udp(client, user)
        decoy = start_worker(stack, client, user, "continuous_decoy", continuous=True)
        wait_worker(decoy, "ready")
        before = packet_count(log)
        broker = deb.start_broker(client, uid, shim)
        deb.register_broker_cleanup(stack, broker, release)
        guard, ready = new_lease(broker, {"version": 1, "mode": "startup-guard"})
        require(ready == {"ready": "READY"}, "Startup guard returned unexpected JVM protocol fields")
        assert_guard(client, guard, "blocked")
        foreign = directory / "foreign-broker"
        foreign.mkdir()
        _, _, _, foreign_release, _, _, foreign_shim = deb.write_resolvectl_shim(foreign)
        second_broker = deb.start_broker(client, uid, foreign_shim)
        deb.register_broker_cleanup(stack, second_broker, foreign_release)
        require(second_broker.request("stop", guard, None).get("ok") is False,
                "Another live broker removed the startup guard")
        deb.close_broker(second_broker, foreign_release)
        assert_guard(client, guard, "blocked")
        print("OZERO_INSTALLED_STARTUP_FOREIGN_BROKER_REFUSED_OK", flush=True)
        # Baseline SYN/ACKs from the established control have settled before
        # the continuous sender is released. Count actual peer ingress, not
        # just successfully received application data.
        time.sleep(.15)
        baseline_packets = peer_packets(peer)
        require(all(count > 0 for count in baseline_packets), "Physical packet counters did not observe both controls")
        decoy.stdin.write("go\n")
        decoy.stdin.flush()
        probe(client, user, "blocked")
        progress = await_decoy_progress(decoy, 0)
        require_no_physical_delivery(log, before, peer, baseline_packets)
        print("OZERO_INSTALLED_STARTUP_INITIAL_PACKET_BLOCK_OK", flush=True)
        for options in ({"fail_domain": fail_domain}, {"kill": True}, {"route_first": True}):
            candidate(broker, client, user, guard, socks_port, **options)
            probe(client, user, "blocked")
            progress = await_decoy_progress(decoy, progress)
            require_no_physical_delivery(log, before, peer, baseline_packets)
        require(progress >= 20, "Independent continuous traffic was not exercised")
        require(decoy.poll() is None and physical.poll() is None and socks.poll() is None,
                "Independent packet observers died during candidate transitions")
        require_no_physical_delivery(log, before, peer, baseline_packets)
        print("OZERO_INSTALLED_STARTUP_CROSS_CANDIDATE_CONTINUITY_OK", flush=True)
        lab.stop_process(decoy)
        deb.stop_lease_twice(broker, guard)
        require(gate_snapshot(client) is None, "Startup packet guard survived explicit Stop")
        deb.close_broker(broker, release)
        require(not list(deb.STATE_DIRECTORY.glob("*.json")) and not dns_state.exists(),
                "Startup guard or candidate lease survived cleanup")
        require(deb.network_policy_state(client) == baseline, "Startup guard failed to restore original network state")
        probe(client, user, "physical")
        probe_physical_udp(client, user)
        require(packet_count(log) > before and all(now > old for now, old in zip(peer_packets(peer), baseline_packets)),
                "Both physical decoy packet families did not recover after explicit Stop")
        lab.command(*lab.netns(peer), "/usr/sbin/nft", "delete", "table", "inet", PEER_COUNTER_TABLE)
        print("OZERO_INSTALLED_STARTUP_EXPLICIT_STOP_RESTORE_OK", flush=True)
    print("OZERO_INSTALLED_STARTUP_GUARD_LOCAL_PROXY_LAB_OK", flush=True)


def isolated(uid, launcher, descriptors):
    policy.isolated(uid, launcher, descriptors, scenario=exercise)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--owner-uid", type=int, required=True)
    parser.add_argument("--launcher", required=True)
    args = parser.parse_args()
    require(os.geteuid() == 0 and args.owner_uid > 0, "Requires root with an unprivileged caller")
    launcher = Path(args.launcher).resolve(strict=True)
    require(launcher.name == "Ozero" and launcher.is_absolute(), "Expected installed Ozero launcher")
    with ExitStack() as stack:
        descriptors = []
        for kind in lab.NS_TYPES:
            fd = os.open("/proc/self/ns/" + kind, os.O_RDONLY)
            stack.callback(os.close, fd)
            descriptors.append(fd)
        subprocess.run(["/usr/bin/unshare", "--mount", "--net", "--pid", "--fork", "--kill-child",
                        "--mount-proc", "--propagation", "private", "--", *RUN, "-c",
                        'import runpy,sys; runpy.run_path(sys.argv[1])["isolated"]('
                        'int(sys.argv[2]),sys.argv[3],list(map(int,sys.argv[4:])))',
                        str(Path(__file__).resolve()), str(args.owner_uid), str(launcher), *map(str, descriptors)],
                       check=True, pass_fds=descriptors, timeout=300,
                       env={"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "LC_ALL": "C.UTF-8", "HOME": "/"})


if __name__ == "__main__":
    main()
