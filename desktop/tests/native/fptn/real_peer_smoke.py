"""Exercise the staged Linux host runner against the independent upstream peer.

Run as root on the GitHub Linux runner only. Neither namespace has a default
route. The upstream server's host-wide sysctl/service commands are isolated
and suppressed; its network commands operate inside the server namespace.
"""

import hashlib
import http.client
import ipaddress
import json
import os
import pwd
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
TUN_ADDRESSES = {("10.0.0.1", 32), ("fd00::1", 126)}
TUN_MTU = 1420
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


def tun_state(namespace):
    result = ip(namespace, "-j", "address", "show", "dev", TUN, check=False)
    if result.returncode != 0:
        return None
    rows = json.loads(result.stdout)
    if len(rows) != 1 or rows[0]["ifname"] != TUN or rows[0]["ifindex"] <= 0:
        raise RuntimeError("Invalid isolated FPTN TUN identity")
    return rows[0]


def require_configured_tun(namespace, index, mtu=TUN_MTU):
    state = tun_state(namespace)
    if state is None or state["ifindex"] != index or state["mtu"] != mtu or "UP" not in state["flags"]:
        raise RuntimeError("The original preconfigured FPTN TUN changed")
    addresses = {(str(ipaddress.ip_address(row["local"])), row["prefixlen"])
                 for row in state["addr_info"] if row["scope"] == "global"}
    if addresses != TUN_ADDRESSES:
        raise RuntimeError("The original FPTN TUN addresses changed")


def retire_owned_tun(namespace, index):
    state = tun_state(namespace)
    if state is not None:
        if state["ifindex"] != index:
            raise RuntimeError("Refusing to retire a replaced FPTN TUN")
        # Deleting the exact persistent device also retires its own test routes.
        ip(namespace, "tuntap", "del", "dev", TUN, "mode", "tun")
    assert_detached(namespace)


def prepare_owned_tun(namespace, user, mtu=TUN_MTU):
    assert_detached(namespace)
    ip(namespace, "tuntap", "add", "dev", TUN, "mode", "tun",
       "user", str(user.pw_uid), "group", str(user.pw_gid))
    index = tun_state(namespace)["ifindex"]
    try:
        ip(namespace, "link", "set", "dev", TUN, "mtu", str(mtu))
        ip(namespace, "address", "add", "10.0.0.1/32", "dev", TUN)
        ip(namespace, "-6", "address", "add", "fd00::1/126", "dev", TUN, "nodad")
        ip(namespace, "link", "set", "dev", TUN, "up")
        require_configured_tun(namespace, index, mtu)
    except BaseException:
        retire_owned_tun(namespace, index)
        raise
    return index


def start_unprivileged_runner(namespace, runner, user, username, password, fingerprint, processes):
    # The runner cannot use capabilities or create/configure a replacement
    # interface; it receives only the exact existing TUN's kernel UID ownership.
    process = spawn(inside(namespace, "setpriv", "--reuid", str(user.pw_uid), "--regid", str(user.pw_gid),
                           "--clear-groups", "--no-new-privs", "--", runner), control=True)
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
        "mtu": TUN_MTU,
    }
    process.stdin.write(json.dumps(request).encode() + b"\n")
    process.stdin.flush()
    return process


def require_unprivileged_attachment(process, runner, namespace, user):
    pid = process.pid
    status = dict(row.split(":", 1) for row in Path(f"/proc/{pid}/status").read_text().splitlines()
                  if ":" in row)
    if (list(map(int, status["Uid"].split())) != [user.pw_uid] * 4
            or int(status["CapEff"].strip(), 16) != 0 or int(status["CapPrm"].strip(), 16) != 0
            or status["NoNewPrivs"].strip() != "1"
            or Path(os.readlink(f"/proc/{pid}/exe")).resolve() != Path(runner).resolve()
            or os.stat(f"/proc/{pid}/ns/net").st_ino != os.stat(f"/run/netns/{namespace}").st_ino):
        raise RuntimeError("The real FPTN runner was not the expected unprivileged peer process")
    require_tun_descriptor(pid)


def require_tun_descriptor(pid):
    descriptors = []
    for path in Path(f"/proc/{pid}/fd").iterdir():
        try:
            if os.readlink(path) == "/dev/net/tun":
                descriptors.append(path.name)
        except FileNotFoundError:
            continue
    if len(descriptors) != 1:
        raise RuntimeError("The FPTN runner did not retain one actual TUN descriptor")
    fields = Path(f"/proc/{pid}/fdinfo/{descriptors[0]}").read_text().splitlines()
    if not any(line.startswith("iff:") and line.split(":", 1)[1].strip() == TUN for line in fields):
        raise RuntimeError("The FPTN runner did not attach its precreated named TUN")


def handshake_failure(event, server_process, elapsed=None):
    code = event.get("code")
    if event.get("event") != "ERROR" or type(code) is not int or code not in range(1, 11):
        code = "unknown"
    upstream = "running" if server_process.poll() is None else "exited"
    detail = event.get("message")
    stages = {
        "FPTN authentication was not accepted": "authentication not accepted",
        "FPTN stopped before the connection became ready": "stopped before ready",
    }
    stage = stages.get(detail) if code == 7 and isinstance(detail, str) else None
    suffix = f"; {stage}" if stage else ""
    if elapsed is not None:
        suffix += f"; elapsed {int(elapsed)}s"
    return f"FPTN handshake failed (code {code}; upstream {upstream}{suffix})"


def run_session(namespace, runner, user, username, password, fingerprint, expected, processes, server_process):
    index = prepare_owned_tun(namespace, user)
    process = None
    try:
        started = time.monotonic()
        process = start_unprivileged_runner(namespace, runner, user, username, password, fingerprint, processes)
        ready = event(process)
        if ready.get("event") != "READY" or ready.get("interfaceName") != TUN:
            raise RuntimeError(handshake_failure(ready, server_process, time.monotonic() - started))
        if ready.get("version") != 1:
            raise RuntimeError("Unexpected FPTN route plan version")
        require_unprivileged_attachment(process, runner, namespace, user)
        require_configured_tun(namespace, index)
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
        # Only the root owner retires a persistent TUN; the unprivileged native
        # process must have closed its descriptor without altering its state.
        require_configured_tun(namespace, index)
        print("OZERO_FPTN_NATIVE_PRECREATED_UNPRIVILEGED_TRAFFIC_OK", flush=True)
    finally:
        if process is not None:
            reap(process)
        retire_owned_tun(namespace, index)


def verify_refused_tun(namespace, runner, user, username, password, fingerprint, processes, wrong_mtu=False):
    index = prepare_owned_tun(namespace, user, TUN_MTU + 10) if wrong_mtu else None
    process = None
    try:
        process = start_unprivileged_runner(namespace, runner, user, username, password, fingerprint, processes)
        rejection = event(process)
        if (rejection.get("event") != "ERROR" or rejection.get("code") != 5
                or process.wait(timeout=15) == 0):
            raise RuntimeError("FPTN runner accepted a missing or misconfigured owned TUN")
        if index is None:
            assert_detached(namespace)
        else:
            # No privileged configure call may repair a deliberately bad MTU.
            require_configured_tun(namespace, index, TUN_MTU + 10)
    finally:
        if process is not None:
            reap(process)
        if index is not None:
            retire_owned_tun(namespace, index)


def prepare_network_namespaces(server_ns, client_ns, namespaces):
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


def cleanup_isolation(processes, namespaces):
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


def main(runner, server, passwd):
    from scoped_startup_smoke import run_scoped_startup

    if os.geteuid() != 0 or int(os.environ.get("SUDO_UID", "0")) <= 0:
        raise RuntimeError("The isolated FPTN peer requires root and the real unprivileged CI caller")
    user = pwd.getpwuid(int(os.environ["SUDO_UID"]))
    runner, server, passwd = (str(Path(p).resolve(strict=True)) for p in (runner, server, passwd))
    suffix = secrets.token_hex(4)
    server_ns, client_ns = "fptn-s-" + suffix, "fptn-c-" + suffix
    namespaces = []
    processes = []
    with tempfile.TemporaryDirectory(prefix="ozero-fptn-") as directory:
        root = Path(directory)
        try:
            prepare_network_namespaces(server_ns, client_ns, namespaces)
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
            for wrong_mtu in (False, True):
                verify_refused_tun(client_ns, runner, user, username, password, fingerprint, processes, wrong_mtu)
            print("OZERO_FPTN_NATIVE_MISSING_AND_WRONG_TUN_REFUSED_OK", flush=True)
            for _ in range(2):
                run_session(client_ns, runner, user, username, password, fingerprint, expected, processes,
                            server_process)
            run_scoped_startup(sys.modules[__name__], client_ns, server_ns, runner, user,
                               username, password, fingerprint, expected)
            if server_process.poll() is not None:
                raise RuntimeError("FPTN peer exited during reconnect")
            server_process.terminate()
            if server_process.wait(timeout=25) != 0:
                raise RuntimeError("FPTN peer did not shut down cleanly")
            if ip(server_ns, "link", "show", "dev", "fptn0", check=False).returncode == 0:
                raise RuntimeError("FPTN peer interface survived shutdown")
            print("FPTN peer handshake, bidirectional traffic, reconnect and cleanup passed")
        finally:
            cleanup_isolation(processes, namespaces)


if __name__ == "__main__":
    if sys.argv[1:2] == ["--probe"]:
        probe(sys.argv[2])
    elif sys.argv[1:2] == ["--isolated-server"]:
        isolated_server(sys.argv[2:])
    else:
        main(*sys.argv[1:])
