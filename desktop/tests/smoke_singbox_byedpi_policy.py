#!/usr/bin/env python3
"""Exercise the marked numeric-only ByeDPI SOCKS egress behind the actual sing-box classifier.

All traffic and route changes are confined to disposable network namespaces. The installed
helper smoke separately verifies that policy TUN admission requires its exact process lease.
"""

import argparse
from contextlib import ExitStack, contextmanager
import ipaddress
import json
import os
import re
from pathlib import Path
import select
import signal
import socket
import socketserver
import struct
import subprocess
import sys
import tempfile
import threading
import time
import uuid

from smoke_byedpi_traffic import read_exact, reserve_loopback_port, stop_process
from smoke_singbox_bridge_fakeip import namespace_exists, run

NAMESPACE = "ozero-marked-bydpi-test"
PEER_NAMESPACE = "ozero-marked-bydpi-peer"
FORWARD_NAMESPACE = "ozero-marked-bydpi-forward"
PEERS = ("10.253.37.2", "fd42:253:37::2")
NAMES = ("marked-v4.test", "marked-v6.test")
OTHER = "unresolved-other.test"
BLOCKED = "blocked.test"
PORT = 18443
MARK = "438/0xffffffff"
MARK_PRIORITY = "100"
PAYLOAD = b"ozero-marked-byedpi-policy-traffic"
PEER_SCRIPT = r'''
import socket, sys, threading, time

def serve(address, port):
    family = socket.AF_INET6 if ':' in address else socket.AF_INET
    tcp = socket.socket(family, socket.SOCK_STREAM)
    udp = socket.socket(family, socket.SOCK_DGRAM)
    tcp.bind((address, port))
    udp.bind((address, port))
    tcp.listen(8)
    def echo(conn):
        with conn:
            while data := conn.recv(4096):
                conn.sendall(data)
    def stream():
        while True:
            conn, _ = tcp.accept()
            threading.Thread(target=echo, args=(conn,), daemon=True).start()
    def datagrams():
        while True:
            data, client = udp.recvfrom(65535)
            udp.sendto(data, client)
    threading.Thread(target=stream, daemon=True).start()
    threading.Thread(target=datagrams, daemon=True).start()

for address in sys.argv[2:]:
    for port in map(int, sys.argv[1].split(',')):
        serve(address, port)
print('ready', flush=True)
while True: time.sleep(60)
'''


def mark_rule(family, command):
    run(["ip", f"-{family}", "rule", command, "pref", MARK_PRIORITY, "fwmark", MARK, "lookup", "main"])


def output_gate(family, command, *, allow_marked=True):
    # A destination FIB blackhole also affects Linux source validation of replies.
    # Filter only namespace-local OUTPUT; leave the connected veth reverse route intact.
    binary = "iptables" if family == 4 else "ip6tables"
    peer = PEERS[0] if family == 4 else PEERS[1]
    rule = ["-d", peer]
    if allow_marked:
        rule += ["-m", "mark", "!", "--mark", MARK]
    run([binary, "-w", command, "OUTPUT", *rule, "-j", "REJECT"])


def assert_unmarked_blocked():
    for peer in PEERS:
        try:
            with socket.create_connection((peer, PORT), timeout=2):
                pass
        except OSError:
            continue
        raise RuntimeError("Unmarked traffic reached the isolated peer despite the output gate")


def create_peer():
    run(["ip", "link", "set", "lo", "up"])
    # An isolated default exists for sing-box interface discovery; this dummy has no outside peer.
    run(["ip", "link", "add", "ozbpdummy", "type", "dummy"])
    run(["ip", "addr", "add", "198.51.100.1/24", "dev", "ozbpdummy"])
    run(["ip", "link", "set", "ozbpdummy", "up"])
    run(["ip", "route", "add", "default", "dev", "ozbpdummy"])
    run(["ip", "link", "add", "ozbph1", "type", "veth", "peer", "name", "ozbpp1"])
    run(["ip", "link", "set", "ozbpp1", "netns", PEER_NAMESPACE])
    for family, host, peer in ((4, "10.253.37.1/24", PEERS[0]), (6, "fd42:253:37::1/64", PEERS[1])):
        mask = 24 if family == 4 else 64
        run(["ip", f"-{family}", "addr", "add", host, "dev", "ozbph1"] + (["nodad"] if family == 6 else []))
        args = ["ip", "-n", PEER_NAMESPACE, f"-{family}", "addr", "add", f"{peer}/{mask}", "dev", "ozbpp1"]
        run(args + (["nodad"] if family == 6 else []))
        mark_rule(family, "add")
        output_gate(family, "-A")
    run(["ip", "link", "set", "ozbph1", "up"])
    run(["ip", "-n", PEER_NAMESPACE, "link", "set", "ozbpp1", "up"])
    run(["ip", "-n", PEER_NAMESPACE, "link", "set", "lo", "up"])


def domain_header(name, port):
    encoded = name.encode("ascii")
    return b"\x03" + bytes([len(encoded)]) + encoded + struct.pack("!H", port)


def destination_header(name, port):
    try:
        address = ipaddress.ip_address(name)
    except ValueError:
        return domain_header(name, port)
    return bytes([1 if address.version == 4 else 4]) + address.packed + struct.pack("!H", port)


def bind_address(connection):
    response = read_exact(connection, 4)
    if response[:3] != b"\x05\x00\x00":
        raise RuntimeError(f"Policy SOCKS request failed (status {response[1]})")
    if response[3] == 1:
        host = str(ipaddress.IPv4Address(read_exact(connection, 4)))
    elif response[3] == 4:
        host = str(ipaddress.IPv6Address(read_exact(connection, 16)))
    else:
        raise RuntimeError("The local SOCKS relay did not return a numeric bind address")
    return host, struct.unpack("!H", read_exact(connection, 2))[0]


def open_socks(port):
    connection = socket.create_connection(("127.0.0.1", port), timeout=4)
    connection.settimeout(4)
    try:
        connection.sendall(b"\x05\x01\x00")
        if read_exact(connection, 2) != b"\x05\x00":
            raise RuntimeError("SOCKS negotiation failed")
        return connection
    except BaseException:
        connection.close()
        raise


def verify_tcp(port, name):
    with open_socks(port) as connection:
        connection.sendall(b"\x05\x01\x00" + destination_header(name, PORT))
        bind_address(connection)
        connection.sendall(PAYLOAD)
        if read_exact(connection, len(PAYLOAD)) != PAYLOAD:
            raise RuntimeError(f"Unexpected TCP response for {name}")


def verify_udp(port, name, *, direct_ciadpi=False):
    with open_socks(port) as connection, socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
        udp.bind(("127.0.0.1", 0))
        udp.settimeout(4)
        # Pinned CIADPI proxy.c udp_associate treats a nonzero requested port
        # as the upstream destination, not a client's local UDP source port.
        # Its actual sing-box client sends a zero port and the first datagram
        # supplies the numeric destination. Keep the original classifier
        # ingress test's standard explicit client endpoint unchanged.
        associate_port = 0 if direct_ciadpi else udp.getsockname()[1]
        connection.sendall(b"\x05\x03\x00\x01\x7f\x00\x00\x01" + struct.pack("!H", associate_port))
        host, relay = bind_address(connection)
        if host not in {"0.0.0.0", "127.0.0.1"}:
            raise RuntimeError("Policy SOCKS relay unexpectedly left loopback")
        udp.connect(("127.0.0.1", relay))
        udp.sendall(b"\x00\x00\x00" + destination_header(name, PORT) + PAYLOAD)
        result = udp.recv(65_535)
        if result[:3] != b"\x00\x00\x00" or not result.endswith(PAYLOAD):
            raise RuntimeError(f"Unexpected UDP response for {name}")


def expect_blocked(port, name):
    try:
        verify_tcp(port, name)
    except (RuntimeError, OSError):
        return
    raise RuntimeError("Unmarked egress reached the protected native test peer")


class DomainEchoSocks(socketserver.BaseRequestHandler):
    """A second proxy that requires an unresolved domain and echoes without using DNS."""

    def handle(self):
        connection = self.request
        connection.settimeout(5)
        greeting = read_exact(connection, 2)
        read_exact(connection, greeting[1])
        connection.sendall(b"\x05\x00")
        request = read_exact(connection, 4)
        if request != b"\x05\x01\x00\x03":
            raise RuntimeError("Unrelated proxy destination must remain an FQDN")
        host = read_exact(connection, read_exact(connection, 1)[0]).decode("ascii")
        read_exact(connection, 2)
        self.server.observed.append(host)
        connection.sendall(b"\x05\x00\x00\x01\x7f\x00\x00\x01\x00\x00")
        while payload := connection.recv(4096):
            connection.sendall(payload)


def run_policy(byedpi, singbox):
    peer = subprocess.Popen(["ip", "netns", "exec", PEER_NAMESPACE, sys.executable, "-u", "-c", PEER_SCRIPT,
                             str(PORT), *PEERS], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    proxy = classifier = other = None
    proxy_log = tempfile.TemporaryFile()
    try:
        if not select.select([peer.stdout], [], [], 10)[0] or peer.stdout.readline().strip() != "ready":
            raise RuntimeError("Isolated native TCP/UDP peer did not become ready")
        assert_unmarked_blocked()
        other = socketserver.ThreadingTCPServer(("127.0.0.1", 0), DomainEchoSocks)
        other.daemon_threads = True
        other.observed = []
        threading.Thread(target=other.serve_forever, daemon=True).start()
        bye_port, policy_port = reserve_loopback_port(), reserve_loopback_port()
        while policy_port == bye_port:
            policy_port = reserve_loopback_port()
        proxy = subprocess.Popen([byedpi, "--ip", "127.0.0.1", "--port", str(bye_port), "-N", "-x", "2"],
                                 stdout=proxy_log, stderr=subprocess.STDOUT)
        config = {
            "log": {"level": "info"},
            "inbounds": [{"type": "socks", "tag": "test-in", "listen": "127.0.0.1", "listen_port": policy_port}],
            "outbounds": [
                {"type": "socks", "tag": "engine", "server": "127.0.0.1", "server_port": bye_port},
                {"type": "socks", "tag": "other", "server": "127.0.0.1", "server_port": other.server_address[1]},
                {"type": "block", "tag": "block"},
            ],
            "dns": {"servers": [{"type": "hosts", "tag": "engine-dns", "predefined": dict(zip(NAMES, ([p] for p in PEERS)))}],
                    "final": "engine-dns"},
            "route": {"rules": [
                {"domain": [BLOCKED], "action": "route", "outbound": "block"},
                {"domain": list(NAMES), "action": "resolve", "server": "engine-dns"},
                {"domain": list(NAMES), "action": "route", "outbound": "engine"},
            ], "final": "other"},
        }
        with tempfile.TemporaryDirectory(prefix="ozero-marked-byedpi-") as directory, tempfile.TemporaryFile() as log:
            settings = Path(directory) / "config.json"
            settings.write_text(json.dumps(config), encoding="utf-8")
            run([singbox, "check", "-c", str(settings)])
            classifier = subprocess.Popen([singbox, "run", "-c", str(settings)], stdout=log, stderr=subprocess.STDOUT)
            try:
                deadline = time.monotonic() + 10
                last_error = None
                while True:
                    if classifier.poll() is not None or proxy.poll() is not None or time.monotonic() >= deadline:
                        raise RuntimeError("Marked native policy did not become ready") from last_error
                    try:
                        verify_tcp(policy_port, NAMES[0])
                        break
                    except (RuntimeError, OSError) as failure:
                        last_error = failure
                        time.sleep(.2)
                verify_tcp(policy_port, OTHER)
                expect_blocked(policy_port, BLOCKED)
                if other.observed != [OTHER]:
                    raise RuntimeError("Scoped resolution/block rule unexpectedly touched the unrelated SOCKS target")
                for name in NAMES:
                    verify_tcp(policy_port, name)
                    verify_udp(policy_port, name)
                # Temporarily revoke the marked IPv4 exception; IPv6 and the other
                # local SOCKS proxy must remain usable without broad DNS resolution.
                output_gate(4, "-A", allow_marked=False)
                try:
                    expect_blocked(policy_port, NAMES[0])
                    verify_tcp(policy_port, OTHER)
                    verify_tcp(policy_port, NAMES[1])
                finally:
                    output_gate(4, "-D", allow_marked=False)
                verify_tcp(policy_port, NAMES[0])
                assert_unmarked_blocked()
                print("OZERO_MARKED_BYEDPI_POLICY_IPV4_IPV6_TCP_UDP_OK", flush=True)
            except BaseException:
                log.seek(0)
                print(log.read().decode(errors="replace")[-4000:], file=sys.stderr)
                raise
    finally:
        if other is not None:
            other.shutdown()
            other.server_close()
        for process in (classifier, proxy, peer):
            if process is not None:
                stop_process(process)
        proxy_log.seek(0)
        print(proxy_log.read().decode(errors="replace")[-4000:], file=sys.stderr)
        proxy_log.close()


# The gate is an architectural *isolated lab* for ordinary routed IP
# packets, not an application lease or a claim about every Linux engine.
# Keep the FIB usable for reverse-path validation. No foreign nft rules,
# offloaded flows, or L2 bridging are present in these fresh namespaces.
ATTEMPT_TABLE = "ozero_attempt_gate_lab"
DECOY_TABLE = "ozero_attempt_decoy_lab"
DECOY_PORT = PORT + 1
PLAIN_PROBE = r"""
import socket, sys
allowed, mark, port = sys.argv[1] == 'allow', int(sys.argv[2]), int(sys.argv[3])
payload = b'ozero-attempt-decoy'
for address in sys.argv[4:]:
    family = socket.AF_INET6 if ':' in address else socket.AF_INET
    for kind in (socket.SOCK_STREAM, socket.SOCK_DGRAM):
        with socket.socket(family, kind) as client:
            client.settimeout(1)
            if mark:
                client.setsockopt(socket.SOL_SOCKET, 36, mark)
            if client.getsockopt(socket.SOL_SOCKET, 36) != mark:
                raise RuntimeError('Unexpected decoy socket mark')
            reached = False
            try:
                client.connect((address, port))
                if not allowed and kind == socket.SOCK_STREAM:
                    raise RuntimeError('A denied TCP connection reached the peer')
                client.sendall(payload)
                if kind == socket.SOCK_STREAM:
                    response = client.makefile('rb').read(len(payload))
                else:
                    response = client.recv(1024)
                if not allowed and response:
                    raise RuntimeError('A denied packet reached the peer')
                reached = response == payload
            except OSError:
                pass
            if reached != allowed:
                raise RuntimeError('Unexpected direct TCP/UDP outcome: ' + address)
"""


def require_isolated_client():
    expected = Path("/var/run/netns") / NAMESPACE
    if os.geteuid() != 0 or os.stat(expected).st_ino != os.stat("/proc/self/ns/net").st_ino:
        raise RuntimeError("Attempt test requires its own disposable network namespace")
    if socket.if_nameindex() != [(1, "lo")]:
        raise RuntimeError("Unexpected interfaces before isolated test setup")


def install_decoy_counter():
    # A different port from all marked candidate traffic. Count arriving
    # TCP SYNs/data and UDP packets, even if a reverse-path block hides a leak.
    commands = [
        f"create table inet {DECOY_TABLE}",
        f"add chain inet {DECOY_TABLE} input {{ type filter hook input priority filter; policy accept; }}",
        f"add rule inet {DECOY_TABLE} input tcp dport {DECOY_PORT} counter",
        f"add rule inet {DECOY_TABLE} input udp dport {DECOY_PORT} counter",
        f"add chain inet {DECOY_TABLE} scope_input {{ type filter hook input priority filter; policy accept; }}",
        f"add rule inet {DECOY_TABLE} scope_input tcp dport {PORT} counter",
        f"add rule inet {DECOY_TABLE} scope_input udp dport {PORT} counter",
    ]
    subprocess.run(["ip", "netns", "exec", PEER_NAMESPACE, "nft", "-f", "-"],
                   input="\n".join(commands) + "\n", text=True,
                   stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=5, check=True)


def decoy_packets(port=DECOY_PORT):
    if port not in (DECOY_PORT, PORT):
        raise ValueError("unknown disposable peer port")
    chain = "input" if port == DECOY_PORT else "scope_input"
    result = run(["ip", "netns", "exec", PEER_NAMESPACE, "nft", "-j",
                  "list", "chain", "inet", DECOY_TABLE, chain])
    counters = [expr["counter"]["packets"]
                for entry in json.loads(result.stdout)["nftables"]
                for expr in entry.get("rule", {}).get("expr", [])
                if "counter" in expr]
    if len(counters) != 2:
        raise RuntimeError("Missing independent TCP/UDP decoy counters")
    return sum(counters)


def plain_probe(allowed, *, namespace=None, mark=0, port=DECOY_PORT):
    prefix = ["ip", "netns", "exec", namespace] if namespace else []
    before = decoy_packets(port)
    run([*prefix, sys.executable, "-c", PLAIN_PROBE, "allow" if allowed else "deny",
         str(mark), str(port), *PEERS])
    after = decoy_packets(port)
    if (allowed and after <= before) or (not allowed and after != before):
        raise RuntimeError("Independent decoy packet counters contradict the expected gate outcome")


def configure_forward_peer():
    # A real routed second namespace, not a socket in the guarded namespace.
    run(["ip", "link", "add", "ozbpfh1", "type", "veth", "peer", "name", "ozbpfc1"])
    run(["ip", "link", "set", "ozbpfc1", "netns", FORWARD_NAMESPACE])
    run(["ip", "link", "set", "ozbpfh1", "up"])
    run(["ip", "-n", FORWARD_NAMESPACE, "link", "set", "ozbpfc1", "up"])
    run(["ip", "-n", FORWARD_NAMESPACE, "link", "set", "lo", "up"])
    for family, host, client, network, gateway in (
        (4, "10.253.38.1", "10.253.38.2", "10.253.38.0/24", "10.253.37.1"),
        (6, "fd42:253:38::1", "fd42:253:38::2", "fd42:253:38::/64", "fd42:253:37::1"),
    ):
        mask = 24 if family == 4 else 64
        addr = ["nodad"] if family == 6 else []
        run(["ip", f"-{family}", "addr", "add", f"{host}/{mask}", "dev", "ozbpfh1", *addr])
        run(["ip", "-n", FORWARD_NAMESPACE, f"-{family}", "addr", "add",
             f"{client}/{mask}", "dev", "ozbpfc1", *addr])
        run(["ip", "-n", FORWARD_NAMESPACE, f"-{family}", "route", "add",
             "default", "via", host, "dev", "ozbpfc1"])
        run(["ip", "-n", PEER_NAMESPACE, f"-{family}", "route", "add",
             network, "via", gateway, "dev", "ozbpp1"])
    # These sysctls are namespace-local and only enable the controlled
    # forwarded decoy, never disable reverse-path filtering.
    Path("/proc/sys/net/ipv4/ip_forward").write_text("1\n", encoding="ascii")
    Path("/proc/sys/net/ipv6/conf/all/forwarding").write_text("1\n", encoding="ascii")


def checked_scope_rhs(value, scope_path, scope_inode, scope_root=Path("/sys/fs/cgroup")):
    expected = str(scope_inode)
    if (type(value) is int and value == scope_inode) or value == expected:
        return expected
    if value == scope_path:
        path = scope_root / scope_path
        if path.is_symlink() or path.stat().st_ino != scope_inode:
            raise RuntimeError("The displayed cgroup path no longer identifies the exact scope")
        return expected
    raise RuntimeError("Unexpected cgroup selector identity in the disposable gate")


def canonical_scope_snapshot(entries, text, scope_path, scope_inode, scope_root=Path("/sys/fs/cgroup")):
    # nft 1.0.2 represents this kernel uint64 as a live relative cgroup
    # path, then a decimal JSON string after the cgroup disappears. Its JSON
    # socket expression also omits ancestor level, so compare a full text
    # snapshot as well and retain that exact level. Never drop a rule/handle.
    selectors = 0
    for entry in entries:
        rule = entry.get("rule", {})
        for expression in rule.get("expr", []):
            match = expression.get("match", {})
            left = match.get("left")
            socket_selector = left.get("socket", {}) if isinstance(left, dict) else {}
            if socket_selector.get("key") != "cgroupv2":
                continue
            canonical = socket_selector in ({"key": "cgroupv2"}, {"key": "cgroupv2", "level": 2})
            if rule.get("chain") != "output" or match.get("op") != "==" or not canonical:
                raise RuntimeError("Unexpected cgroup predicate in the disposable gate")
            match["right"] = checked_scope_rhs(match.get("right"), scope_path, scope_inode, scope_root)
            selectors += 1
    if selectors != 2:
        raise RuntimeError("Expected exactly two immutable socket-cgroup selectors")

    token = re.compile(r'(?<!\S)(socket cgroupv2 level 2(?: ==)? )("[^"\n]*"|[0-9]+)(?=\s|$)')

    def normalize_selector(match):
        token_value = match.group(2)
        if token_value.startswith('"'):
            # A quoted decimal is a PATH, not the raw kernel numeric ID.
            # JSON 1.0.2 loses this distinction, so the text check must keep it.
            if token_value != f'"{scope_path}"':
                raise RuntimeError("Unexpected cgroup path in the textual gate")
            checked_scope_rhs(scope_path, scope_path, scope_inode, scope_root)
        elif token_value != str(scope_inode):
            raise RuntimeError("Unexpected numeric cgroup ID in the textual gate")
        return match.group(1) + str(scope_inode)

    normalized, count = token.subn(normalize_selector, text)
    if count != 2:
        raise RuntimeError("Expected the same exact socket-cgroup level in both rules")
    return entries, normalized


def packet_gate_snapshot(owner, scope=None):
    result = run(["nft", "-j", "list", "table", "inet", ATTEMPT_TABLE])
    entries = [entry for entry in json.loads(result.stdout)["nftables"] if "metainfo" not in entry]
    table = next(entry["table"] for entry in entries if "table" in entry)
    if not any(entry.get("chain", {}).get("name") == owner for entry in entries):
        raise RuntimeError("The test packet gate has lost its exact owner")
    if scope is None:
        return table["handle"], entries
    text = run(["nft", "-a", "list", "table", "inet", ATTEMPT_TABLE]).stdout
    return table["handle"], *canonical_scope_snapshot(entries, text, *scope)


ATTEMPT_SCOPE_MARK = 0x40000000 | 438


def scoped_bootstrap_rules(prefix, chain, scope_path):
    # Test only: an exact systemd-owned socket cgroup must match *before*
    # setting the reserved per-packet provenance mark. The final hook only
    # admits that mark on the expected physical link and destination/port.
    result = []
    for family, address in zip(("ip", "ip6"), PEERS):
        destination = f"{family} daddr {address} meta l4proto {{ tcp, udp }} th dport {PORT}"
        if chain == "output":
            result.append(
                f'{prefix} meta skuid 0 socket cgroupv2 level 2 "{scope_path}" '
                f'{destination} meta mark 438 meta mark set {ATTEMPT_SCOPE_MARK} accept'
            )
        else:
            result.append(
                f'{prefix} oifname "ozbph1" {destination} meta mark {ATTEMPT_SCOPE_MARK} meta mark set 438 accept'
            )
    return result


def install_packet_gate(owner, scope_path=None, scope_inode=None):
    lines = [
        f"create table inet {ATTEMPT_TABLE}",
        f"add chain inet {ATTEMPT_TABLE} {owner}",
        f"add chain inet {ATTEMPT_TABLE} output {{ type filter hook output priority 100; policy drop; }}",
        f"add chain inet {ATTEMPT_TABLE} forward {{ type filter hook forward priority 100; policy drop; }}",
        f"add chain inet {ATTEMPT_TABLE} final_egress {{ type filter hook postrouting priority 300; policy drop; }}",
    ]
    for chain in ("output", "final_egress"):
        prefix = f"add rule inet {ATTEMPT_TABLE} {chain}"
        lines.append(f'{prefix} oifname "lo" accept')
        if scope_path is None:
            lines.append(f"{prefix} meta mark 438 accept")
        else:
            lines.extend(scoped_bootstrap_rules(prefix, chain, scope_path))
        lines.append(
            f'{prefix} oifname {{ "ozbph1", "ozbpfh1" }} '
            "ip6 hoplimit 255 icmpv6 type { 133, 135, 136 } icmpv6 code 0 accept",
        )
    subprocess.run(["nft", "-f", "-"], input="\n".join(lines) + "\n", text=True,
                   stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=5, check=True)
    scope = (scope_path, scope_inode) if scope_path is not None else None
    return packet_gate_snapshot(owner, scope)


def remove_packet_gate(owner, expected, scope=None):
    actual = packet_gate_snapshot(owner, scope)
    if actual != expected:
        # These are synthetic test rules/handles, never real machine policy.
        print("TEST_GATE_EXPECTED=" + repr(expected)[:6000], file=sys.stderr)
        print("TEST_GATE_OBSERVED=" + repr(actual)[:6000], file=sys.stderr)
        raise RuntimeError("Refusing to remove a changed packet gate")
    run(["nft", "delete", "table", "inet", "handle", str(actual[0])])


def marked_candidate(byedpi, log):
    port = reserve_loopback_port()
    process = subprocess.Popen([byedpi, "--ip", "127.0.0.1", "--port", str(port), "-N", "-x", "2"],
                               stdout=log, stderr=subprocess.STDOUT)
    try:
        deadline = time.monotonic() + 10
        while True:
            if process.poll() is not None or time.monotonic() >= deadline:
                raise RuntimeError("Marked bootstrap candidate did not become ready")
            try:
                verify_tcp(port, PEERS[0])
                break
            except (OSError, RuntimeError):
                time.sleep(.2)
        for address in PEERS:
            verify_tcp(port, address)
            verify_udp(port, address, direct_ciadpi=True)
        return process
    except BaseException:
        stop_process(process)
        raise


SCOPED_START = """
import os, sys
path = next(line[3:].strip() for line in open('/proc/self/cgroup') if line.startswith('0::'))
print(str(os.getpid()) + '\\t' + path, flush=True)
# The actual native executable has not started or opened a socket.
if sys.stdin.buffer.readline() != b'go\\n':
    raise RuntimeError('Native scope startup was not authorized')
os.execv(sys.argv[1], sys.argv[1:])
"""


def require_owned_scope(receipt, process_pid, unit):
    pid_text, cgroup = receipt.split("\t", 1)
    pid = int(pid_text)
    expected = "/system.slice/" + unit
    if pid <= 1 or pid != process_pid or cgroup != expected:
        raise RuntimeError("systemd did not assign the exact disposable scope")
    if os.stat(f"/proc/{pid}/ns/net").st_ino != os.stat("/proc/self/ns/net").st_ino:
        raise RuntimeError("Scoped native worker is not in the disposable network namespace")
    proc_scope = next(line[3:] for line in Path(f"/proc/{pid}/cgroup").read_text().splitlines()
                      if line.startswith("0::"))
    if proc_scope != expected:
        raise RuntimeError("Scoped worker identity changed before native startup")
    directory = Path("/sys/fs/cgroup") / expected.lstrip("/")
    for path in (directory, directory / "cgroup.procs"):
        if path.is_symlink() or path.stat().st_uid != 0 or path.stat().st_mode & 0o022:
            raise RuntimeError("The scoped worker cgroup is not exclusively root-owned")
    members = {int(value) for value in (directory / "cgroup.procs").read_text().splitlines()}
    if members != {pid}:
        raise RuntimeError("Unexpected member in the disposable bootstrap scope")
    metadata = scope_metadata(unit)
    if metadata.get("ControlGroup") != expected or not uuid.UUID(metadata["InvocationID"]).int:
        raise RuntimeError("systemd has not confirmed the exact disposable scope")
    return pid, expected.lstrip("/"), metadata["InvocationID"], directory.stat().st_ino


def scope_metadata(unit):
    result = run(["systemctl", "show", "--property=ControlGroup", "--property=InvocationID", unit])
    return dict(line.split("=", 1) for line in result.stdout.splitlines() if "=" in line)


def require_private_mount_namespace(path):
    parent = os.getppid()
    if parent <= 1 or Path(f"/proc/{parent}/ns/mnt").stat().st_ino == Path("/proc/self/ns/mnt").stat().st_ino:
        raise RuntimeError("Refusing to mount in the parent mount namespace")
    propagation = run(["findmnt", "-n", "-T", str(path), "-o", "PROPAGATION"]).stdout.strip()
    if propagation not in {"private", "slave"}:
        raise RuntimeError("The disposable mount namespace could propagate changes")


def require_readonly_cgroup_mount(path):
    if run(["stat", "-f", "-c", "%T", str(path)]).stdout.strip() != "cgroup2fs":
        raise RuntimeError("Expected an actual cgroup2 hierarchy")
    if "ro" not in run(["findmnt", "-n", "-T", str(path), "-o", "VFS-OPTIONS"]).stdout.strip().split(","):
        raise RuntimeError("The disposable hierarchy mount is not read-only")


@contextmanager
def readonly_cgroup_bind(source, target):
    require_private_mount_namespace(target)
    source_identity = source.stat()
    run(["mount", "--bind", str(source), str(target)])
    try:
        run(["mount", "-o", "remount,bind,ro,nosuid,nodev,noexec", str(target)])
        mapped = target.stat()
        if (mapped.st_dev, mapped.st_ino) != (source_identity.st_dev, source_identity.st_ino):
            raise RuntimeError("The visible hierarchy is not the exact cgroup2 mount")
        require_readonly_cgroup_mount(target)
        yield
    finally:
        run(["umount", str(target)])


def run_mount_stage(byedpi, singbox):
    # BEFORE ip netns exec can replace sysfs, stage the real hierarchy in
    # an independently unshared, non-propagating mount namespace. A bind
    # from another namespace's /proc/PID/root would be rejected by Linux.
    source = Path("/sys/fs/cgroup")
    if os.geteuid() != 0 or not (source / "cgroup.controllers").is_file():
        raise RuntimeError("The test needs root and a unified cgroup2 hierarchy")
    with tempfile.TemporaryDirectory(prefix="ozero-attempt-cgroup-") as directory:
        staging = Path(directory)
        with readonly_cgroup_bind(source, staging):
            # Keep all real traffic and cleanup markers in the CI job log.
            subprocess.run(
                ["ip", "netns", "exec", NAMESPACE, sys.executable, __file__, "--inside",
                 "--scope-hierarchy", str(staging), "--byedpi", byedpi, "--singbox", singbox],
                check=True,
            )


@contextmanager
def visible_scope_hierarchy(staging):
    # The staging bind is now IN this namespace, inherited across the
    # nested ip-netns mount unshare. Only this read-only view is exposed.
    source = Path(staging)
    target = Path("/sys/fs/cgroup")
    require_readonly_cgroup_mount(source)
    if not (source / "cgroup.controllers").is_file() or target.is_symlink() or not target.is_dir():
        raise RuntimeError("Invalid disposable cgroup mount boundary")
    with readonly_cgroup_bind(source, target):
        yield


def run_owned_scope_gate(byedpi, log):
    # Reuse the already-isolated peer and route setup. systemd, not an
    # arbitrary write into its cgroup hierarchy, owns the transient scope.
    if os.geteuid() != 0 or os.stat(Path("/var/run/netns") / NAMESPACE).st_ino != os.stat("/proc/self/ns/net").st_ino:
        raise RuntimeError("Scoped bootstrap proof must run in its disposable namespace")
    unit = "ozero-attempt-" + uuid.uuid4().hex + ".scope"
    owner = "owner_" + uuid.uuid4().hex
    check = subprocess.run(["systemctl", "show", "--property=LoadState", "--value", unit],
                           capture_output=True, text=True, timeout=5)
    if check.stdout.strip() != "not-found":
        raise RuntimeError("Cannot reserve a fresh disposable systemd scope")
    port = reserve_loopback_port()
    child = None
    pidfd = None
    gate = None
    invocation = None
    scope_inode = None
    try:
        child = subprocess.Popen(
            ["systemd-run", "--scope", "--quiet", "--system", "--no-ask-password", "--collect",
             "--unit=" + unit, "--slice=system.slice",
             "--", sys.executable, "-u", "-c", SCOPED_START,
             byedpi, "--ip", "127.0.0.1", "--port", str(port), "-N", "-x", "2"],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=log,
        )
        if not select.select([child.stdout], [], [], 12)[0]:
            raise RuntimeError("Disposable native scope did not publish its blocked startup identity")
        receipt = child.stdout.readline(512).decode("ascii").strip()
        pid, scope_path, invocation, scope_inode = require_owned_scope(receipt, child.pid, unit)
        pidfd = os.pidfd_open(pid)
        scope = (scope_path, scope_inode)
        gate = install_packet_gate(owner, *scope)
        # Same UID/root, exact endpoint AND port, correct original mark on a
        # socket OUTSIDE the exclusive cgroup. The final tag alone is also denied.
        plain_probe(False, mark=438, port=PORT)
        plain_probe(False, mark=ATTEMPT_SCOPE_MARK, port=PORT)
        child.stdin.write(b"go\n")
        child.stdin.flush()
        child.stdin.close()
        deadline = time.monotonic() + 10
        while True:
            if child.poll() is not None or time.monotonic() >= deadline:
                raise RuntimeError("Scoped marked candidate did not become ready")
            try:
                verify_tcp(port, PEERS[0])
                break
            except (OSError, RuntimeError):
                time.sleep(.2)
        for address in PEERS:
            verify_tcp(port, address)
            verify_udp(port, address, direct_ciadpi=True)
        print("OZERO_ATTEMPT_GATE_SCOPED_IPV4_IPV6_TCP_UDP_OK", flush=True)
        signal.pidfd_send_signal(pidfd, signal.SIGKILL)
        if child.wait(timeout=8) != -signal.SIGKILL:
            raise RuntimeError("Expected exact scoped candidate to die by SIGKILL")
        print("OZERO_ATTEMPT_GATE_SCOPED_CHILD_EXIT_OK", flush=True)
        time.sleep(.2)
        # Losing the scoped native process leaves the independent default
        # deny in place. An unrelated marked socket cannot inherit its permission.
        plain_probe(False, mark=438, port=PORT)
        print("OZERO_ATTEMPT_GATE_SCOPED_TRAFFIC_AND_EXIT_BLOCK_OK", flush=True)
        remove_packet_gate(owner, gate, scope)
        gate = None
        plain_probe(True)
        print("OZERO_ATTEMPT_GATE_EXACT_CGROUP_SOCKET_PROVENANCE_OK", flush=True)
    finally:
        with ExitStack() as cleanup:
            # Never strand a native child or the test's own filter on failure.
            if gate is not None:
                cleanup.callback(remove_packet_gate, owner, gate, scope)
            if child is not None:
                cleanup.callback(child.stdout.close)
                if not child.stdin.closed:
                    cleanup.callback(child.stdin.close)

                def retire_child():
                    try:
                        if pidfd is not None:
                            try:
                                signal.pidfd_send_signal(pidfd, signal.SIGKILL)
                            except ProcessLookupError:
                                pass
                            finally:
                                os.close(pidfd)
                    finally:
                        try:
                            if child.poll() is None:
                                stop_process(child)
                            else:
                                child.wait()
                        finally:
                            # Stop only the exact verified invocation if it
                            # still exists; the process group is already reaped.
                            directory = Path("/sys/fs/cgroup/system.slice") / unit
                            if invocation is not None and directory.exists():
                                metadata = scope_metadata(unit)
                                if (metadata.get("InvocationID") == invocation and
                                        metadata.get("ControlGroup") == "/system.slice/" + unit and
                                        directory.stat().st_ino == scope_inode):
                                    run(["systemctl", "stop", unit])
                            if directory.exists() and (directory / "cgroup.procs").read_text().strip():
                                raise RuntimeError("The disposable scope still owns live processes")
                            tail = child.stdout.read(65_536)
                            if tail:
                                log.write(tail)

                cleanup.callback(retire_child)


def run_attempt_packet_gate(byedpi, staging):
    configure_forward_peer()
    peer = None
    candidate = None
    owner = "owner_" + uuid.uuid4().hex
    gate = None
    rpf_paths = [Path("/proc/sys/net/ipv4/conf") / name / "rp_filter"
                 for name in ("all", "ozbph1", "ozbpfh1")]
    original_rpf = [path.read_text(encoding="ascii") for path in rpf_paths]
    # Test strict and loose reverse validation with no changes to src_valid_mark
    # or a reverse-path exception; the main routes are still available.
    src_marks = [path.with_name("src_valid_mark") for path in rpf_paths]
    original_src_marks = [path.read_text(encoding="ascii") for path in src_marks]
    log = tempfile.TemporaryFile()
    try:
        peer = subprocess.Popen(
            ["ip", "netns", "exec", PEER_NAMESPACE, sys.executable, "-u", "-c", PEER_SCRIPT,
             f"{PORT},{DECOY_PORT}", *PEERS], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
        )
        if not select.select([peer.stdout], [], [], 10)[0] or peer.stdout.readline().strip() != "ready":
            raise RuntimeError("Isolated attempt peer did not become ready")
        for family in (4, 6):
            # Remove the previous smoke's firewall gate so it cannot mask a
            # failure in this independent nft experiment.
            output_gate(family, "-D")
            mark_rule(family, "del")
            run(["ip", f"-{family}", "rule", "add", "pref", "10001", "fwmark", MARK, "lookup", "main"])
        for path in rpf_paths:
            path.write_text("1\n", encoding="ascii")
        install_decoy_counter()
        plain_probe(True)
        plain_probe(True, namespace=FORWARD_NAMESPACE)
        # The gate also blocks pre-existing unmarked TCP streams.
        with socket.create_connection((PEERS[0], DECOY_PORT), timeout=2) as existing:
            existing.settimeout(1)
            existing.sendall(PAYLOAD)
            if read_exact(existing, len(PAYLOAD)) != PAYLOAD:
                raise RuntimeError("Existing decoy stream is not reachable before lockdown")
            gate = install_packet_gate(owner)
            # Let the local, pre-gate delayed ACK settle before measuring new
            # packets; no marked native traffic uses this decoy port.
            time.sleep(.2)
            before = decoy_packets()
            try:
                existing.sendall(PAYLOAD)
                if existing.recv(len(PAYLOAD)):
                    raise RuntimeError("An established unmarked stream crossed the attempt gate")
            except OSError:
                pass
            if decoy_packets() != before:
                raise RuntimeError("An established unmarked packet reached the independent decoy")
        plain_probe(False)
        plain_probe(False, namespace=FORWARD_NAMESPACE)
        plain_probe(False, mark=439)
        plain_probe(False, mark=438 | 0x10000)
        candidate = marked_candidate(byedpi, log)
        if any(path.read_text(encoding="ascii").strip() != "1" for path in rpf_paths):
            raise RuntimeError("Marked bootstrap changed strict reverse-path validation")
        # Candidate-owned endpoint bypass rules must not bypass the packet
        # gate for ordinary processes. Simulate their cleanup across failure.
        for family, address in zip((4, 6), PEERS):
            prefix = str(ipaddress.ip_network(address, strict=True))
            run(["ip", f"-{family}", "rule", "add", "pref", "10000", "to", prefix, "lookup", "main"])
        plain_probe(False)
        # An actual child-process loss, followed by candidate-only cleanup.
        candidate.kill()
        if candidate.wait(timeout=3) != -signal.SIGKILL:
            raise RuntimeError("Expected the first marked candidate to exit by SIGKILL")
        candidate = None
        for family, address in zip((4, 6), PEERS):
            prefix = str(ipaddress.ip_network(address, strict=True))
            run(["ip", f"-{family}", "rule", "del", "pref", "10000", "to", prefix, "lookup", "main"])
            # Verify protection also during a partially cleaned candidate.
            plain_probe(False)
        plain_probe(False, namespace=FORWARD_NAMESPACE)
        for path in rpf_paths:
            path.write_text("2\n", encoding="ascii")
        # Exercise cold IPv6 neighbor discovery under the new independent gate.
        run(["ip", "-6", "neigh", "flush", "dev", "ozbph1"])
        candidate = marked_candidate(byedpi, log)
        if any(path.read_text(encoding="ascii").strip() != "2" for path in rpf_paths):
            raise RuntimeError("Marked bootstrap changed loose reverse-path validation")
        plain_probe(False)
        stop_process(candidate)
        candidate = None
        remove_packet_gate(owner, gate)
        gate = None
        plain_probe(True)
        plain_probe(True, namespace=FORWARD_NAMESPACE)
        if [path.read_text(encoding="ascii") for path in src_marks] != original_src_marks:
            raise RuntimeError("Attempt gate modified source-mark reverse validation")
        print("OZERO_ATTEMPT_PACKET_GATE_MARKED_BOOTSTRAP_AND_ROUTED_FORWARDING_OK", flush=True)
        with visible_scope_hierarchy(staging):
            run_owned_scope_gate(byedpi, log)
    except BaseException:
        log.seek(0)
        print(log.read().decode(errors="replace")[-4000:], file=sys.stderr)
        raise
    finally:
        # Each owned resource is retired even when gate deletion or an
        # individual cleanup fails. Never delete a changed foreign table.
        with ExitStack() as cleanup:
            cleanup.callback(log.close)
            if peer is not None:
                cleanup.callback(stop_process, peer)
            for path, value in zip(rpf_paths, original_rpf):
                cleanup.callback(path.write_text, value, encoding="ascii")
            if gate is not None:
                cleanup.callback(remove_packet_gate, owner, gate)
            if candidate is not None:
                cleanup.callback(stop_process, candidate)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--byedpi", required=True)
    parser.add_argument("--singbox", required=True)
    parser.add_argument("--inside", action="store_true")
    parser.add_argument("--mount-stage", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--scope-hierarchy", help=argparse.SUPPRESS)
    args = parser.parse_args()
    byedpi, singbox = (str(Path(path).resolve()) for path in (args.byedpi, args.singbox))
    if args.mount_stage:
        if args.inside or args.scope_hierarchy is not None:
            raise RuntimeError("Invalid disposable mount-stage invocation")
        run_mount_stage(byedpi, singbox)
        return
    if args.inside:
        require_isolated_client()
        if args.scope_hierarchy is None:
            raise RuntimeError("Missing inherited cgroup hierarchy for the scoped proof")
        create_peer()
        run_policy(byedpi, singbox)
        run_attempt_packet_gate(byedpi, args.scope_hierarchy)
        return
    namespaces = (NAMESPACE, PEER_NAMESPACE, FORWARD_NAMESPACE)
    if os.geteuid() != 0 or any(namespace_exists(name) for name in namespaces):
        raise SystemExit("Marked policy smoke requires fresh, isolated root CI namespaces")
    created = []
    try:
        for name in namespaces:
            run(["ip", "netns", "add", name])
            created.append(name)
        command = ["unshare", "--mount", "--propagation", "private", sys.executable, __file__, "--mount-stage",
                   "--byedpi", byedpi, "--singbox", singbox]
        process = subprocess.Popen(command, start_new_session=True)
        pidfd = None
        try:
            pidfd = os.pidfd_open(process.pid)
            # Observe the exact session leader WITHOUT reaping it, so a
            # failure cannot leave children behind or race reuse of its PID.
            if not select.select([pidfd], [], [], 180)[0]:
                raise subprocess.TimeoutExpired(command, 180)
            result = os.waitid(os.P_PID, process.pid, os.WEXITED | os.WNOWAIT)
            if result.si_code != os.CLD_EXITED or result.si_status != 0:
                raise RuntimeError(f"Disposable policy smoke failed: {result.si_code}/{result.si_status}")
            process.wait()
        except BaseException:
            try:
                os.killpg(process.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
            time.sleep(.5)
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            process.wait(timeout=3)
            raise
        finally:
            if pidfd is not None:
                os.close(pidfd)
    finally:
        for name in reversed(created):
            run(["ip", "netns", "del", name])


if __name__ == "__main__":
    main()
