#!/usr/bin/env python3
"""Verify installed native HTTPS and controlled gfVPN VLESS traffic.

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
import pwd
import re
import runpy
import signal
import socket
import ssl
import stat
import subprocess
import sys
import tempfile
import time
import uuid

if __package__:
    from . import smoke_linux_deb_helper_cleanup as deb
else:
    # Isolated Python (-I) omits the script directory from sys.path.
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    import smoke_linux_deb_helper_cleanup as deb

HOST = "github.com"
TIMEOUT = 15
SINGBOX = "/usr/libexec/ozero/sing-box"
SINGBOX_CYCLES = 2
MAX_RESPONSE = 1024 * 1024
FAILURE_STAGES = frozenset({
    "internal", "preflight", "installed-package", "helper-start", "proxy-start",
    "listener", "https", "stop-request", "stop-process", "stop-listener",
    "stop-lease", "broker-cleanup", "native-profile", "native-start",
    "native-listener", "native-exit", "native-port-busy", "native-timeout",
    "native-https", "native-stop", "native-cleanup",
    "gfvpn-package", "gfvpn-smoke", "gfvpn-timeout",
    "gfvpn-preflight", "gfvpn-peer-setup", "gfvpn-peer-start", "gfvpn-engine-start",
    "gfvpn-traffic", "gfvpn-traffic-request", "gfvpn-traffic-marker", "gfvpn-traffic-hits",
    "gfvpn-peer-loss", "gfvpn-peer-restart", "gfvpn-engine-stop",
})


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
    helper, package = installed_runtime_helper()
    require(helper["BYEDPI_PATH"] == "/usr/libexec/ozero/ciadpi")
    require(package_owner(helper["BYEDPI_PATH"]) == package)
    return helper


def installed_runtime_helper():
    package = package_owner(deb.HELPER)
    status = subprocess.run(["dpkg-query", "-W", "-f=${Status}", package],
                            capture_output=True, text=True, check=True, timeout=10).stdout
    require(status == "install ok installed")
    helper = runpy.run_path(deb.HELPER)
    return helper, package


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
            tls.sendall(b"GET /robots.txt HTTP/1.1\r\nHost: github.com\r\n"
                        b"User-Agent: Ozero-Desktop-Smoke/1.0\r\nConnection: close\r\n\r\n")
            response = http.client.HTTPResponse(tls)
            try:
                response.begin()
                require(response.status == 200)
                body = response.read(MAX_RESPONSE + 1)
                require(len(body) <= MAX_RESPONSE and b"User-agent:" in body and b"Disallow:" in body)
            finally:
                response.close()


def close_broker(broker):
    with stage("broker-cleanup"):
        broker.cleanup_attempted = True
        process = broker.process
        input_closed = True
        try:
            if not process.stdin.closed:
                process.stdin.close()
        except OSError:
            input_closed = False
        # EOF requests cleanup. A slow helper may still own privileged leases,
        # so never kill it while it is cleaning up.
        status = process.wait(timeout=deb.BROKER_CLEANUP_TIMEOUT_SECONDS)
        try:
            require(input_closed and status == 0)
        finally:
            process.stdout.close()


def close_broker_on_exit(broker, exc_type):
    if getattr(broker, "cleanup_attempted", False) is True:
        return False
    try:
        close_broker(broker)
    except SmokeFailure as failure:
        if exc_type is None:
            raise
        print("Installed byedpi cleanup: failed stage=" + failure.stage)
    return False


def stop_byedpi(broker, helper, lease, pid, ticks, port):
    failure = None
    try:
        with stage("stop-request"):
            require(broker.request("stop", lease, None).get("ok") is True)
            require(broker.request("stop", lease, None).get("ok") is True)
    except SmokeFailure as stop_failure:
        failure = stop_failure
        # A failed request can leave the lease owned by the broker. Ask it to
        # finish cleanup before inspecting the process and listener.
        try:
            close_broker(broker)
        except SmokeFailure as cleanup_failure:
            print("Installed byedpi cleanup: failed stage=" + cleanup_failure.stage)

    checks = (
        ("stop-process", lambda: helper["proc_start_ticks"](pid) != ticks),
        ("stop-listener", lambda: helper["bydpi_listener_state"](pid, ticks, port) == "absent"),
        ("stop-lease", lambda: helper["read_state"](lease) is None),
    )
    for name, check in checks:
        try:
            with stage(name):
                require(check())
        except SmokeFailure as check_failure:
            if failure is None:
                failure = check_failure
            else:
                print("Installed byedpi cleanup: failed stage=" + check_failure.stage)
    if failure is not None:
        raise failure


def exercise_byedpi(uid):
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
            stack.push(lambda exc_type, _exc, _traceback: close_broker_on_exit(broker, exc_type))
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
            traffic_failed = sys.exc_info()[0] is not None
            try:
                stop_byedpi(broker, helper, lease, pid, ticks, port)
            except SmokeFailure as cleanup_failure:
                if not traffic_failed:
                    raise
                print("Installed byedpi cleanup: failed stage=" + cleanup_failure.stage)


def installed_singbox():
    helper, package = installed_runtime_helper()
    require(helper["SINGBOX_PATH"] == SINGBOX)
    require(package_owner(SINGBOX) == package)
    metadata = os.lstat(SINGBOX)
    require(stat.S_ISREG(metadata.st_mode) and metadata.st_uid == 0
            and not metadata.st_mode & 0o022 and os.access(SINGBOX, os.X_OK))
    return helper


def singbox_profile(port):
    return {
        "log": {"disabled": True},
        "inbounds": [{"type": "socks", "tag": "smoke-in", "listen": "127.0.0.1",
                      "listen_port": port}],
        "outbounds": [{"type": "direct", "tag": "direct"}],
        "route": {"final": "direct"},
    }


def wait_for_singbox(helper, process, ticks, port):
    deadline = time.monotonic() + TIMEOUT
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise SmokeFailure("native-exit")
        listener = helper["bydpi_listener_state"](process.pid, ticks, port)
        if listener == "occupied":
            raise SmokeFailure("native-port-busy")
        if listener == "owned":
            require(os.path.realpath(f"/proc/{process.pid}/exe") == SINGBOX)
            return
        time.sleep(0.05)
    raise SmokeFailure("native-timeout")


def stop_singbox(helper, process, ticks, port, require_running=True):
    forced = False
    running = process.poll() is None
    try:
        if running:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                forced = True
                process.kill()
                process.wait(timeout=5)
    finally:
        if process.poll() is None:
            process.kill()
            process.wait(timeout=5)
    require(ticks is None or helper["proc_start_ticks"](process.pid) != ticks)
    require(helper["bydpi_listener_state"](process.pid, ticks, port) == "absent")
    require(not forced and (not require_running or running))
    require(not running or process.returncode == 0)


def singbox_cycle(helper, uid, gid):
    port = reserve_port()
    with stage("native-cleanup"):
        with tempfile.TemporaryDirectory(prefix="ozero-live-") as directory:
            with stage("native-profile"):
                profile = Path(directory) / "config.json"
                profile.write_text(json.dumps(singbox_profile(port)), encoding="utf-8")
                profile.chmod(0o600)
                os.chown(profile, uid, gid)
                os.chown(directory, uid, gid)
            process = None
            ticks = None
            verified = False
            try:
                with stage("native-start"):
                    process = subprocess.Popen(
                        [SINGBOX, "run", "--disable-color", "-c", str(profile)],
                        stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                        stderr=subprocess.DEVNULL, cwd=directory, start_new_session=True,
                        user=uid, group=gid, extra_groups=[],
                        env={"PATH": "/usr/bin:/bin", "HOME": directory, "LC_ALL": "C"},
                    )
                    ticks = helper["proc_start_ticks"](process.pid)
                    require(ticks is not None)
                with stage("native-listener"):
                    wait_for_singbox(helper, process, ticks, port)
                with stage("native-https"):
                    check_https(port)
                    require(process.poll() is None)
                    require(helper["bydpi_listener_state"](process.pid, ticks, port) == "owned")
                    require(os.path.realpath(f"/proc/{process.pid}/exe") == SINGBOX)
                    verified = True
            finally:
                if process is not None:
                    traffic_failed = sys.exc_info()[0] is not None
                    try:
                        with stage("native-stop"):
                            stop_singbox(helper, process, ticks, port, require_running=verified)
                    except SmokeFailure as cleanup_failure:
                        if not traffic_failed:
                            raise
                        print("Installed sing-box cleanup: failed stage=" + cleanup_failure.stage)


def exercise_singbox(uid, progress):
    with stage("installed-package"):
        helper = installed_singbox()
        account = pwd.getpwuid(uid)
        require(account.pw_uid == uid and account.pw_gid > 0)
    for _ in range(SINGBOX_CYCLES):
        singbox_cycle(helper, uid, account.pw_gid)
        progress["cycles"] += 1


def exercise_gfvpn(uid, launcher, progress):
    with stage("gfvpn-package"):
        _, package = installed_runtime_helper()
        launcher = str(launcher)
        metadata = os.lstat(launcher)
        require(os.path.isabs(launcher) and stat.S_ISREG(metadata.st_mode)
                and metadata.st_uid == 0 and not metadata.st_mode & 0o022
                and os.access(launcher, os.X_OK) and package_owner(launcher) == package)
        account = pwd.getpwuid(uid)
        require(account.pw_uid == uid and account.pw_gid > 0)
    with stage("gfvpn-smoke"):
        with tempfile.TemporaryDirectory(prefix="ozero-gfvpn-live-") as directory:
            os.chown(directory, uid, account.pw_gid)
            # Keep child output private. Only the exact success marker is accepted.
            with tempfile.TemporaryFile() as output:
                process = subprocess.Popen(
                    [launcher, "--linux-installed-gfvpn-smoke"], cwd=directory,
                    stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.DEVNULL,
                    start_new_session=True, user=uid, group=account.pw_gid, extra_groups=[],
                    env={"PATH": "/usr/bin:/bin", "HOME": directory, "LC_ALL": "C"},
                )
                try:
                    result = process.wait(timeout=180)
                except subprocess.TimeoutExpired:
                    os.killpg(process.pid, signal.SIGTERM)
                    try:
                        process.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        os.killpg(process.pid, signal.SIGKILL)
                        process.wait(timeout=5)
                    raise SmokeFailure("gfvpn-timeout") from None
                output.seek(0)
                lines = output.read(8193)
                require(len(lines) <= 8192)
                if result != 0:
                    for line in lines.splitlines():
                        match = re.fullmatch(rb"OZERO_INSTALLED_GFVPN_FAILED stage=([a-z-]+)", line)
                        if match:
                            name = "gfvpn-" + match.group(1).decode("ascii")
                            if name in FAILURE_STAGES:
                                raise SmokeFailure(name)
                    raise SmokeFailure("gfvpn-smoke")
                require(b"OZERO_INSTALLED_GFVPN_VLESS_OK" in lines.splitlines())
    progress["cycles"] = 2


def run_scenarios(uid, launcher):
    progress = {"cycles": 0}
    gf_progress = {"cycles": 0}
    scenarios = [
        {"engine": "byedpi", "level": "installed-helper-native", "status": "failed"},
        {"engine": "sing-box", "level": "installed-native-socks", "status": "failed",
         "cycles": 0},
        {"engine": "gfvpn", "level": "installed-vless-tcp-peer", "status": "failed",
         "cycles": 0},
    ]
    for scenario, exercise in zip(scenarios, (
        lambda: exercise_byedpi(uid), lambda: exercise_singbox(uid, progress),
        lambda: exercise_gfvpn(uid, launcher, gf_progress),
    )):
        failure_stage = "internal"
        try:
            exercise()
            scenario["status"] = "passed"
        except SmokeFailure as failure:
            if failure.stage in FAILURE_STAGES:
                failure_stage = failure.stage
        except Exception:
            # Child output, addresses and exception details must remain private.
            pass
        if scenario["engine"] == "sing-box":
            scenario["cycles"] = progress["cycles"]
        if scenario["engine"] == "gfvpn":
            scenario["cycles"] = gf_progress["cycles"]
        traffic = " controlled VLESS/TCP peer" if scenario["engine"] == "gfvpn" else " external HTTPS"
        print("Installed " + scenario["engine"] + traffic + ": " + scenario["status"]
              + ("" if scenario["status"] == "passed" else " stage=" + failure_stage))
    return scenarios


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sha", required=True)
    parser.add_argument("--launcher", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if not re.fullmatch(r"[0-9a-f]{40}", args.sha):
        parser.error("Expected a full lowercase commit SHA")
    try:
        with stage("preflight"):
            require(os.geteuid() == 0 and os.environ.get("GITHUB_ACTIONS") == "true")
            raw_uid = os.environ.get("SUDO_UID", "")
            require(raw_uid.isdecimal() and int(raw_uid) > 0)
    except SmokeFailure:
        scenarios = [
            {"engine": "byedpi", "level": "installed-helper-native", "status": "failed"},
            {"engine": "sing-box", "level": "installed-native-socks", "status": "failed",
             "cycles": 0},
            {"engine": "gfvpn", "level": "installed-vless-tcp-peer", "status": "failed",
             "cycles": 0},
        ]
        print("Installed live traffic: failed stage=preflight")
    else:
        scenarios = run_scenarios(int(raw_uid), args.launcher)
    report = {"schemaVersion": 1, "sha": args.sha, "scenarios": scenarios}
    args.output.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    return 0 if all(s["status"] == "passed" for s in scenarios) else 1


if __name__ == "__main__":
    sys.exit(main())
