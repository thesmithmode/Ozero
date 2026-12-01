#!/usr/bin/env python3
"""Verify a real Telegram WebSocket upgrade through the marked Linux underlay helper."""

import argparse
import base64
import json
import os
from pathlib import Path
import secrets
import socket
import ssl
import struct
import subprocess
import sys
import uuid


HELPER = Path("/usr/libexec/ozero/ozero-net-helper")
HOST = "kws1.web.telegram.org"
PORT = 443
SOCKS_USERNAME = b"ozero-tgwss"
MAX_RESPONSE_BYTES = 16_384


def read_exact(connection, size):
    result = bytearray()
    while len(result) < size:
        chunk = connection.recv(size - len(result))
        if not chunk:
            raise OSError("TGWSS helper closed during SOCKS negotiation")
        result.extend(chunk)
    return bytes(result)


def connect_via_socks(port, token, address):
    connection = socket.create_connection(("127.0.0.1", port), timeout=5)
    connection.settimeout(15)
    connection.sendall(b"\x05\x01\x02")
    if read_exact(connection, 2) != b"\x05\x02":
        raise RuntimeError("TGWSS helper did not require credential authentication")
    connection.sendall(b"\x01" + bytes([len(SOCKS_USERNAME)]) + SOCKS_USERNAME + bytes([len(token)]))
    connection.sendall(token)
    if read_exact(connection, 2) != b"\x01\x00":
        raise RuntimeError("TGWSS helper rejected its startup credential")
    connection.sendall(b"\x05\x01\x00\x01" + socket.inet_aton(address) + struct.pack("!H", PORT))
    response = read_exact(connection, 4)
    if response[:2] != b"\x05\x00":
        raise RuntimeError("TGWSS helper could not connect to the Telegram endpoint")
    address_size = {1: 4, 4: 16}.get(response[3])
    if address_size is None:
        raise RuntimeError("TGWSS helper returned an invalid connect response")
    read_exact(connection, address_size + 2)
    return connection


def perform_websocket_upgrade(connection):
    tls = ssl.create_default_context().wrap_socket(connection, server_hostname=HOST)
    try:
        key = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        request = (
            f"GET /apiws HTTP/1.1\r\n"
            f"Host: {HOST}\r\n"
            "Origin: https://web.telegram.org\r\n"
            "Connection: Upgrade\r\n"
            "Upgrade: websocket\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            "Sec-WebSocket-Version: 13\r\n"
            "Sec-WebSocket-Protocol: binary\r\n\r\n"
        ).encode("ascii")
        tls.sendall(request)
        response = bytearray()
        while b"\r\n\r\n" not in response:
            chunk = tls.recv(4096)
            if not chunk or len(response) + len(chunk) > MAX_RESPONSE_BYTES:
                raise RuntimeError("Telegram returned an incomplete WebSocket response")
            response.extend(chunk)
        headers = bytes(response).decode("iso-8859-1").split("\r\n")
        status = headers[0]
        normalized = {line.partition(":")[0].lower(): line.partition(":")[2].strip().lower() for line in headers[1:] if ":" in line}
        if " 101 " not in f" {status} ":
            raise RuntimeError("Telegram WebSocket upgrade failed: " + status[:160])
        if normalized.get("sec-websocket-protocol") != "binary":
            raise RuntimeError("Telegram WebSocket upgrade did not negotiate the binary protocol")
        return status
    finally:
        tls.close()


def start_helper(owner_uid):
    process = subprocess.Popen(
        [str(HELPER), "start-tgwss-underlay", str(uuid.uuid4())],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="ascii",
        env=dict(os.environ, PKEXEC_UID=str(owner_uid)),
    )
    request = {
        "version": 1,
        "mode": "tgwss-underlay",
        "ownerUid": owner_uid,
        "socketMark": 438,
    }
    process.stdin.write(json.dumps(request, separators=(",", ":")) + "\n")
    process.stdin.flush()
    ready = process.stdout.readline().strip()
    fields = ready.split(" ")
    if len(fields) != 3 or fields[0] != "READY":
        process.stdin.close()
        process.wait(timeout=5)
        raise RuntimeError("TGWSS helper failed before readiness: " + ready[:160])
    port = int(fields[1])
    token = bytearray(base64.urlsafe_b64decode(fields[2] + "="))
    if not 1 <= port <= 65535 or len(token) != 32:
        token[:] = b"\x00" * len(token)
        process.stdin.close()
        process.wait(timeout=5)
        raise RuntimeError("TGWSS helper readiness metadata is invalid")
    return process, port, token


def stop_helper(process):
    if process.stdin and not process.stdin.closed:
        process.stdin.close()
    try:
        exit_code = process.wait(timeout=5)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=2)
        raise RuntimeError("TGWSS helper did not stop after control-pipe EOF")
    if exit_code != 0:
        raise RuntimeError("TGWSS helper exited with status " + str(exit_code))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--owner-uid", type=int, required=True)
    arguments = parser.parse_args()
    if os.geteuid() != 0 or arguments.owner_uid <= 0:
        raise RuntimeError("Run this smoke as root with the invoking user's UID")
    if not HELPER.is_file():
        raise RuntimeError("The installed Ozero network helper is missing")

    process, port, token = start_helper(arguments.owner_uid)
    failure = None
    try:
        addresses = sorted(
            {item[4][0] for item in socket.getaddrinfo(HOST, PORT, type=socket.SOCK_STREAM)}
        )
        for address in addresses:
            connection = None
            try:
                connection = connect_via_socks(port, token, address)
                print("Telegram WebSocket upgrade succeeded via " + address + ": " + perform_websocket_upgrade(connection))
                break
            except Exception as error:
                failure = error
            finally:
                if connection is not None:
                    connection.close()
        else:
            raise RuntimeError("No Telegram endpoint completed a verified WSS upgrade: " + str(failure))
    finally:
        token[:] = b"\x00" * len(token)
        stop_helper(process)


if __name__ == "__main__":
    try:
        main()
    except Exception as failure:
        print("TGWSS underlay smoke failed: " + type(failure).__name__ + ": " + str(failure), file=sys.stderr)
        sys.exit(1)
