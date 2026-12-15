#!/usr/bin/env python3
"""Test double for a desktop gfVPN runtime implementing Ozero stdio contract v1.

It is not gfVPN: it only exercises Ozero's process, event and SOCKS5 wiring with a local relay.
FAKE_MODE selects behaviour; FAKE_RECORD, when set, receives the request line.
"""
import json
import os
import signal
import socket
import struct
import sys
import threading
import time

MODE = os.environ.get("FAKE_MODE", "ready")


def emit(event):
    sys.stdout.write(json.dumps(event) + "\n")
    sys.stdout.flush()


def recv_exact(conn, size):
    data = b""
    while len(data) < size:
        chunk = conn.recv(size - len(data))
        if not chunk:
            raise ConnectionError("closed")
        data += chunk
    return data


def pipe(src, dst):
    try:
        while True:
            data = src.recv(65536)
            if not data:
                break
            dst.sendall(data)
    except OSError:
        pass
    finally:
        for s in (src, dst):
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass


def handle(conn, user, password, accept_auth):
    try:
        version, count = recv_exact(conn, 2)
        methods = recv_exact(conn, count)
        if version != 5 or 2 not in methods:
            conn.sendall(b"\x05\xff")
            return
        conn.sendall(b"\x05\x02")
        recv_exact(conn, 1)
        given_user = recv_exact(conn, recv_exact(conn, 1)[0]).decode()
        given_pass = recv_exact(conn, recv_exact(conn, 1)[0]).decode()
        ok = accept_auth and given_user == user and given_pass == password
        conn.sendall(b"\x01\x00" if ok else b"\x01\x01")
        if not ok:
            return
        _, command, _, address_type = recv_exact(conn, 4)
        if address_type == 1:
            host = socket.inet_ntoa(recv_exact(conn, 4))
        elif address_type == 3:
            host = recv_exact(conn, recv_exact(conn, 1)[0]).decode()
        else:
            conn.sendall(b"\x05\x08\x00\x01" + b"\x00" * 6)
            return
        port = struct.unpack(">H", recv_exact(conn, 2))[0]
        if command != 1:
            conn.sendall(b"\x05\x07\x00\x01" + b"\x00" * 6)
            return
        upstream = socket.create_connection((host, port), timeout=5)
        conn.sendall(b"\x05\x00\x00\x01" + b"\x00" * 6)
        threading.Thread(target=pipe, args=(upstream, conn), daemon=True).start()
        pipe(conn, upstream)
    except (OSError, ConnectionError, ValueError):
        pass
    finally:
        conn.close()


def serve(port, user, password, accept_auth):
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("127.0.0.1", port))
    server.listen(16)

    def loop():
        while True:
            conn, _ = server.accept()
            threading.Thread(target=handle, args=(conn, user, password, accept_auth), daemon=True).start()

    threading.Thread(target=loop, daemon=True).start()


def main():
    if sys.argv[1:] != ["--ozero-stdio-contract=1"]:
        sys.stderr.write("unexpected arguments\n")
        return 64
    request = json.loads(sys.stdin.readline())
    record = os.environ.get("FAKE_RECORD")
    if record:
        with open(record, "w") as out:
            json.dump({"request": request, "cwd": os.getcwd()}, out)
    socks = request["socks"]
    if MODE == "exit":
        return 3
    if MODE == "error":
        emit({"event": "error", "code": "E_BACKEND", "message": "backend refused"})
        time.sleep(30)
        return 1
    if MODE == "silent":
        time.sleep(30)
        return 0
    if MODE == "bad-captcha":
        emit({"event": "captcha", "url": "https://captcha.example/challenge"})
        time.sleep(30)
        return 0
    if MODE == "no-hosts":
        emit({"event": "ready"})
        time.sleep(30)
        return 0
    serve(socks["port"], socks["username"], socks["password"], MODE != "bad-auth")
    print("plain diagnostic line", flush=True)
    emit({"event": "status", "message": "connecting"})
    emit({"event": "captcha", "url": "http://127.0.0.1:1/verify?token=x"})
    emit({"event": "unknown"})
    emit({"event": "ready", "upstreamHosts": ["203.0.113.10", "edge.gfvpn.test", "203.0.113.10"]})
    if MODE == "ignore-term":
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
    if MODE in ("ignore-stdin", "ignore-term"):
        while True:
            time.sleep(1)
    sys.stdin.read()
    return 0


if __name__ == "__main__":
    sys.exit(main())
