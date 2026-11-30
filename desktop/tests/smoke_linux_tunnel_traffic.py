#!/usr/bin/env python3
"""Exercise the packaged HEV TUN against an in-process SOCKS upstream."""

import argparse
import http.server
import os
import select
import socket
import socketserver
import subprocess
import tempfile
import threading
import time


DESTINATION = "203.0.113.7"
INTERFACE = "ozero-smoke"
BODY = b"ozero-hev-tun-traffic-ok"


def read_exact(stream, size):
    data = bytearray()
    while len(data) < size:
        chunk = stream.recv(size - len(data))
        if not chunk:
            raise OSError("SOCKS client closed during handshake")
        data.extend(chunk)
    return bytes(data)


class ResponseHandler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200)
        self.send_header("Content-Length", str(len(BODY)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(BODY)

    def log_message(self, *_args):
        pass


class UpstreamServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, address, target):
        self.target = target
        super().__init__(address, SocksHandler)


class SocksHandler(socketserver.BaseRequestHandler):
    def handle(self):
        client = self.request
        client.settimeout(10)
        version, methods = read_exact(client, 2)
        if version != 5:
            return
        read_exact(client, methods)
        client.sendall(b"\x05\x00")
        version, command, reserved, address_type = read_exact(client, 4)
        if version != 5 or command != 1 or reserved != 0:
            return
        if address_type == 1:
            read_exact(client, 4)
        elif address_type == 3:
            read_exact(client, read_exact(client, 1)[0])
        elif address_type == 4:
            read_exact(client, 16)
        else:
            return
        read_exact(client, 2)
        upstream = socket.create_connection(self.server.target, timeout=5)
        client.sendall(b"\x05\x00\x00\x01\x7f\x00\x00\x01\x00\x00")
        sockets = [client, upstream]
        try:
            while sockets:
                readable, _, _ = select.select(sockets, [], [], 10)
                if not readable:
                    return
                for source in readable:
                    payload = source.recv(65536)
                    if not payload:
                        return
                    destination = upstream if source is client else client
                    destination.sendall(payload)
        finally:
            upstream.close()


def run(command, *, check=True):
    return subprocess.run(command, check=check, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)


def wait_for_interface(process, executable):
    deadline = time.monotonic() + 8
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError("HEV exited before creating its TUN interface")
        result = run([executable, "-o", "link", "show", "dev", INTERFACE], check=False)
        if result.returncode == 0:
            return
        time.sleep(0.1)
    raise RuntimeError("HEV did not create its TUN interface")


def request_through_tun(port):
    with socket.create_connection((DESTINATION, port), timeout=8) as connection:
        connection.settimeout(8)
        connection.sendall(b"GET /traffic-check HTTP/1.1\r\nHost: ozero.test\r\nConnection: close\r\n\r\n")
        response = bytearray()
        while True:
            chunk = connection.recv(4096)
            if not chunk:
                break
            response.extend(chunk)
    if not response.endswith(BODY):
        raise RuntimeError("HTTP response did not traverse HEV and the SOCKS upstream")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--hev", required=True)
    parser.add_argument("--ip", default="ip")
    args = parser.parse_args()
    if os.geteuid() != 0:
        raise SystemExit("Run the Linux TUN smoke test as root")

    http = http.server.ThreadingHTTPServer(("127.0.0.1", 0), ResponseHandler)
    threading.Thread(target=http.serve_forever, daemon=True).start()
    socks = UpstreamServer(("127.0.0.1", 0), http.server_address)
    threading.Thread(target=socks.serve_forever, daemon=True).start()
    process = None
    route_installed = False
    try:
        with tempfile.TemporaryDirectory(prefix="ozero-hev-smoke-") as directory:
            config_path = os.path.join(directory, "hev.yaml")
            config = "\n".join(
                [
                    "tunnel:",
                    f"  name: '{INTERFACE}'",
                    "  mtu: 1500",
                    "  ipv4: '198.18.0.1'",
                    "  icmp: 'off'",
                    "socks5:",
                    "  address: '127.0.0.1'",
                    f"  port: {socks.server_address[1]}",
                    "  udp: 'tcp'",
                    "  mark: 438",
                    "misc:",
                    "  log-file: null",
                    "  log-level: error",
                    "",
                ]
            )
            with open(config_path, "w", encoding="utf-8") as output:
                output.write(config)
            process = subprocess.Popen(
                [args.hev, config_path],
                stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.PIPE,
                text=True,
            )
            wait_for_interface(process, args.ip)
            run([args.ip, "link", "set", "dev", INTERFACE, "up"])
            run([args.ip, "route", "replace", f"{DESTINATION}/32", "dev", INTERFACE])
            route_installed = True
            request_through_tun(http.server_address[1])
    finally:
        if route_installed:
            run([args.ip, "route", "del", f"{DESTINATION}/32", "dev", INTERFACE], check=False)
        if process is not None:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
        run([args.ip, "link", "del", "dev", INTERFACE], check=False)
        socks.shutdown()
        socks.server_close()
        http.shutdown()
        http.server_close()
    print("Real HEV TUN traffic reached the local SOCKS upstream and HTTP endpoint.")


if __name__ == "__main__":
    main()
