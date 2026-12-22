"""Exercise the staged Linux host runner against the independent upstream peer.

Run as root on the GitHub Linux runner only. Neither namespace has a default
route. The upstream server's host-wide sysctl/service commands are isolated
and suppressed; its network commands operate inside the server namespace.
"""

import hashlib
import http.client
import json
import os
from pathlib import Path
import secrets
import select
import signal
import ssl
import subprocess
import sys
import tempfile
import time


SERVER_IP = "10.77.0.1"
TARGET_IP = "198.18.0.1"
PORT = 4430
HTTP_PORT = 18080
TUN = "ozero-fptn"
SNI = "example.test"
QUIET = subprocess.DEVNULL


def command(args, *, check=True):
    return subprocess.run(
        [str(arg) for arg in args],
        stdout=subprocess.PIPE,
        stderr=QUIET,
        text=True,
        check=check,
        timeout=20,
    )


def ip(namespace, *args, check=True):
    return command(["ip", "-n", namespace, *args], check=check)


def inside(namespace, *args):
    return ["ip", "netns", "exec", namespace, *map(str, args)]


def spawn(args, *, control=False):
    return subprocess.Popen(
        [str(arg) for arg in args],
        stdin=subprocess.PIPE if control else QUIET,
        stdout=subprocess.PIPE if control else QUIET,
        stderr=QUIET,
        start_new_session=True,
    )


def reap(process):
    if process.poll() is None:
        try:
            os.killpg(process.pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            process.wait(timeout=10)
    if process.stdin:
        process.stdin.close()
    if process.stdout:
        process.stdout.close()


def remove_namespace(namespace, cleanup_errors):
    pids = command(["ip", "netns", "pids", namespace]).stdout.split()
    if pids:
        cleanup_errors.append("namespace still had processes")
    for pid in pids:
        try:
            descriptor = os.pidfd_open(int(pid))
        except ProcessLookupError:
            continue
        try:
            # The pidfd prevents signaling a reused PID.
            if pid in command(["ip", "netns", "pids", namespace]).stdout.split():
                signal.pidfd_send_signal(descriptor, signal.SIGKILL)
        except ProcessLookupError:
            pass
        finally:
            os.close(descriptor)
    command(["ip", "netns", "del", namespace])


def wait_listener(namespace, process, port):
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(f"Peer service exited before listening on port {port}")
        result = command(inside(namespace, "ss", "-H", "-ltn"))
        if any(len(fields := line.split()) >= 4 and
               fields[3].rsplit(":", 1)[-1] == str(port)
               for line in result.stdout.splitlines()):
            return
        time.sleep(0.2)
    raise RuntimeError(f"Peer service did not listen on port {port}")


def event(process, timeout=60):
    if not select.select([process.stdout], [], [], timeout)[0]:
        raise RuntimeError("FPTN runner event timed out")
    line = process.stdout.readline()
    if not line:
        raise RuntimeError("FPTN runner exited without an event")
    try:
        value = json.loads(line)
    except (ValueError, UnicodeError):
        raise RuntimeError("FPTN runner emitted an invalid event") from None
    if not isinstance(value, dict):
        raise RuntimeError("FPTN runner emitted an invalid event")
    return value


def link_stats(namespace):
    links = json.loads(ip(namespace, "-j", "-s", "link", "show", "dev", TUN).stdout)
    if len(links) != 1:
        raise RuntimeError("FPTN tunnel interface is missing")
    stats = links[0].get("stats64") or links[0].get("stats")
    if not stats:
        raise RuntimeError("FPTN tunnel counters are unavailable")
    return stats["rx"]["bytes"], stats["tx"]["bytes"]


def assert_detached(namespace):
    if ip(namespace, "link", "show", "dev", TUN, check=False).returncode == 0:
        raise RuntimeError("FPTN tunnel interface survived shutdown")
    if ip(namespace, "route", "get", TARGET_IP, check=False).returncode == 0:
        raise RuntimeError("A route to the test target survived shutdown")


def run_probe(namespace, expected):
    command(inside(namespace, sys.executable, Path(__file__).resolve(), "--probe", expected))


def probe(expected):
    connection = http.client.HTTPConnection(TARGET_IP, HTTP_PORT, timeout=15)
    try:
        connection.request("GET", "/")
        response = connection.getresponse()
        if response.status != 200 or response.read() != Path(expected).read_bytes():
            raise RuntimeError("FPTN peer response did not match")
    finally:
        connection.close()


def isolated_server(args):
    # Upstream RouteManager calls systemctl and global sysctl settings. Hide
    # host service sockets and make proc sysctls read-only before starting it.
    command(["mount", "--bind", "/proc/sys", "/proc/sys"])
    command(["mount", "-o", "remount,bind,ro", "/proc/sys"])
    command(["mount", "-t", "tmpfs", "-o", "size=16m,mode=0755", "tmpfs", "/run"])
    command(["mount", "-t", "tmpfs", "-o", "size=32m,mode=0755", "tmpfs", "/var/log"])
    shim_dir, executable, *server_args = args
    os.environ["PATH"] = shim_dir + ":/usr/sbin:/usr/bin:/sbin:/bin"
    os.execv(executable, [executable, *server_args])


def run_session(namespace, runner, username, password, fingerprint, expected, processes):
    assert_detached(namespace)
    process = spawn(inside(namespace, runner), control=True)
    processes.append(process)
    request = {
        "version": 1,
        "serverHost": SERVER_IP,
        "serverPort": PORT,
        "sni": SNI,
        "md5Fingerprint": fingerprint,
        "username": username,
        "password": password,
        "interfaceName": TUN,
    }
    process.stdin.write(json.dumps(request).encode() + b"\n")
    process.stdin.flush()
    ready = event(process)
    if ready.get("event") != "READY" or ready.get("interfaceName") != TUN:
        raise RuntimeError(f"FPTN handshake failed (code {ready.get('code')})")
    if ready.get("version") != 1:
        raise RuntimeError("Unexpected FPTN route plan version")
    ip(namespace, "route", "add", TARGET_IP + "/32", "dev", TUN)
    route = json.loads(ip(namespace, "-j", "route", "get", TARGET_IP).stdout)
    if len(route) != 1 or route[0].get("dev") != TUN:
        raise RuntimeError("Test traffic is not routed through the FPTN tunnel")
    before_rx, before_tx = link_stats(namespace)
    run_probe(namespace, expected)
    after_rx, after_tx = link_stats(namespace)
    if after_rx <= before_rx or after_tx <= before_tx:
        raise RuntimeError("FPTN tunnel did not carry traffic in both directions")
    process.stdin.write(b"\n")
    process.stdin.flush()
    process.stdin.close()
    if event(process, 45).get("event") != "STOPPED" or process.wait(timeout=15) != 0:
        raise RuntimeError("FPTN runner did not stop cleanly")
    assert_detached(namespace)


def main(runner, server, passwd):
    if os.geteuid() != 0:
        raise RuntimeError("The isolated FPTN peer requires root on the CI runner")
    runner, server, passwd = (str(Path(p).resolve(strict=True)) for p in (runner, server, passwd))
    suffix = secrets.token_hex(4)
    server_ns, client_ns = "fptn-s-" + suffix, "fptn-c-" + suffix
    namespaces = []
    processes = []
    with tempfile.TemporaryDirectory(prefix="ozero-fptn-") as directory:
        root = Path(directory)
        try:
            for namespace in (server_ns, client_ns):
                command(["ip", "netns", "add", namespace])
                namespaces.append(namespace)
                ip(namespace, "link", "set", "lo", "up")
            ip(server_ns, "link", "add", "s0", "type", "veth", "peer", "name", "c0")
            ip(server_ns, "link", "set", "c0", "netns", client_ns)
            for namespace, interface, address in (
                (server_ns, "s0", SERVER_IP + "/30"),
                (client_ns, "c0", "10.77.0.2/30"),
            ):
                ip(namespace, "address", "add", address, "dev", interface)
                ip(namespace, "link", "set", interface, "up")
            ip(server_ns, "address", "add", TARGET_IP + "/32", "dev", "lo")
            command(inside(server_ns, "sysctl", "-w", "net.ipv4.ip_forward=1",
                           "net.ipv4.conf.all.rp_filter=0",
                           "net.ipv4.conf.default.rp_filter=0"))
            assert_detached(client_ns)
            key, cert, users = root / "server.key", root / "server.crt", root / "users.list"
            command(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                     "-keyout", key, "-out", cert, "-days", "1", "-subj", "/CN=" + SNI])
            username, password = "testuser", secrets.token_hex(24)
            subprocess.run(
                [passwd, "--add-user", username, "--userfile", str(users)],
                input=(password + "\n" + password + "\n").encode(),
                stdout=QUIET, stderr=QUIET, check=True, timeout=20,
            )
            if not users.is_file() or users.stat().st_size == 0:
                raise RuntimeError("FPTN password tool did not create the user file")
            fingerprint = hashlib.md5(ssl.PEM_cert_to_DER_cert(cert.read_text())).hexdigest()
            shims = root / "shims"
            shims.mkdir()
            for name in ("systemctl", "sysctl"):
                shim = shims / name
                shim.write_text("#!/bin/sh\nexit 0\n")
                shim.chmod(0o755)
            server_process = spawn(inside(
                server_ns, "unshare", "--mount", "--propagation", "private", "--",
                sys.executable, Path(__file__).resolve(), "--isolated-server", shims, server,
                "--server-key=" + str(key), "--server-crt=" + str(cert),
                "--out-network-interface=s0", "--server-port=" + str(PORT),
                "--tun-interface-name=fptn0", "--userfile=" + str(users),
                "--data-dir=" + str(root), "--enable-detect-probing=false",
                "--enable-domain-blacklist-filter=false", "--enable-ads-filter=false",
                "--enable-torrent-filter=false", "--enable-spam-filter=false",
                "--use-remote-server-auth=false",
            ))
            processes.append(server_process)
            wait_listener(server_ns, server_process, PORT)
            webroot = root / "www"
            webroot.mkdir()
            expected = webroot / "index.html"
            expected.write_bytes(secrets.token_bytes(64 * 1024))
            web = spawn(inside(server_ns, sys.executable, "-m", "http.server",
                               str(HTTP_PORT), "--bind", TARGET_IP, "--directory", webroot))
            processes.append(web)
            wait_listener(server_ns, web, HTTP_PORT)
            for _ in range(2):
                run_session(client_ns, runner, username, password, fingerprint, expected, processes)
            if server_process.poll() is not None:
                raise RuntimeError("FPTN peer exited during reconnect")
            server_process.terminate()
            if server_process.wait(timeout=25) != 0:
                raise RuntimeError("FPTN peer did not shut down cleanly")
            if ip(server_ns, "link", "show", "dev", "fptn0", check=False).returncode == 0:
                raise RuntimeError("FPTN peer interface survived shutdown")
            print("FPTN peer handshake, bidirectional traffic, reconnect and cleanup passed")
        finally:
            cleanup_errors = []
            for process in reversed(processes):
                try:
                    reap(process)
                except (OSError, subprocess.TimeoutExpired) as error:
                    cleanup_errors.append(type(error).__name__)
            for namespace in reversed(namespaces):
                try:
                    remove_namespace(namespace, cleanup_errors)
                except (OSError, subprocess.SubprocessError) as error:
                    cleanup_errors.append(type(error).__name__)
            if cleanup_errors:
                raise RuntimeError("FPTN isolation cleanup failed: " + ", ".join(cleanup_errors))


if __name__ == "__main__":
    if sys.argv[1:2] == ["--probe"]:
        probe(sys.argv[2])
    elif sys.argv[1:2] == ["--isolated-server"]:
        isolated_server(sys.argv[2:])
    else:
        main(*sys.argv[1:])
