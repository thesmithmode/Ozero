#!/usr/bin/python3
"""Private namespace fixtures for the installed handover smoke. Never a real Karing client."""
import json
from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import pwd
import runpy
import select
import signal
import socket
import socketserver
import subprocess
import sys
import threading
import time

policy = runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_policy.py")))
read_destination = policy["read_destination"]
read_exact = policy["read_exact"]
ROOT = Path("/run/ozero-handover")
IP = "/usr/sbin/ip"
TABLE = "3022"
PREF = "8000"
DEVICE = "foreign0"
RESTORED_NAME = b"\x07restore\x05ozero\x04test\x00"
INVALID_DNS_STATE = object()


def restored_dns_answer(query):
    # Answer only the controlled post-disconnect A question.
    question = RESTORED_NAME + b"\x00\x01\x00\x01"
    if len(query) < 12 + len(question) or query[4:6] != b"\x00\x01" or query[12:12 + len(question)] != question:
        return None
    return (query[:2] + bytes.fromhex("81800001000100000000") + question
            + bytes.fromhex("c00c00010001000000000004") + socket.inet_aton("192.0.2.2"))


def dns_state(path):
    try:
        with path.open() as stream:
            state = os.fstat(stream.fileno())
            configured = json.load(stream)
    except FileNotFoundError:
        return None
    except (OSError, ValueError):
        return INVALID_DNS_STATE
    if configured != [policy["TUN"], policy["DNS"]]:
        return INVALID_DNS_STATE
    return state.st_dev, state.st_ino, state.st_mtime_ns


def forward_dns(data):
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as upstream:
        upstream.settimeout(4)
        upstream.connect((policy["DNS"], 53))
        upstream.send(data)
        return upstream.recv(4096)


def answer_dns_query(data, state_path, forward=forward_dns):
    before = dns_state(state_path)
    if before is INVALID_DNS_STATE:
        return None
    if before is None:
        answer = restored_dns_answer(data)
    elif data[12:].startswith(b"\x05ozero\x04test\0"):
        try:
            answer = forward(data)
        except OSError:
            return None
        if answer[:2] != data[:2]:
            return None
    else:
        return None
    # A reply from the previous tunnel must not escape after a DNS rollback.
    return answer if dns_state(state_path) == before else None


def answer_restored_query(data, state_path):
    # Post-rollback lookups must not wait behind requests to the old tunnel.
    if dns_state(state_path) is not None:
        return None
    answer = restored_dns_answer(data)
    return answer if dns_state(state_path) is None else None


def resolver(uid):
    state = Path("/run/ozero-policy-lab/simulated-dns-state.json")
    slots = threading.BoundedSemaphore(8)
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as listener, ThreadPoolExecutor(max_workers=8) as pool:
        listener.bind(("127.0.0.53", 53))
        os.setgroups([])
        os.setgid(pwd.getpwuid(uid).pw_gid)
        os.setuid(uid)
        print("ready", flush=True)

        def reply(data, source):
            try:
                answer = answer_dns_query(data, state)
                if answer is not None:
                    listener.sendto(answer, source)
            except OSError:
                pass
            finally:
                slots.release()

        while True:
            data, source = listener.recvfrom(4096)
            if dns_state(state) is None:
                answer = answer_restored_query(data, state)
                if answer is not None:
                    try:
                        listener.sendto(answer, source)
                    except OSError:
                        pass
                continue
            # Bound in-flight requests so an unavailable old tunnel cannot block
            # a new system lookup after DNS has been restored.
            if slots.acquire(blocking=False):
                pool.submit(reply, data, source)


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def ip(*args, check=True):
    return subprocess.run([IP, *args], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                          text=True, timeout=5, check=check)


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


class Server6(Server):
    address_family = socket.AF_INET6


class Http(socketserver.StreamRequestHandler):
    def handle(self):
        self.connection.settimeout(8)
        if self.rfile.readline(256) != b"GET /ozero-vpn-smoke HTTP/1.1\r\n":
            return
        for _ in range(32):
            if self.rfile.readline(2048) == b"\r\n":
                break
        else:
            return
        source = self.client_address[0]
        if source == "192.0.2.2":
            body = b"ozero"
        elif source == "192.0.2.10":
            body = b"foreign"
        elif source == "192.0.2.1" and self.server.server_address[0] == "203.0.113.8":
            body = b"split"
        elif source == "192.0.2.1" and self.server.server_address[0] == "203.0.113.7":
            body = b"uplink"
        elif source == "2001:db8:1::1" and self.server.server_address[0] == "2001:db8:2::7":
            body = b"ipv6-uplink"
        else:
            body = b"unexpected"
        self.wfile.write(b"HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: %d\r\n\r\n%s"
                         % (len(body), body))


class Socks(socketserver.StreamRequestHandler):
    def handle(self):
        self.connection.settimeout(8)
        version, count = read_exact(self.rfile, 2)
        require(version == 5 and 0 in read_exact(self.rfile, count), "Invalid SOCKS greeting")
        self.connection.sendall(b"\x05\x00")
        destination = read_destination(self.rfile)
        require(destination == "203.0.113.7", "Unexpected SOCKS destination")
        with socket.socket() as upstream:
            upstream.settimeout(8)
            upstream.bind(("192.0.2.2", 0))
            upstream.connect((destination, 18080))
            self.connection.sendall(bytes.fromhex("05000001c00002020439"))
            while True:
                ready, _, _ = select.select([self.connection, upstream], [], [], 8)
                if not ready:
                    return
                for source in ready:
                    data = source.recv(16384)
                    if not data:
                        return
                    (upstream if source is self.connection else self.connection).sendall(data)


def peer(uid):
    with Server(("192.0.2.2", 1081), Socks) as socks, \
         Server(("203.0.113.7", 18080), Http) as http, \
         Server(("203.0.113.8", 18080), Http) as split, \
         Server6(("2001:db8:2::7", 18080), Http) as ipv6:
        os.setgroups([])
        os.setgid(pwd.getpwuid(uid).pw_gid)
        os.setuid(uid)
        for server in (socks, http, split, ipv6):
            threading.Thread(target=server.serve_forever, daemon=True).start()
        print("ready", flush=True)
        signal.pause()


class Competitor:
    def __init__(self, executable, underlay="standard"):
        require(underlay in ("standard", "policy", "fptn", "bridge"), "Unsupported fixture underlay")
        self.subnet = "192.0.2.128/30" if underlay in ("fptn", "bridge") else "192.0.2.0/30"
        self.needs_peer_route = underlay in ("policy", "bridge")
        self.peer_gateway = "192.0.2.130" if underlay == "bridge" else "192.0.2.2"
        self.peer_route = False
        source = {"fptn": "192.0.2.129", "bridge": "192.0.2.129", "policy": "192.0.2.1", "standard": "192.0.2.10"}[underlay]
        self.executable = executable
        self.process = None
        self.rule = False
        self.table = False
        self.config = ROOT / "runtime/config.json"
        self.config.write_text(json.dumps({
            "log": {"disabled": True},
            "inbounds": [{"type": "tun", "tag": "fixture-tun", "interface_name": DEVICE,
                          "address": ["172.31.240.1/30"], "auto_route": False, "stack": "system"}],
            "outbounds": [{"type": "direct", "tag": "direct", "bind_interface": "lab0",
                           "inet4_bind_address": source}],
            "route": {"final": "direct", "default_interface": "lab0"},
        }))

    def connect(self):
        require(self.process is None, "Fixture is already running")
        self.process = subprocess.Popen([self.executable, "run", "-c", str(self.config)],
                                        stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                        stderr=subprocess.DEVNULL)
        try:
            deadline = time.monotonic() + 10
            while True:
                link = ip("-j", "link", "show", "dev", DEVICE, check=False)
                if link.returncode == 0 and "UP" in json.loads(link.stdout)[0]["flags"]:
                    break
                require(self.process.poll() is None and time.monotonic() < deadline, "Fixture TUN did not start")
                time.sleep(0.05)
            if self.needs_peer_route:
                ip("-4", "route", "add", "203.0.113.27/32", "via", self.peer_gateway, "dev", "lab0")
                self.peer_route = True
            ip("-4", "route", "add", self.subnet, "dev", "lab0", "table", TABLE)
            self.table = True
            ip("-4", "route", "add", "default", "dev", DEVICE, "table", TABLE)
            ip("-4", "rule", "add", "priority", PREF, "lookup", TABLE)
            self.rule = True
        except BaseException:
            self.disconnect()
            raise

    def disconnect(self):
        try:
            if self.rule:
                ip("-4", "rule", "del", "priority", PREF, "lookup", TABLE)
                self.rule = False
            if self.table:
                ip("-4", "route", "flush", "table", TABLE)
                self.table = False
        finally:
            try:
                if self.peer_route:
                    ip("-4", "route", "del", "203.0.113.27/32", "via", self.peer_gateway, "dev", "lab0")
                    self.peer_route = False
            finally:
                if self.process is not None:
                    if self.process.poll() is None:
                        self.process.terminate()
                    self.process.wait(timeout=10)
                    self.process = None
                    require(ip("link", "show", "dev", DEVICE, check=False).returncode != 0,
                            "Fixture left a TUN device")


def supervisor(executable, underlay="standard"):
    competitor = Competitor(executable, underlay)
    path = ROOT / "control.sock"
    def terminate(_signal, _frame):
        raise SystemExit(0)
    signal.signal(signal.SIGTERM, terminate)
    try:
        with socket.socket(socket.AF_UNIX) as listener:
            listener.bind(str(path))
            path.chmod(0o666)
            listener.listen(4)
            print("ready", flush=True)
            while True:
                client, _ = listener.accept()
                with client:
                    client.settimeout(5)
                    try:
                        with client.makefile("rb") as request:
                            command = request.readline(32)
                        if command == b"connect\n":
                            competitor.connect()
                        elif command == b"disconnect\n":
                            competitor.disconnect()
                        elif command == b"idle\n":
                            require(competitor.process is None and not competitor.rule and not competitor.table
                                    and not competitor.peer_route,
                                    "Fixture is still active")
                        else:
                            raise RuntimeError("Unknown fixture command")
                        client.sendall(b"ok\n")
                    except (OSError, RuntimeError, subprocess.SubprocessError):
                        client.sendall(b"failed\n")
    finally:
        competitor.disconnect()


if __name__ == "__main__":
    if sys.argv[1] == "peer":
        peer(int(sys.argv[2]))
    elif sys.argv[1] == "supervisor":
        supervisor(sys.argv[2], sys.argv[3] if len(sys.argv) > 3 else "standard")
    elif sys.argv[1] == "resolver":
        resolver(int(sys.argv[2]))
    else:
        sys.exit(1)
