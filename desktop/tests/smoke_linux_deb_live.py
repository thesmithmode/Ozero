#!/usr/bin/env python3
"""Verify external HTTPS through the installed Debian helper's ByeDPI process.

Run only on an ephemeral GitHub Actions runner with sudo. No routes, DNS
settings or profiles are changed. This checks the helper/native path, not UI.
"""
import argparse
from contextlib import ExitStack, contextmanager
import http.client
import ipaddress
import json
import os
from pathlib import Path
import re
import runpy
import socket
import ssl
import subprocess
import sys
import uuid

if __package__:
    from . import smoke_linux_deb_helper_cleanup as deb
else:
    # Isolated Python (-I) omits the script directory from sys.path.
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    import smoke_linux_deb_helper_cleanup as deb

HOST = "github.com"
TIMEOUT = 15


def require(condition):
    if not condition:
        raise RuntimeError("Live smoke failed")


class SmokeFailure(Exception):
    def __init__(self, stage):
        super().__init__(stage)
        self.stage = stage


@contextmanager
def stage(name):
    try:
        yield
    except SmokeFailure:
        raise
    except Exception:
        raise SmokeFailure(name) from None


def ready_pid(result):
    require(isinstance(result, dict) and result.get("ok") is True)
    ready = result.get("result")
    require(isinstance(ready, dict))
    pid = ready.get("pid")
    require(type(pid) is int and pid > 1 and ready.get("ready") == f"READY {pid}")
    return pid


def package_owner(path):
    owner = subprocess.run(["dpkg-query", "-S", path], capture_output=True,
                           text=True, check=True, timeout=10).stdout.strip()
    package, separator, owned_path = owner.partition(": ")
    require(separator and owned_path == path and package and "\n" not in package)
    return package


def installed_helper():
    package = package_owner(deb.HELPER)
    status = subprocess.run(["dpkg-query", "-W", "-f=${Status}", package],
                            capture_output=True, text=True, check=True, timeout=10).stdout
    require(status == "install ok installed")
    helper = runpy.run_path(deb.HELPER)
    require(helper["BYEDPI_PATH"] == "/usr/libexec/ozero/ciadpi")
    require(package_owner(helper["BYEDPI_PATH"]) == package)
    return helper


def reserve_port():
    with socket.socket() as reservation:
        reservation.bind(("127.0.0.1", 0))
        return reservation.getsockname()[1]


def read_exact(connection, size):
    result = bytearray()
    while len(result) < size:
        chunk = connection.recv(size - len(result))
        require(chunk)
        result.extend(chunk)
    return bytes(result)


def check_https(port):
    # Resolve only the destination. The TLS connection is always created over
    # the SOCKS socket; there is no direct-connect fallback.
    addresses = socket.getaddrinfo(HOST, 443, socket.AF_INET, socket.SOCK_STREAM)
    require(addresses)
    address = ipaddress.IPv4Address(addresses[0][4][0])
    require(address.is_global and not address.is_multicast)
    with socket.create_connection(("127.0.0.1", port), timeout=TIMEOUT) as connection:
        connection.sendall(b"\x05\x01\x00")
        require(read_exact(connection, 2) == b"\x05\x00")
        connection.sendall(b"\x05\x01\x00\x01" + address.packed + b"\x01\xbb")
        header = read_exact(connection, 4)
        require(header[:3] == b"\x05\x00\x00")
        if header[3] == 3:
            length = read_exact(connection, 1)[0]
        else:
            require(header[3] in (1, 4))
            length = 4 if header[3] == 1 else 16
        read_exact(connection, length + 2)
        with ssl.create_default_context().wrap_socket(connection, server_hostname=HOST) as tls:
            tls.sendall(b"HEAD / HTTP/1.1\r\nHost: github.com\r\n"
                        b"User-Agent: Ozero-Desktop-Smoke/1.0\r\nConnection: close\r\n\r\n")
            response = http.client.HTTPResponse(tls)
            try:
                response.begin()
                require(response.status == 200)
            finally:
                response.close()


def close_broker(broker):
    with stage("broker-cleanup"):
        process = broker.process
        try:
            if not process.stdin.closed:
                process.stdin.close()
            require(process.wait(timeout=deb.BROKER_CLEANUP_TIMEOUT_SECONDS) == 0)
        finally:
            if process.poll() is None:
                process.kill()
                process.wait(timeout=5)
            process.stdout.close()


def exercise(uid):
    with stage("installed-package"):
        helper = installed_helper()
    port = reserve_port()
    lease = str(uuid.uuid4())
    request = {
        "version": helper["PLAN_VERSION"], "mode": "byedpi",
        "runtimeVersion": helper["BYEDPI_VERSION"],
        "sourceCommit": helper["BYEDPI_SOURCE_COMMIT"],
        "patchSha256": helper["BYEDPI_PATCH_SHA256"],
        "socketMark": helper["FWMARK"], "listenPort": port, "arguments": [],
    }
    environment = {"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "LC_ALL": "C",
                   "HOME": "/", "PKEXEC_UID": str(uid)}
    with ExitStack() as stack:
        with stage("helper-start"):
            process = subprocess.Popen([deb.HELPER, "session"], stdin=subprocess.PIPE,
                                       stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                       env=environment, bufsize=0)
            broker = deb.BrokerProcess(process)
            stack.callback(close_broker, broker)
            require(broker.read_frame() == {"event": "authorized", "version": 1, "uid": uid})
            require(broker.read_frame() == {"event": "ready", "version": 1, "uid": uid})
        with stage("proxy-start"):
            pid = ready_pid(broker.request("start", lease, request, timeout=90))
            ticks = helper["proc_start_ticks"](pid)
            require(ticks is not None)

        def verify_listener():
            require(helper["bydpi_listener_state"](pid, ticks, port) == "owned")
            require(os.path.realpath(f"/proc/{pid}/exe") == helper["BYEDPI_PATH"])

        try:
            with stage("listener"):
                verify_listener()
            with stage("https"):
                check_https(port)
                verify_listener()
        finally:
            with stage("stop-request"):
                require(broker.request("stop", lease, None).get("ok") is True)
                require(broker.request("stop", lease, None).get("ok") is True)
            with stage("stop-process"):
                require(helper["proc_start_ticks"](pid) != ticks)
            with stage("stop-listener"):
                require(helper["bydpi_listener_state"](pid, ticks, port) == "absent")
            with stage("stop-lease"):
                require(helper["read_state"](lease) is None)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sha", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if not re.fullmatch(r"[0-9a-f]{40}", args.sha):
        parser.error("Expected a full lowercase commit SHA")
    status = "failed"
    failure_stage = "internal"
    try:
        with stage("preflight"):
            require(os.geteuid() == 0 and os.environ.get("GITHUB_ACTIONS") == "true")
            raw_uid = os.environ.get("SUDO_UID", "")
            require(raw_uid.isdecimal() and int(raw_uid) > 0)
        exercise(int(raw_uid))
        status = "passed"
    except SmokeFailure as failure:
        failure_stage = failure.stage
    except Exception:
        # Never print exception details, resolved addresses or child output.
        pass
    report = {"schemaVersion": 1, "sha": args.sha,
              "scenarios": [{"engine": "byedpi", "level": "installed-helper-native",
                             "status": status}]}
    args.output.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print("Installed ByeDPI external HTTPS: " + status +
          ("" if status == "passed" else " stage=" + failure_stage))
    return 0 if status == "passed" else 1


if __name__ == "__main__":
    sys.exit(main())
