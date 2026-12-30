import argparse
import http.server
import json
import os
import socket
import struct
import subprocess
import tempfile
import threading
import time


BODY = b"ozero-byedpi-native-traffic-ok"
SOCKS_READY_TIMEOUT_SECONDS = 10
SOCKET_TIMEOUT_SECONDS = 5


class ResponseHandler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200)
        self.send_header("Content-Length", str(len(BODY)))
        self.end_headers()
        self.wfile.write(BODY)

    def log_message(self, *_):
        return


def read_exact(connection, size):
    data = bytearray()
    while len(data) < size:
        block = connection.recv(size - len(data))
        if not block:
            raise RuntimeError("ByeDPI closed its SOCKS connection during negotiation")
        data.extend(block)
    return bytes(data)


def reserve_loopback_port():
    with socket.socket() as reservation:
        reservation.bind(("127.0.0.1", 0))
        return reservation.getsockname()[1]


def request_through_socks(port, destination_port):
    with socket.create_connection(("127.0.0.1", port), timeout=SOCKET_TIMEOUT_SECONDS) as connection:
        connection.settimeout(SOCKET_TIMEOUT_SECONDS)
        connection.sendall(b"\x05\x01\x00")
        if read_exact(connection, 2) != b"\x05\x00":
            raise RuntimeError("The local proxy did not negotiate unauthenticated SOCKS5")
        connection.sendall(b"\x05\x01\x00\x01\x7f\x00\x00\x01" + struct.pack("!H", destination_port))
        response = read_exact(connection, 4)
        if response[0] != 0x05 or response[1] != 0x00:
            raise RuntimeError("SOCKS5 CONNECT did not reach the local HTTP endpoint")
        address_length = {0x01: 4, 0x04: 16}.get(response[3])
        if response[3] == 0x03:
            address_length = read_exact(connection, 1)[0]
        if address_length is None:
            raise RuntimeError("ByeDPI returned an invalid SOCKS5 bind address")
        read_exact(connection, address_length + 2)
        connection.sendall(b"GET /traffic-check HTTP/1.1\r\nHost: ozero.test\r\nConnection: close\r\n\r\n")
        payload = bytearray()
        while True:
            chunk = connection.recv(4096)
            if not chunk:
                break
            payload.extend(chunk)
    if not payload.endswith(BODY):
        raise RuntimeError("HTTP response did not traverse the local proxy chain")


def await_traffic(process, proxy_port, destination_port, engine_name):
    deadline = time.monotonic() + SOCKS_READY_TIMEOUT_SECONDS
    last_error = None
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(f"The staged {engine_name} runtime exited before SOCKS readiness")
        try:
            request_through_socks(proxy_port, destination_port)
            return
        except (ConnectionError, OSError, RuntimeError) as failure:
            last_error = failure
            time.sleep(0.1)
    raise RuntimeError(f"Native {engine_name} did not transfer HTTP traffic through SOCKS") from last_error


def stop_process(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=3)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=3)


def singbox_chain_config(byedpi_port, singbox_port):
    return {
        "inbounds": [{
            "type": "socks",
            "tag": "socks-in",
            "listen": "127.0.0.1",
            "listen_port": singbox_port,
        }],
        "outbounds": [
            {
                "type": "socks",
                "tag": "proxy",
                "server": "127.0.0.1",
                "server_port": byedpi_port,
            },
            {"type": "direct", "tag": "direct"},
        ],
        "route": {"final": "proxy"},
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--byedpi", required=True)
    parser.add_argument("--singbox", required=True)
    args = parser.parse_args()
    if os.name == "nt" and not os.path.isfile(args.byedpi):
        raise SystemExit("The staged Windows ByeDPI runtime is missing")
    if os.name != "nt" and os.geteuid() != 0:
        raise SystemExit("Run the Linux ByeDPI traffic smoke test as root")

    http_server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), ResponseHandler)
    threading.Thread(target=http_server.serve_forever, daemon=True).start()
    byedpi_port = reserve_loopback_port()
    singbox_port = reserve_loopback_port()
    processes = []
    try:
        byedpi_process = subprocess.Popen(
            [
                args.byedpi,
                "--ip",
                "127.0.0.1",
                "--port",
                str(byedpi_port),
                "-N",
                "-Kt,h",
                "-o1",
                "-e97",
                "-An",
                "-Ku",
                "-a1",
                "-An",
            ],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.STDOUT,
        )
        processes.append(byedpi_process)
        await_traffic(byedpi_process, byedpi_port, http_server.server_address[1], "ByeDPI")

        singbox_config = singbox_chain_config(byedpi_port, singbox_port)
        with tempfile.TemporaryDirectory(prefix="ozero-byedpi-chain-smoke-") as directory:
            config_path = os.path.join(directory, "sing-box.json")
            with open(config_path, "w", encoding="utf-8") as config_file:
                json.dump(singbox_config, config_file)
            singbox_process = subprocess.Popen(
                [args.singbox, "run", "-c", config_path],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.STDOUT,
            )
            processes.append(singbox_process)
            try:
                await_traffic(
                    singbox_process,
                    singbox_port,
                    http_server.server_address[1],
                    "ByeDPI to sing-box chain",
                )
            finally:
                stop_process(singbox_process)
                processes.remove(singbox_process)
    finally:
        for process in reversed(processes):
            stop_process(process)
        http_server.shutdown()
        http_server.server_close()


if __name__ == "__main__":
    main()
