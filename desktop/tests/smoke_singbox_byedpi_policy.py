#!/usr/bin/env python3
"""Exercise the marked numeric-only ByeDPI SOCKS egress behind the actual sing-box classifier.

All traffic and route changes are confined to disposable network namespaces. The installed
helper smoke separately verifies that policy TUN admission requires its exact process lease.
"""

import argparse
import ipaddress
import json
import os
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

from smoke_byedpi_traffic import read_exact, reserve_loopback_port, stop_process
from smoke_singbox_bridge_fakeip import namespace_exists, run

NAMESPACE = "ozero-marked-bydpi-test"
PEER_NAMESPACE = "ozero-marked-bydpi-peer"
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

def serve(address):
    family = socket.AF_INET6 if ':' in address else socket.AF_INET
    tcp = socket.socket(family, socket.SOCK_STREAM)
    udp = socket.socket(family, socket.SOCK_DGRAM)
    tcp.bind((address, int(sys.argv[1])))
    udp.bind((address, int(sys.argv[1])))
    tcp.listen(8)
    def stream():
        while True:
            conn, _ = tcp.accept()
            with conn:
                while data := conn.recv(4096):
                    conn.sendall(data)
    def datagrams():
        while True:
            data, client = udp.recvfrom(65535)
            udp.sendto(data, client)
    threading.Thread(target=stream, daemon=True).start()
    threading.Thread(target=datagrams, daemon=True).start()

for address in sys.argv[2:]: serve(address)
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
        connection.sendall(b"\x05\x01\x00" + domain_header(name, PORT))
        bind_address(connection)
        connection.sendall(PAYLOAD)
        if read_exact(connection, len(PAYLOAD)) != PAYLOAD:
            raise RuntimeError(f"Unexpected TCP response for {name}")


def verify_udp(port, name):
    with open_socks(port) as connection, socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
        udp.bind(("127.0.0.1", 0))
        udp.settimeout(4)
        connection.sendall(b"\x05\x03\x00\x01\x7f\x00\x00\x01" + struct.pack("!H", udp.getsockname()[1]))
        host, relay = bind_address(connection)
        if host not in {"0.0.0.0", "127.0.0.1"}:
            raise RuntimeError("Policy SOCKS relay unexpectedly left loopback")
        udp.connect(("127.0.0.1", relay))
        udp.sendall(b"\x00\x00\x00" + domain_header(name, PORT) + PAYLOAD)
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--byedpi", required=True)
    parser.add_argument("--singbox", required=True)
    parser.add_argument("--inside", action="store_true")
    args = parser.parse_args()
    byedpi, singbox = (str(Path(path).resolve()) for path in (args.byedpi, args.singbox))
    if args.inside:
        create_peer()
        run_policy(byedpi, singbox)
        return
    if os.geteuid() != 0 or any(namespace_exists(name) for name in (NAMESPACE, PEER_NAMESPACE)):
        raise SystemExit("Marked policy smoke requires two fresh, isolated root CI namespaces")
    created = []
    try:
        for name in (NAMESPACE, PEER_NAMESPACE):
            run(["ip", "netns", "add", name])
            created.append(name)
        command = ["ip", "netns", "exec", NAMESPACE, sys.executable, __file__, "--inside",
                   "--byedpi", byedpi, "--singbox", singbox]
        process = subprocess.Popen(command, start_new_session=True)
        try:
            if process.wait(timeout=180) != 0:
                raise subprocess.CalledProcessError(process.returncode, command)
        except BaseException:
            if process.poll() is None:
                os.killpg(process.pid, signal.SIGTERM)
                try:
                    process.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    os.killpg(process.pid, signal.SIGKILL)
                    process.wait(timeout=3)
            raise
    finally:
        for name in reversed(created):
            run(["ip", "netns", "del", name])


if __name__ == "__main__":
    main()
