#!/usr/bin/env python3
"""Exercise the installed Opera binary against loopback-only API and TLS peers.

Run in a fresh network namespace with only lo enabled. The upstream API transport
does not verify its TLS certificate. The proxy transport verifies its peer using
the supplied CA and region name. This fixture does not test the real Opera API.
"""

import base64
from contextlib import ExitStack, contextmanager
import hashlib
import http.server
import json
import os
import re
from pathlib import Path
import secrets
import shutil
import socket
import socketserver
import ssl
import subprocess
import tempfile
import threading
import time
import urllib.parse
import urllib.request
import zipfile


RESOURCE = "native/opera/linux-x86_64/opera-proxy"
API_USER = "local-smoke"
API_PASSWORD = "local-fixture-password"
DEVICE_ID = "LOCAL-SMOKE-DEVICE"
DEVICE_PASSWORD = "local-device-password"
REALM = "local-smoke"
NONCE = "local-fixture-nonce"


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def extract_binary(directory):
    matches = []
    for jar in Path("/opt/ozero/lib/app").glob("*.jar"):
        with zipfile.ZipFile(jar) as archive:
            if RESOURCE in archive.namelist():
                matches.append(jar)
    require(len(matches) == 1, "Installed Opera resource is missing or ambiguous")
    binary = directory / "opera-proxy"
    with zipfile.ZipFile(matches[0]) as archive, archive.open(RESOURCE) as source, binary.open("wb") as target:
        shutil.copyfileobj(source, target)
    binary.chmod(0o700)
    return binary


def certificates(directory):
    ca, ca_key = directory / "ca.pem", directory / "ca.key"
    cert, key = directory / "peer.pem", directory / "peer.key"
    request, extensions = directory / "peer.csr", directory / "peer.ext"
    extensions.write_text("subjectAltName=DNS:eu0.sec-tunnel.com,DNS:api2.sec-tunnel.com\n"
                          "basicConstraints=critical,CA:FALSE\n"
                          "keyUsage=critical,digitalSignature,keyEncipherment\n"
                          "extendedKeyUsage=serverAuth\n", encoding="ascii")

    def openssl(*args):
        subprocess.run(["openssl", *map(str, args)], check=True, timeout=30,
                       stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
            "-keyout", ca_key, "-out", ca, "-subj", "/CN=Ozero local fixture CA",
            "-addext", "basicConstraints=critical,CA:TRUE",
            "-addext", "keyUsage=critical,keyCertSign,cRLSign")
    openssl("req", "-new", "-newkey", "rsa:2048", "-nodes", "-keyout", key,
            "-out", request, "-subj", "/CN=eu0.sec-tunnel.com")
    openssl("x509", "-req", "-in", request, "-CA", ca, "-CAkey", ca_key,
            "-CAcreateserial", "-days", "1", "-out", cert, "-extfile", extensions)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(cert, key)
    return ca, context


def md5(value):
    return hashlib.md5(value.encode("ascii")).hexdigest()


def valid_digest(header, path):
    if not header or not header.startswith("Digest "):
        return False
    try:
        fields = urllib.request.parse_keqv_list(urllib.request.parse_http_list(header[7:]))
        if (fields["username"], fields["realm"], fields["nonce"], fields["uri"]) != (
                API_USER, REALM, NONCE, path):
            return False
        if fields.get("algorithm", "MD5").upper() != "MD5":
            return False
        a1 = md5(f"{API_USER}:{REALM}:{API_PASSWORD}")
        a2 = md5(f"POST:{path}")
        if fields.get("qop"):
            if fields["qop"] != "auth":
                return False
            expected = md5(f'{a1}:{NONCE}:{fields["nc"]}:{fields["cnonce"]}:auth:{a2}')
        else:
            expected = md5(f"{a1}:{NONCE}:{a2}")
        return secrets.compare_digest(expected, fields["response"])
    except (KeyError, ValueError, UnicodeError):
        return False


class FixtureServer(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, handler, tls=None, port=0, host="127.0.0.1"):
        self.tls = tls
        self.events = []
        self.errors = []
        self.accepts = 0
        self.lock = threading.Lock()
        super().__init__((host, port), handler)

    def get_request(self):
        connection, address = super().get_request()
        with self.lock:
            self.accepts += 1
        connection.settimeout(8)
        if self.tls:
            try:
                connection = self.tls.wrap_socket(connection, server_side=True)
            except ssl.SSLError:
                connection.close()
                raise
        return connection, address

    def handle_error(self, request, client_address):
        with self.lock:
            self.errors.append("fixture protocol failure")

    def record(self, event):
        with self.lock:
            self.events.append(event)


class ApiHandler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        require(0 < length < 8192, "Invalid local API request length")
        body = self.rfile.read(length)
        if not valid_digest(self.headers.get("Authorization"), self.path):
            self.send_response(401)
            self.send_header("WWW-Authenticate", f'Digest realm="{REALM}", nonce="{NONCE}", algorithm=MD5, qop="auth"')
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        fields = urllib.parse.parse_qs(body.decode("ascii"), strict_parsing=True)
        if self.path == "/v4/register_subscriber":
            require(set(fields) == {"email", "password"}, "Unexpected subscriber fields")
            self.server.record("subscriber")
            data = {}
        elif self.path == "/v4/register_device":
            require(set(fields) == {"client_type", "device_hash", "device_name"}, "Unexpected device fields")
            self.server.record("device")
            data = {"device_id": DEVICE_ID, "device_password": DEVICE_PASSWORD}
        else:
            raise RuntimeError("Unexpected local API operation")
        response = json.dumps({"return_code": {"0": "OK"}, "data": data}).encode()
        self.send_response(200)
        self.send_header("Content-Length", str(len(response)))
        self.end_headers()
        self.wfile.write(response)


def read_headers(stream):
    lines = []
    for _ in range(32):
        line = stream.readline(2048)
        require(line and len(line) < 2048, "Invalid local HTTP header")
        if line == b"\r\n":
            return lines
        lines.append(line)
    raise RuntimeError("Too many local HTTP headers")


class ProxyHandler(socketserver.StreamRequestHandler):
    def authorize(self):
        lines = read_headers(self.rfile)
        target = self.server.target
        require(lines and lines[0] == f"CONNECT {target} HTTP/1.1\r\n".encode(), "Unexpected CONNECT target")
        headers = {}
        for line in lines[1:]:
            name, value = line.decode("ascii").split(":", 1)
            headers[name.lower()] = value.strip()
        username = hashlib.sha1(DEVICE_ID.encode()).hexdigest().upper()
        expected = "Basic " + base64.b64encode(f"{username}:{DEVICE_PASSWORD}".encode()).decode()
        require(secrets.compare_digest(headers.get("proxy-authorization", ""), expected), "Invalid proxy authentication")
        self.server.record("connect")

    def handle(self):
        self.authorize()
        with socket.create_connection(("127.0.0.1", self.server.origin_port), timeout=5) as origin:
            self.wfile.write(b"HTTP/1.1 200 Connection Established\r\n\r\n")
            request = read_headers(self.rfile)
            require(request and request[0] == b"GET /ozero-opera-smoke HTTP/1.1\r\n", "Unexpected tunneled request")
            origin.sendall(b"".join(request) + b"\r\n")
            while True:
                data = origin.recv(4096)
                if not data:
                    return
                self.wfile.write(data)


class OriginHandler(socketserver.StreamRequestHandler):
    def handle(self):
        lines = read_headers(self.rfile)
        require(lines and lines[0] == b"GET /ozero-opera-smoke HTTP/1.1\r\n", "Unexpected origin request")
        self.server.record("origin")
        body = self.server.marker
        self.wfile.write(b"HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: "
                         + str(len(body)).encode() + b"\r\n\r\n" + body)


@contextmanager
def serving(handler, tls=None, port=0, host="127.0.0.1"):
    with FixtureServer(handler, tls, port, host) as server:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.shutdown()
            thread.join(timeout=5)


def receive_exact(stream, size):
    data = b""
    while len(data) < size:
        chunk = stream.recv(size - len(data))
        require(chunk, "Incomplete SOCKS response")
        data += chunk
    return data


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def wait_ready(process, port):
    deadline = time.monotonic() + 25
    while time.monotonic() < deadline:
        status = process.poll()
        require(status is None, f"Opera exited before SOCKS readiness (status {status})")
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=1) as stream:
                stream.sendall(b"\x05\x01\x00")
                require(receive_exact(stream, 2) == b"\x05\x00", "Invalid SOCKS greeting")
                return
        except ConnectionRefusedError:
            time.sleep(0.1)
    raise RuntimeError("Opera SOCKS readiness timed out")


def transfer(port, origin_port, marker):
    with socket.create_connection(("127.0.0.1", port), timeout=10) as stream:
        stream.sendall(b"\x05\x01\x00")
        require(receive_exact(stream, 2) == b"\x05\x00", "Invalid SOCKS greeting")
        stream.sendall(b"\x05\x01\x00\x01" + socket.inet_aton("127.0.0.1") + origin_port.to_bytes(2, "big"))
        header = receive_exact(stream, 4)
        require(header[:3] == b"\x05\x00\x00" and header[3] in (1, 4), "SOCKS CONNECT failed")
        receive_exact(stream, (4 if header[3] == 1 else 16) + 2)
        stream.sendall(b"GET /ozero-opera-smoke HTTP/1.1\r\nHost: local\r\nConnection: close\r\n\r\n")
        response = bytearray()
        while True:
            chunk = stream.recv(4096)
            if not chunk:
                break
            response.extend(chunk)
            require(len(response) < 8192, "Oversized tunneled response")
        require(response.startswith(b"HTTP/1.1 200 ") and response.endswith(b"\r\n\r\n" + marker),
                "Missing tunneled response marker")


def reject_wrong_name(port, origin_port):
    with socket.create_connection(("127.0.0.1", port), timeout=10) as stream:
        stream.sendall(b"\x05\x01\x00")
        require(receive_exact(stream, 2) == b"\x05\x00", "Invalid SOCKS greeting")
        stream.sendall(b"\x05\x01\x00\x01" + socket.inet_aton("127.0.0.1") + origin_port.to_bytes(2, "big"))
        header = receive_exact(stream, 4)
        require(header[0] == 5 and header[1] != 0 and header[2] == 0,
                "Proxy certificate name mismatch was accepted")


@contextmanager
def running(command, directory, port, log_path=None):
    with ExitStack() as stack:
        output = stack.enter_context(log_path.open("wb")) if log_path else subprocess.DEVNULL
        process = subprocess.Popen(command, cwd=directory, stdin=subprocess.DEVNULL,
                                   stdout=output, stderr=subprocess.STDOUT if log_path else subprocess.DEVNULL,
                                   env={"PATH": "/usr/bin:/bin", "HOME": str(directory), "LC_ALL": "C"})
        try:
            wait_ready(process, port)
            yield
        finally:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)


def verify_native_automatic_selection(command, directory, port, proxy, origin):
    # Preloaded discovery in a loopback-only namespace: use actual native
    # selection (not a simulated winner) but never connect to a real provider.
    csv = directory / "discovered.csv"
    selected_port = proxy.server_address[1]
    csv.write_text(
        "country_code,host,ip_address,port\n"
        f"EU,eu0.sec-tunnel.com,127.0.0.1,{selected_port}\n",
        encoding="ascii",
    )
    base = command.copy()
    index = base.index("-override-proxy-address")
    del base[index:index + 2]
    base[base.index("-verbosity") + 1] = "20"
    base += ["-discover-csv", str(csv), "-server-selection-timeout", "8s",
             "-server-selection-test-url", f"http://127.0.0.1:{origin.server_address[1]}/ozero-opera-smoke",
             "-server-selection-dl-limit", "65536"]
    # Hold a dead candidate's socket without listen: the real FASTEST probe
    # must pick the working peer after its authenticated HTTP transfer.
    with socket.socket() as unavailable:
        unavailable.bind(("127.0.0.1", 0))
        for selection in ("first", "random", "fastest"):
            if selection == "fastest":
                with csv.open("a", encoding="ascii") as output:
                    output.write(f"EU,eu0.sec-tunnel.com,127.0.0.1,{unavailable.getsockname()[1]}\n")
            log = directory / f"{selection}.log"
            before = len(proxy.events)
            with running(base + ["-server-selection", selection], directory, port, log):
                markers = re.findall(
                    r"^MAIN +: \d{4}/\d{2}/\d{2} \d{2}:\d{2}:\d{2} main\.go:\d+: "
                    r"INFO +Selected endpoint address: ([^\r\n]+)$",
                    log.read_text(errors="replace"), flags=re.MULTILINE,
                )
                require(markers == [f"127.0.0.1:{selected_port}"],
                        f"Native {selection} selector did not expose one actual winning address")
                transfer(port, origin.server_address[1], origin.marker)
                require(len(proxy.events) >= before + (2 if selection == "fastest" else 1),
                        f"Native {selection} winner did not transfer real traffic")
                require(not (proxy.errors or origin.errors), "Native automatic selection fixture failed")
    print("OZERO_INSTALLED_LINUX_OPERA_NATIVE_AUTOMATIC_SELECTION_OK")



def main():
    require(os.geteuid() != 0, "Opera fixture must run unprivileged")
    require({name for _, name in socket.if_nameindex()} == {"lo"}, "Expected loopback-only namespace")
    with tempfile.TemporaryDirectory(prefix="ozero-opera-") as temp, ExitStack() as stack:
        directory = Path(temp)
        binary = extract_binary(directory)
        ca, tls = certificates(directory)
        # Upstream FixedDialer replaces the host only and preserves API port 443.
        api = stack.enter_context(serving(ApiHandler, tls, 443))
        origin = stack.enter_context(serving(OriginHandler))
        origin.marker = secrets.token_hex(24).encode()
        proxy = stack.enter_context(serving(ProxyHandler, tls))
        proxy.origin_port = origin.server_address[1]
        proxy.target = f"127.0.0.1:{proxy.origin_port}"
        port = free_port()
        command = [str(binary), "-bind-address", f"127.0.0.1:{port}", "-socks-mode", "-country", "EU",
                   "-api-address", "127.0.0.1",
                   "-api-login", API_USER, "-api-password", API_PASSWORD,
                   "-override-proxy-address", f"127.0.0.1:{proxy.server_address[1]}",
                   "-cafile", str(ca), "-timeout", "5s", "-init-retries", "1", "-verbosity", "60"]
        with running(command, directory, port):
            transfer(port, origin.server_address[1], origin.marker)
            require(api.events == ["subscriber", "device"], "Local API registration was incomplete")
            require(proxy.events == ["connect"] and origin.events == ["origin"], "Traffic did not traverse CONNECT")
            require(not (api.errors or proxy.errors or origin.errors), "Local fixture failed")
        # The same CA is trusted, but the certificate has no AS hostname.
        wrong_name = command.copy()
        wrong_name[wrong_name.index("-country") + 1] = "AS"
        accepts = proxy.accepts
        with running(wrong_name, directory, port):
            reject_wrong_name(port, origin.server_address[1])
            require(proxy.accepts > accepts, "Wrong-name attempt did not reach TLS peer")
            require(api.events == ["subscriber", "device"] * 2, "Second local registration was incomplete")
            require(proxy.events == ["connect"] and origin.events == ["origin"],
                    "Wrong-name attempt reached CONNECT or origin")
        verify_native_automatic_selection(command, directory, port, proxy, origin)
        with socket.socket() as listener:
            listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            listener.bind(("127.0.0.1", port))
    print("OZERO_INSTALLED_LINUX_OPERA_CONNECT_OK")


if __name__ == "__main__":
    main()
