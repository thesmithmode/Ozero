"""Exercise the installed sing-box DNS transport using a local TLS peer. No TUN, external network, or root."""
import argparse
import base64
import contextlib
import json
import os
from pathlib import Path
import runpy
import socket
import ssl
import struct
import subprocess
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, HTTPServer
from unittest.mock import patch
from urllib.parse import parse_qs, urlsplit


TEST_NAME = "doh.ozero.test"
ANSWER = socket.inet_aton("192.0.2.42")
WIRE_QUERY = struct.pack("!6H", 3479, 0x0100, 1, 0, 0, 0) + b"\x05ozero\x04test\0\0\1\0\1"


class DnsPeer(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_GET(self):
        encoded = parse_qs(urlsplit(self.path).query)["dns"][0]
        self.respond(base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4)))

    def do_POST(self):
        self.respond(self.rfile.read(int(self.headers["Content-Length"])))

    def respond(self, data):
        if urlsplit(self.path).path != "/dns-query" or len(data) < 12:
            self.send_error(400)
            return
        qend = data.index(0, 12) + 5
        wire = data[:2] + struct.pack("!5H", 0x8180, 1, 1, 0, 0) + data[12:qend]
        wire += b"\xc0\x0c\x00\x01\x00\x01\x00\x00\x00\x3c\x00\x04" + ANSWER
        self.send_response(200)
        self.send_header("Content-Type", "application/dns-message")
        self.send_header("Content-Length", str(len(wire)))
        self.end_headers()
        self.wfile.write(wire)
        self.server.served.set()


def exercise(binary, helper):
    prepare = runpy.run_path(str(helper))["materialize_singbox_rule_sets"]
    original = {"type": "udp", "tag": "ozero-direct-dns", "server": "77.88.8.8", "server_port": 53}
    servers = [{"type": "local", "tag": "bootstrap"}, {"type": "local", "tag": "engine"}, original]
    with patch.dict(prepare.__globals__, warp_dns_backend=lambda: "nftables"):
        prepared, fds = prepare(json.dumps({"dns": {"servers": servers}}), os.getuid())
    marked = json.loads(prepared)["dns"]["servers"][2]
    assert not fds and marked == {**original, "routing_mark": 438}
    # Exercise an explicitly configured DoH server independently of the Direct UDP resolver.
    transport = {"type": "https", "tag": "explicit-doh", "server": "127.0.0.1", "server_port": 443,
                 "path": "/dns-query", "tls": {"enabled": True, "server_name": TEST_NAME}}
    with tempfile.TemporaryDirectory(prefix="ozero-doh-") as root, contextlib.ExitStack() as stack:
        work = Path(root)
        cert, key = work / "qa.pem", work / "qa.key"
        # Ephemeral trust for this disposable child process only; never issue a certificate for a provider.
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                        "-subj", f"/CN={TEST_NAME}", "-addext", f"subjectAltName=DNS:{TEST_NAME}",
                        "-keyout", str(key), "-out", str(cert)], check=True, stdout=subprocess.DEVNULL,
                       stderr=subprocess.DEVNULL, timeout=15)
        peer = stack.enter_context(HTTPServer(("127.0.0.1", 0), DnsPeer))
        peer.served = threading.Event()
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(cert, key)
        seen_sni = []
        tls.set_servername_callback(lambda _sock, name, _ctx: seen_sni.append(name))
        peer.socket = tls.wrap_socket(peer.socket, server_side=True)
        threading.Thread(target=peer.serve_forever, daemon=True).start()
        stack.callback(peer.shutdown)
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as reserve:
            reserve.bind(("127.0.0.1", 0))
            port = reserve.getsockname()[1]
        cfg = {"dns": {"servers": [transport], "final": transport["tag"]},
               "inbounds": [{"type": "direct", "tag": "qa", "listen": "127.0.0.1", "listen_port": port,
                             "network": "udp"}],
               "outbounds": [{"type": "direct", "tag": "direct"}],
               "route": {"rules": [{"inbound": ["qa"], "action": "hijack-dns"}], "final": "direct"}}
        p = work / "qa.json"
        p.write_text(json.dumps(cfg))
        subprocess.run([str(binary), "check", "-c", str(p)], check=True, timeout=10)
        # Use the ephemeral loopback TLS peer while retaining certificate and hostname verification.
        transport.update(server="127.0.0.1", server_port=peer.server_port)
        transport["tls"]["server_name"] = TEST_NAME
        p.write_text(json.dumps(cfg))
        with (work / "runtime.log").open("w+") as log:
            with subprocess.Popen([str(binary), "run", "-c", str(p)], stdout=log, stderr=log,
                                  env={**os.environ, "SSL_CERT_FILE": str(cert)}) as process:
                try:
                    deadline = time.monotonic() + 9
                    while time.monotonic() < deadline and process.poll() is None:
                        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as client:
                            client.settimeout(0.45)
                            client.sendto(WIRE_QUERY, ("127.0.0.1", port))
                            try:
                                data = client.recv(4096)
                            except TimeoutError:
                                continue
                        if data[:2] == WIRE_QUERY[:2] and data.endswith(ANSWER) and peer.served.wait(1):
                            assert TEST_NAME in seen_sni
                            print("OZERO_PACKAGED_EXPLICIT_DOH_ROUNDTRIP_OK")
                            return
                    log.flush()
                    log.seek(0)
                    raise RuntimeError("Local DoH round trip failed: " + log.read()[-2000:])
                finally:
                    process.terminate()
                    try:
                        process.wait(3)
                    except subprocess.TimeoutExpired:
                        process.kill()


if __name__ == "__main__":
    args = argparse.ArgumentParser()
    args.add_argument("--binary", type=Path, required=True)
    args.add_argument("--helper", type=Path, required=True)
    options = args.parse_args()
    exercise(options.binary, options.helper)
