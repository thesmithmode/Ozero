#!/usr/bin/env python3
"""Exercise installed usque against a synthetic loopback CONNECT-IP peer.

Run as an unprivileged user in a network namespace containing only lo. This
checks the upstream client's public-key pin and packet transport. It does not
validate Cloudflare's API, certificate, account registration or availability.
"""

from contextlib import contextmanager
import os
from pathlib import Path
import secrets
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import time
import zipfile


RESOURCES = ("native/masque/linux-x86_64/usque",
             "native/masque/linux-x86_64/ozero-masque-ready")
TARGET = ("192.0.2.10", 18080)


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def extract_installed(directory):
    matches = []
    for jar in Path("/opt/ozero/lib/app").glob("*.jar"):
        with zipfile.ZipFile(jar) as archive:
            if all(resource in archive.namelist() for resource in RESOURCES):
                matches.append(jar)
    require(len(matches) == 1, "Installed MASQUE resources missing or ambiguous")
    paths = []
    with zipfile.ZipFile(matches[0]) as archive:
        for resource in RESOURCES:
            destination = directory / Path(resource).name
            with archive.open(resource) as source, destination.open("wb") as target:
                shutil.copyfileobj(source, target)
            destination.chmod(0o700)
            paths.append(destination)
    return paths


@contextmanager
def process(args, directory, output, env=None, stdin=subprocess.DEVNULL, pass_fds=()):
    with output.open("wb") as log:
        child = subprocess.Popen(args, cwd=directory, env=env, stdin=stdin, pass_fds=pass_fds,
                                 stdout=log, stderr=subprocess.STDOUT)
        try:
            yield child
        finally:
            if child.poll() is None:
                child.terminate()
                try:
                    child.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    child.kill()
                    child.wait(timeout=5)
            if child.stdin:
                child.stdin.close()


def contents(path):
    try:
        return path.read_text(encoding="utf-8", errors="replace")
    except FileNotFoundError:
        return ""


def wait_for(predicate, seconds, stage, children):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        for child in children:
            require(child.poll() is None, stage + ": process exited")
        if predicate():
            return
        time.sleep(0.1)
    raise RuntimeError(stage + ": timed out")


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def receive(sock, size):
    data = b""
    while len(data) < size:
        chunk = sock.recv(size - len(data))
        require(chunk, "SOCKS connection closed")
        data += chunk
    return data


def transfer(port):
    with socket.create_connection(("127.0.0.1", port), timeout=4) as sock:
        sock.settimeout(4)
        sock.sendall(b"\x05\x01\x00")
        require(receive(sock, 2) == b"\x05\x00", "SOCKS authentication failed")
        sock.sendall(b"\x05\x01\x00\x01" + socket.inet_aton(TARGET[0]) + struct.pack("!H", TARGET[1]))
        header = receive(sock, 4)
        require(header[:3] == b"\x05\x00\x00", "SOCKS CONNECT rejected")
        if header[3] == 1:
            receive(sock, 4)
        elif header[3] == 4:
            receive(sock, 16)
        elif header[3] == 3:
            receive(sock, receive(sock, 1)[0])
        else:
            raise RuntimeError("Invalid SOCKS address type")
        receive(sock, 2)
        payload = b"OZERO-MASQUE:" + secrets.token_hex(32).encode("ascii") + b"\n"
        sock.sendall(payload)
        require(receive(sock, len(payload) + 5) == b"ECHO:" + payload, "Tunnel echo mismatch")


def verify_rejected_commands(peer, directory, transport):
    for command, expected in (("start", "ERROR duplicate-start"), ("invalid", "ERROR command")):
        result = subprocess.run(
            [str(peer), str(directory), transport], cwd=directory,
            input=f"{command}\nstop\n", text=True, capture_output=True, timeout=10,
        )
        lines = result.stdout.splitlines()
        require(result.returncode == 0, f"Peer failed after {command}")
        require(len(lines) == 2 and lines[0].startswith("READY ") and lines[1] == expected,
                f"Peer did not reject {command} and exit after startup")


def run(peer, directory, transport):
    require(transport in {"h2", "h3"}, "Unknown MASQUE fixture transport")
    require(os.geteuid() != 0, "Smoke must run without root")
    require({name for _, name in socket.if_nameindex()} == {"lo"},
            "Network namespace must contain only loopback")
    binary, hook = extract_installed(directory)
    events = directory / "peer.log"
    marker = directory / "ready"
    revision = directory / "ready.revision"
    env = {"PATH": "/usr/bin:/bin", "HOME": str(directory), "LANG": "C",
           "OZERO_MASQUE_READY_FILE": str(marker)}

    def event_count(event):
        lines = contents(events).splitlines()
        failures = [line for line in lines if line.startswith("ERROR ")]
        if failures:
            stages = {"request", "netstack", "listener", "proxy", "capsules", "serve",
                      "duplicate-start", "command", "h2-capsule"}
            stage = failures[0].removeprefix("ERROR ")
            raise RuntimeError("MASQUE peer failed at " + (stage if stage in stages else "unknown"))
        return lines.count(event)

    with process([str(peer), str(directory), transport], directory, events, stdin=subprocess.PIPE) as server:
        wait_for(lambda: any(line.startswith("READY ") for line in contents(events).splitlines()),
                 15, "peer startup", [server])
        port = int(next(line.split()[1] for line in contents(events).splitlines() if line.startswith("READY ")))
        require(0 < port < 65536, "Invalid peer port")
        socks_port = free_port()

        def command(config):
            args = [str(binary), "--config", str(directory / config), "socks",
                    "--bind", "127.0.0.1", "--port", str(socks_port), "--connect-port", str(port),
                    "--always-reconnect", "--no-tunnel-ipv6", "--on-connect", str(hook),
                    "--on-disconnect", str(hook)]
            if transport == "h2":
                args.append("--http2")
            return args

        # A wrong server pin must fail before CONNECT-IP and never mark readiness.
        bad_log = directory / "wrong-client.log"
        with process(command("wrong.json"), directory, bad_log, env) as bad:
            wait_for(lambda: event_count("HANDSHAKE") > 0 and
                     "remote endpoint has a different public key than what we trust in config.json"
                     in contents(bad_log), 30, "pin rejection", [server, bad])
            require(event_count("CONNECT") == 0 and not marker.exists(), "Wrong pin accepted")

        log = directory / "client.log"
        with process(command("valid.json"), directory, log, env) as client:
            wait_for(lambda: event_count("CONNECT") >= 1 and marker.exists() and revision.exists(),
                     30, "initial tunnel", [server, client])
            initial_revision = contents(revision)
            transfer(socks_port)
            wait_for(lambda: event_count("TRANSFER") >= 1, 10, "initial transfer", [server, client])

            server.stdin.write(b"stop\n")
            server.stdin.flush()
            wait_for(lambda: event_count("STOPPED") == 1, 10, "peer shutdown", [server, client])
            wait_for(lambda: not marker.exists() and contents(revision) != initial_revision,
                     30, "disconnect hook", [server, client])
            try:
                transfer(socks_port)
            except (OSError, RuntimeError):
                pass
            else:
                raise RuntimeError("Traffic succeeded after peer shutdown")
            require(event_count("TRANSFER") == 1, "Unexpected transfer while peer stopped")
            server.stdin.write(b"start\n")
            server.stdin.flush()
            wait_for(lambda: sum(line.startswith("READY ") for line in contents(events).splitlines()) == 2,
                     10, "peer restart", [server, client])
            wait_for(lambda: event_count("CONNECT") >= 2 and marker.exists() and
                     contents(revision) != initial_revision, 35, "reconnected tunnel", [server, client])
            transfer(socks_port)
            wait_for(lambda: event_count("TRANSFER") >= 2, 10, "reconnected transfer", [server, client])
        with socket.socket() as probe:
            probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            probe.bind(("127.0.0.1", socks_port))
        server.stdin.write(b"quit\n")
        server.stdin.flush()
        require(server.wait(timeout=10) == 0, "Peer did not exit cleanly")


def main():
    require(len(sys.argv) == 2, "Expected test peer executable")
    peer = Path(sys.argv[1]).resolve(strict=True)
    for transport in ("h3", "h2"):
        with tempfile.TemporaryDirectory(prefix="ozero-masque-" + transport + "-") as directory:
            fixture_dir = Path(directory)
            run(peer, fixture_dir, transport)
            verify_rejected_commands(peer, fixture_dir, transport)
        marker = "OZERO_INSTALLED_LINUX_MASQUE_" + transport.upper() + "_CONNECT_OK"
        print(marker, flush=True)
    print("OZERO_INSTALLED_LINUX_MASQUE_CONNECT_OK")


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
        # Never print client logs or configuration, which may contain key material.
        print("MASQUE smoke failed:", type(error).__name__, str(error) if isinstance(error, RuntimeError) else "fixture error",
              file=sys.stderr)
        sys.exit(1)
