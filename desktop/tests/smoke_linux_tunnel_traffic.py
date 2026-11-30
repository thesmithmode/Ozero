#!/usr/bin/env python3
"""Exercise the packaged HEV TUN against an in-process SOCKS upstream."""

import argparse
import ctypes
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


def wait_for_interface(process, executable, process_log):
    deadline = time.monotonic() + 8
    while time.monotonic() < deadline:
        if process.poll() is not None:
            process_log.flush()
            process_log.seek(max(0, process_log.tell() - 8192))
            output = process_log.read().decode("utf-8", errors="replace").strip()
            details = f" HEV output: {output}" if output else " HEV produced no diagnostic output."
            raise RuntimeError(
                f"HEV exited with code {process.returncode} before creating its TUN interface.{details}"
            )
        if os.name == "nt":
            result = run(
                [
                    "powershell",
                    "-NoProfile",
                    "-NonInteractive",
                    "-Command",
                    f"if (-not (Get-NetAdapter -Name '{INTERFACE}' -ErrorAction SilentlyContinue)) {{ exit 1 }}",
                ],
                check=False,
            )
            if result.returncode == 0:
                return
            time.sleep(0.2)
            continue
        result = run([executable, "-o", "link", "show", "dev", INTERFACE], check=False)
        if result.returncode == 0:
            return
        time.sleep(0.1)
    raise RuntimeError("HEV did not create its tunnel interface")


def add_test_route(ip):
    if os.name == "nt":
        return run(
            [
                "powershell",
                "-NoProfile",
                "-NonInteractive",
                "-Command",
                f"New-NetRoute -DestinationPrefix '{DESTINATION}/32' -InterfaceAlias '{INTERFACE}' "
                "-NextHop '0.0.0.0' -PolicyStore ActiveStore | Out-Null",
            ]
        )
    return run([ip, "route", "replace", f"{DESTINATION}/32", "dev", INTERFACE])


def remove_test_route(ip):
    if os.name == "nt":
        return run(
            [
                "powershell",
                "-NoProfile",
                "-NonInteractive",
                "-Command",
                f"Get-NetRoute -DestinationPrefix '{DESTINATION}/32' -InterfaceAlias '{INTERFACE}' "
                "-ErrorAction SilentlyContinue | Remove-NetRoute -Confirm:$false -ErrorAction SilentlyContinue",
            ],
            check=False,
        )
    return run([ip, "route", "del", f"{DESTINATION}/32", "dev", INTERFACE], check=False)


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
    if os.name == "nt":
        if not ctypes.windll.shell32.IsUserAnAdmin():
            raise SystemExit("Run the Windows Wintun smoke test with administrator rights")
    elif os.geteuid() != 0:
        raise SystemExit("Run the Linux TUN smoke test as root")

    http_server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), ResponseHandler)
    threading.Thread(target=http_server.serve_forever, daemon=True).start()
    socks = UpstreamServer(("127.0.0.1", 0), http_server.server_address)
    threading.Thread(target=socks.serve_forever, daemon=True).start()
    process = None
    process_log = tempfile.TemporaryFile(mode="w+b")
    route_installed = False
    try:
        with tempfile.TemporaryDirectory(prefix="ozero-hev-smoke-") as directory:
            config_path = os.path.join(directory, "hev.yaml")
            config_lines = [
                    "tunnel:",
                    "  mtu: 1500",
                    "  ipv4: '198.18.0.1'",
            ]
            if os.name == "nt":
                config_lines.extend(
                    [
                        "  wintun:",
                        f"    interface_name: '{INTERFACE}'",
                        "    ring_capacity: 4194304",
                    ]
                )
            else:
                config_lines.extend([f"  name: '{INTERFACE}'", "  icmp: 'off'"])
            config_lines.extend(
                [
                    "socks5:",
                    "  address: '127.0.0.1'",
                    f"  port: {socks.server_address[1]}",
                    "  udp: 'tcp'",
                ]
            )
            if os.name != "nt":
                config_lines.append("  mark: 438")
            config_lines.extend(["misc:"])
            if os.name == "nt":
                config_lines.append("  task-stack-size: 81920")
                config_lines.append("  log-file: stdout")
                config_lines.append("  log-level: debug")
            else:
                config_lines.append("  log-file: null")
                config_lines.append("  log-level: error")
            config_lines.append("")
            config = "\n".join(config_lines)
            with open(config_path, "w", encoding="utf-8") as output:
                output.write(config)
            if os.name == "nt":
                command = [os.path.abspath(args.hev), os.path.abspath(config_path)]
            else:
                command = [args.hev, config_path]
            process = subprocess.Popen(
                command,
                stdin=subprocess.DEVNULL,
                stdout=process_log,
                stderr=subprocess.STDOUT,
                cwd=os.path.dirname(os.path.abspath(args.hev)) if os.name == "nt" else None,
            )
            wait_for_interface(process, args.ip, process_log)
            if os.name != "nt":
                run([args.ip, "link", "set", "dev", INTERFACE, "up"])
            add_test_route(args.ip)
            route_installed = True
            request_through_tun(http_server.server_address[1])
    finally:
        if route_installed:
            remove_test_route(args.ip)
        if process is not None:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
        if os.name != "nt":
            run([args.ip, "link", "del", "dev", INTERFACE], check=False)
        socks.shutdown()
        socks.server_close()
        http_server.shutdown()
        http_server.server_close()
        process_log.close()
    print("Real HEV TUN traffic reached the local SOCKS upstream and HTTP endpoint.")


if __name__ == "__main__":
    main()
