#!/usr/bin/python3
"""Private namespace fixtures for the installed handover smoke. Never a real Karing client."""
import json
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


def restored_dns_answer(query):
    # Answer only the controlled post-disconnect A question.
    question = RESTORED_NAME + b"\x00\x01\x00\x01"
    if len(query) < 12 + len(question) or query[4:6] != b"\x00\x01" or query[12:12 + len(question)] != question:
        return None
    return (query[:2] + bytes.fromhex("81800001000100000000") + question
            + bytes.fromhex("c00c00010001000000000004") + socket.inet_aton("192.0.2.2"))


def resolver(uid):
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as listener:
        listener.bind(("127.0.0.53", 53))
        os.setgroups([])
        os.setgid(pwd.getpwuid(uid).pw_gid)
        os.setuid(uid)
        print("ready", flush=True)
        while True:
            data, source = listener.recvfrom(4096)
            state = Path("/run/ozero-policy-lab/simulated-dns-state.json")
            if not state.exists():
                answer = restored_dns_answer(data)
                if answer is not None:
                    listener.sendto(answer, source)
                continue
            # The shim can replace or remove its state while a query is in flight.
            # Drop that query and let the resolver retry instead of terminating.
            try:
                configured = json.loads(state.read_text())
            except (OSError, ValueError):
                continue
            if configured != [policy["TUN"], policy["DNS"]]:
                continue
            if not data[12:].startswith(b"\x05ozero\x04test\0"):
                continue
            try:
                with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as upstream:
                    upstream.settimeout(4)
                    upstream.connect((policy["DNS"], 53))
                    upstream.send(data)
                    answer = upstream.recv(4096)
                    if answer[:2] == data[:2]:
                        listener.sendto(answer, source)
            except OSError:
                continue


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
    def __init__(self, executable):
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
                           "inet4_bind_address": "192.0.2.10"}],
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
            ip("-4", "route", "add", "192.0.2.0/30", "dev", "lab0", "table", TABLE)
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
            if self.process is not None:
                if self.process.poll() is None:
                    self.process.terminate()
                self.process.wait(timeout=10)
                self.process = None
                require(ip("link", "show", "dev", DEVICE, check=False).returncode != 0,
                        "Fixture left a TUN device")


def supervisor(executable):
    competitor = Competitor(executable)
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
                            require(competitor.process is None and not competitor.rule and not competitor.table,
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
        supervisor(sys.argv[2])
    elif sys.argv[1] == "resolver":
        resolver(int(sys.argv[2]))
    else:
        sys.exit(1)
