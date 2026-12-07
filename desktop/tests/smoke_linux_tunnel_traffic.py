#!/usr/bin/env python3
"""Exercise the packaged HEV TUN against an in-process SOCKS upstream."""

import argparse
import ctypes
import http.server
import json
import os
import select
import signal
import socket
import socketserver
import subprocess
import sys
import tempfile
import threading
import time
import uuid


DESTINATION = "203.0.113.7"
DESTINATION_IPV6 = "2001:db8::7"
INTERFACE = "ozero-v6"
BODY = b"ozero-hev-tun-traffic-ok"


def read_exact(stream, size):
    data = bytearray()
    while len(data) < size:
        chunk = stream.recv(size - len(data))
        if not chunk:
            raise OSError("SOCKS client closed during handshake")
        data.extend(chunk)
    return bytes(data)


class ResponseHandler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200)
        self.send_header("Content-Length", str(len(BODY)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(BODY)

    def log_message(self, *_args):
        pass


class UpstreamServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, address, target):
        self.target = target
        self.destination_families = set()
        super().__init__(address, SocksHandler)


class SocksHandler(socketserver.BaseRequestHandler):
    def handle(self):
        client = self.request
        client.settimeout(10)
        version, methods = read_exact(client, 2)
        if version != 5:
            return
        read_exact(client, methods)
        client.sendall(b"\x05\x00")
        version, command, reserved, address_type = read_exact(client, 4)
        if version != 5 or command != 1 or reserved != 0:
            return
        if address_type == 1:
            read_exact(client, 4)
            self.server.destination_families.add(4)
        elif address_type == 3:
            read_exact(client, read_exact(client, 1)[0])
            self.server.destination_families.add(0)
        elif address_type == 4:
            read_exact(client, 16)
            self.server.destination_families.add(6)
        else:
            return
        read_exact(client, 2)
        upstream = socket.create_connection(self.server.target, timeout=5)
        client.sendall(b"\x05\x00\x00\x01\x7f\x00\x00\x01\x00\x00")
        sockets = [client, upstream]
        try:
            while sockets:
                readable, _, _ = select.select(sockets, [], [], 10)
                if not readable:
                    return
                for source in readable:
                    payload = source.recv(65536)
                    if not payload:
                        return
                    destination = upstream if source is client else client
                    destination.sendall(payload)
        finally:
            upstream.close()


def run(command, *, check=True):
    result = subprocess.run(command, check=False, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if check and result.returncode != 0:
        raise RuntimeError(
            f"Command failed with exit code {result.returncode}: {command!r}\n"
            f"stdout:\n{result.stdout.strip()}\nstderr:\n{result.stderr.strip()}"
        )
    return result


def tail_process_log(process_log):
    process_log.flush()
    process_log.seek(max(0, process_log.tell() - 8192))
    return process_log.read().decode("utf-8", errors="replace").strip()


def wait_for_interface(process, executable, process_log):
    deadline = time.monotonic() + 15
    last_windows_state = None
    while time.monotonic() < deadline:
        if process.poll() is not None:
            output = tail_process_log(process_log)
            details = f" HEV output: {output}" if output else " HEV produced no diagnostic output."
            raise RuntimeError(
                f"HEV exited with code {process.returncode} before creating its TUN interface.{details}"
            )
        if os.name == "nt":
            result = run(
                [
                    "powershell",
                    "-NoProfile",
                    "-NonInteractive",
                    "-Command",
                    "$ErrorActionPreference = 'SilentlyContinue'; "
                    f"$adapter = Get-NetAdapter -Name '{INTERFACE}' -ErrorAction SilentlyContinue; "
                    "if (-not $adapter) { exit 1 }; "
                    "if ($adapter.Status -ne 'Up') { exit 2 }; "
                    "if (-not (Get-NetIPAddress -InterfaceIndex $adapter.ifIndex -AddressFamily IPv4 "
                    "-IPAddress '198.18.0.1' -ErrorAction SilentlyContinue)) { exit 3 }; "
                    "if (-not (Get-NetIPAddress -InterfaceIndex $adapter.ifIndex -AddressFamily IPv6 "
                    "-IPAddress 'fc00::1' -ErrorAction SilentlyContinue)) { exit 4 }; exit 0",
                ],
                check=False,
            )
            if result.returncode == 0:
                return
            last_windows_state = result.returncode
            time.sleep(0.2)
            continue
        result = run([executable, "-o", "link", "show", "dev", INTERFACE], check=False)
        if result.returncode == 0:
            return
        time.sleep(0.1)
    if os.name == "nt":
        failures = {
            1: "HEV did not create its Wintun adapter",
            2: "HEV Wintun adapter did not reach the Up state",
            3: "HEV Wintun adapter did not receive expected IPv4 address 198.18.0.1",
            4: "HEV Wintun adapter did not receive expected IPv6 address fc00::1",
        }
        reason = failures.get(last_windows_state, "HEV Windows tunnel readiness check failed")
        output = tail_process_log(process_log)
        details = f" HEV output: {output}" if output else " HEV produced no diagnostic output."
        raise RuntimeError(f"{reason}.{details}")
    raise RuntimeError("HEV did not create its tunnel interface")


def test_routes():
    return [f"{DESTINATION}/32", f"{DESTINATION_IPV6}/128"]


def assert_interface_unused(ip):
    if os.name == "nt":
        result = run(
            [
                "powershell",
                "-NoProfile",
                "-NonInteractive",
                "-Command",
                f"if (Get-NetAdapter -Name '{INTERFACE}' -IncludeHidden -ErrorAction SilentlyContinue) "
                "{ exit 1 }; exit 0",
            ],
            check=False,
        )
        if result.returncode != 0:
            raise RuntimeError("The smoke Wintun interface name is already in use")
    else:
        result = run([ip, "link", "show", "dev", INTERFACE], check=False)
        if result.returncode == 0:
            raise RuntimeError("The smoke TUN interface name is already in use")


def assert_test_route_unused(ip, prefix):
    if os.name == "nt":
        result = run(
            [
                "powershell",
                "-NoProfile",
                "-NonInteractive",
                "-Command",
                f"if (Get-NetRoute -DestinationPrefix '{prefix}' -PolicyStore ActiveStore "
                "-ErrorAction SilentlyContinue) { exit 1 }; exit 0",
            ],
            check=False,
        )
        if result.returncode != 0:
            raise RuntimeError("A smoke IPv4 or IPv6 destination already has an OS route")
    else:
        family = "-6" if ":" in prefix else "-4"
        result = run([ip, family, "route", "show", "exact", prefix], check=False)
        if result.returncode != 0 or result.stdout.strip():
            raise RuntimeError("A smoke IPv4 or IPv6 destination already has an OS route")


def add_test_routes(ip, owned_routes):
    for prefix in test_routes():
        assert_test_route_unused(ip, prefix)
        if os.name == "nt":
            next_hop = "::" if ":" in prefix else "0.0.0.0"
            run(
                [
                    "powershell",
                    "-NoProfile",
                    "-NonInteractive",
                    "-Command",
                    f"New-NetRoute -DestinationPrefix '{prefix}' -InterfaceAlias '{INTERFACE}' "
                    f"-NextHop '{next_hop}' -RouteMetric 50000 -PolicyStore ActiveStore | Out-Null",
                ]
            )
        else:
            family = "-6" if ":" in prefix else "-4"
            run([ip, family, "route", "add", prefix, "dev", INTERFACE])
        owned_routes.append(prefix)


def remove_test_route(ip, prefix):
    if os.name == "nt":
        next_hop = "::" if ":" in prefix else "0.0.0.0"
        run(
            [
                "powershell",
                "-NoProfile",
                "-NonInteractive",
                "-Command",
                f"$route = Get-NetRoute -DestinationPrefix '{prefix}' -InterfaceAlias '{INTERFACE}' "
                f"-NextHop '{next_hop}' -RouteMetric 50000 -PolicyStore ActiveStore "
                "-ErrorAction SilentlyContinue; if ($route) { Remove-NetRoute -InputObject $route "
                "-Confirm:$false -ErrorAction Stop }; if (Get-NetRoute -DestinationPrefix "
                f"'{prefix}' -InterfaceAlias '{INTERFACE}' -PolicyStore ActiveStore -ErrorAction "
                "SilentlyContinue) { exit 1 }; exit 0",
            ]
        )
    else:
        family = "-6" if ":" in prefix else "-4"
        run([ip, family, "route", "del", prefix, "dev", INTERFACE], check=False)
        remaining = run([ip, "-j", family, "route", "show", "exact", prefix], check=False)
        if remaining.returncode != 0:
            raise RuntimeError("A test IPv4 or IPv6 route state could not be verified")
        try:
            routes = json.loads(remaining.stdout)
        except json.JSONDecodeError as failure:
            raise RuntimeError("A test IPv4 or IPv6 route state could not be parsed") from failure
        if not isinstance(routes, list) or any(not isinstance(route, dict) for route in routes):
            raise RuntimeError("A test IPv4 or IPv6 route state could not be parsed")
        if any(route.get("dev") == INTERFACE for route in routes):
            raise RuntimeError("A test IPv4 or IPv6 route could not be removed")


def remove_test_interface(ip):
    if os.name == "nt":
        instance_id = windows_adapter_instance_id()
        if instance_id is None:
            return
        remove_windows_adapter(instance_id)
    else:
        run([ip, "link", "del", "dev", INTERFACE], check=False)
        result = run([ip, "link", "show", "dev", INTERFACE], check=False)
        if result.returncode == 0:
            raise RuntimeError("The smoke TUN interface could not be removed")


def windows_adapter_instance_id():
    command = (
        "$ErrorActionPreference = 'Stop'; "
        f"$adapters = @(Get-NetAdapter -Name '{INTERFACE}' -IncludeHidden -ErrorAction SilentlyContinue); "
        "if ($adapters.Count -eq 0) { Write-Output 'SMOKE_ADAPTER_MISSING'; exit 0 }; "
        "if ($adapters.Count -ne 1) { throw 'Smoke adapter lookup returned multiple adapters' }; "
        "$adapter = $adapters[0]; "
        "$devices = @(Get-CimInstance -ClassName Win32_NetworkAdapter "
        "-Filter ('InterfaceIndex = ' + $adapter.ifIndex)); "
        "if ($devices.Count -ne 1) { throw 'Smoke Wintun adapter does not have one matching PnP device' }; "
        "if ([string]::IsNullOrWhiteSpace([string]$adapter.InterfaceGuid) -or "
        "[string]::IsNullOrWhiteSpace([string]$devices[0].GUID)) { throw 'Smoke adapter identity is incomplete' }; "
        "if ([Guid]$adapter.InterfaceGuid -ne [Guid]$devices[0].GUID) "
        "{ throw 'CIM PnP device does not match the smoke adapter GUID' }; "
        "$instanceId = $devices[0].PNPDeviceID; if ([string]::IsNullOrWhiteSpace($instanceId)) "
        "{ throw 'Smoke Wintun adapter has no PnP identity' }; "
        "Write-Output ('SMOKE_INSTANCE|{0}' -f $instanceId)"
    )
    result = run(["powershell", "-NoProfile", "-NonInteractive", "-Command", command], check=False)
    if result.returncode != 0:
        details = " ".join((result.stdout + " " + result.stderr).split())
        details = details or "<no PowerShell output>"
        raise RuntimeError(f"PowerShell device lookup failed (exit {result.returncode}): {details[-1000:]}")
    if "SMOKE_ADAPTER_MISSING" in result.stdout.splitlines():
        return None
    instance_ids = [
        line.partition("|")[2].strip()
        for line in result.stdout.splitlines()
        if line.startswith("SMOKE_INSTANCE|") and line.partition("|")[2].strip()
    ]
    if len(instance_ids) != 1:
        raise RuntimeError("PowerShell device lookup did not return exactly one PnP device")
    return instance_ids[0]


def remove_windows_adapter(instance_id):
    removal = run(["pnputil.exe", "/remove-device", instance_id], check=False)
    escaped_id = instance_id.replace("'", "''")
    deadline = time.monotonic() + 20
    while time.monotonic() < deadline:
        if not windows_adapter_present() and not windows_pnp_device_present(escaped_id):
            return
        time.sleep(0.2)
    details = " ".join((removal.stdout + " " + removal.stderr).split())
    details = details.replace(instance_id, "<adapter>") or "<no pnputil output>"
    raise RuntimeError(
        f"The smoke Wintun adapter remains after PnP removal "
        f"(PnP removal exit {removal.returncode}): {details[-1000:]}"
    )


def windows_pnp_device_present(escaped_id):
    command = (
        "$ErrorActionPreference = 'Stop'; "
        f"$device = Get-PnpDevice -InstanceId '{escaped_id}' -PresentOnly -ErrorAction SilentlyContinue; "
        "if ($device) { Write-Output 'SMOKE_DEVICE_PRESENT' } else { Write-Output 'SMOKE_DEVICE_ABSENT' }"
    )
    result = run(["powershell", "-NoProfile", "-NonInteractive", "-Command", command], check=False)
    if result.returncode != 0:
        details = " ".join((result.stdout + " " + result.stderr).split()) or "<no PowerShell output>"
        raise RuntimeError(f"PowerShell PnP presence check failed (exit {result.returncode}): {details[-1000:]}")
    states = [
        line.strip()
        for line in result.stdout.splitlines()
        if line.strip() in {"SMOKE_DEVICE_PRESENT", "SMOKE_DEVICE_ABSENT"}
    ]
    if len(states) != 1:
        raise RuntimeError("PowerShell PnP presence check returned an invalid state")
    return states[0] == "SMOKE_DEVICE_PRESENT"


def windows_adapter_present():
    command = (
        "$ErrorActionPreference = 'Stop'; "
        f"$adapter = Get-NetAdapter -Name '{INTERFACE}' -IncludeHidden -ErrorAction SilentlyContinue; "
        "if ($adapter) { Write-Output 'SMOKE_ADAPTER_PRESENT'; exit 0 }; "
        "Write-Output 'SMOKE_ADAPTER_ABSENT'; exit 0"
    )
    result = run(["powershell", "-NoProfile", "-NonInteractive", "-Command", command], check=False)
    if result.returncode != 0:
        details = " ".join((result.stdout + " " + result.stderr).split()) or "<no PowerShell output>"
        raise RuntimeError(f"PowerShell adapter presence check failed (exit {result.returncode}): {details[-1000:]}")
    states = [
        line.strip()
        for line in result.stdout.splitlines()
        if line.strip() in {"SMOKE_ADAPTER_PRESENT", "SMOKE_ADAPTER_ABSENT"}
    ]
    if len(states) != 1:
        raise RuntimeError("PowerShell adapter presence check returned an invalid state")
    return states[0] == "SMOKE_ADAPTER_PRESENT"


def stop_tunnel_process(process):
    if process is None or process.poll() is not None:
        return
    if os.name == "nt":
        try:
            process.send_signal(signal.CTRL_BREAK_EVENT)
            process.wait(timeout=8)
            return
        except (OSError, subprocess.TimeoutExpired):
            process.terminate()
    else:
        process.terminate()
    try:
        process.wait(timeout=5)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=5)


def request_through_tun(destination, port):
    with socket.create_connection((destination, port), timeout=8) as connection:
        connection.settimeout(8)
        connection.sendall(b"GET /traffic-check HTTP/1.1\r\nHost: ozero.test\r\nConnection: close\r\n\r\n")
        response = bytearray()
        while True:
            chunk = connection.recv(4096)
            if not chunk:
                break
            response.extend(chunk)
    if not response.endswith(BODY):
        raise RuntimeError("HTTP response did not traverse HEV and the SOCKS upstream")


def report_github_actions_failure(failure):
    message = f"{type(failure).__name__}: {failure}"
    message = " ".join(message.split())
    if len(message) > 3600:
        message = message[:1750] + " ...<truncated>... " + message[-1750:]
    message = message.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
    print(f"::error title=Linux HEV smoke failed::{message}", file=sys.stderr, flush=True)


def main():
    global INTERFACE
    parser = argparse.ArgumentParser()
    parser.add_argument("--hev", required=True)
    parser.add_argument("--ip", default="ip")
    args = parser.parse_args()
    if os.name == "nt":
        if not ctypes.windll.shell32.IsUserAnAdmin():
            raise SystemExit("Run the Windows Wintun smoke test with administrator rights")
    elif os.geteuid() != 0:
        raise SystemExit("Run the Linux TUN smoke test as root")

    INTERFACE = "ozero-v6" + uuid.uuid4().hex[:6]
    assert_interface_unused(args.ip)
    assert_test_route_unused(args.ip, f"{DESTINATION}/32")
    assert_test_route_unused(args.ip, f"{DESTINATION_IPV6}/128")

    http_server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), ResponseHandler)
    threading.Thread(target=http_server.serve_forever, daemon=True).start()
    socks = UpstreamServer(("127.0.0.1", 0), http_server.server_address)
    threading.Thread(target=socks.serve_forever, daemon=True).start()
    process = None
    process_log = tempfile.TemporaryFile(mode="w+b")
    owned_routes = []
    try:
        with tempfile.TemporaryDirectory(prefix="ozero-hev-smoke-") as directory:
            config_path = os.path.join(directory, "hev.yaml")
            config_lines = [
                    "tunnel:",
                    f"  name: '{INTERFACE}'",
                    "  mtu: 1500",
                    "  ipv4: '198.18.0.1'",
                    "  ipv6: 'fc00::1'",
            ]
            if os.name == "nt":
                config_lines.append("  icmp: 'off'")
            else:
                config_lines.append("  icmp: 'off'")
            config_lines.extend(
                [
                    "socks5:",
                    "  address: '127.0.0.1'",
                    f"  port: {socks.server_address[1]}",
                    "  udp: 'tcp'",
                ]
            )
            if os.name != "nt":
                config_lines.append("  mark: 438")
            config_lines.extend(["misc:"])
            if os.name == "nt":
                config_lines.append("  task-stack-size: 81920")
                config_lines.append("  wintun-ring-capacity: 4194304")
                config_lines.append("  log-file: stdout")
                config_lines.append("  log-level: debug")
            else:
                config_lines.append("  log-file: null")
                config_lines.append("  log-level: error")
            config_lines.append("")
            config = "\n".join(config_lines)
            with open(config_path, "w", encoding="utf-8") as output:
                output.write(config)
            if os.name == "nt":
                command = [os.path.abspath(args.hev), os.path.abspath(config_path)]
            else:
                command = [args.hev, config_path]
            process = subprocess.Popen(
                command,
                stdin=subprocess.DEVNULL,
                stdout=process_log,
                stderr=subprocess.STDOUT,
                cwd=os.path.dirname(os.path.abspath(args.hev)) if os.name == "nt" else None,
                creationflags=subprocess.CREATE_NEW_PROCESS_GROUP if os.name == "nt" else 0,
            )
            wait_for_interface(process, args.ip, process_log)
            if os.name != "nt":
                run([args.ip, "link", "set", "dev", INTERFACE, "up"])
            add_test_routes(args.ip, owned_routes)
            for destination in (DESTINATION, DESTINATION_IPV6):
                try:
                    request_through_tun(destination, http_server.server_address[1])
                except Exception as failure:
                    output = tail_process_log(process_log)
                    details = f" HEV output: {output}" if output else " HEV produced no diagnostic output."
                    family = "IPv6" if ":" in destination else "IPv4"
                    raise RuntimeError(f"HEV {family} traffic to {destination} failed: {failure}.{details}") from failure
            if not {4, 6}.issubset(socks.destination_families):
                raise RuntimeError("HEV did not forward both IPv4 and IPv6 destinations to the SOCKS upstream")
    finally:
        cleanup_failures = []
        if process is not None:
            try:
                stop_tunnel_process(process)
            except Exception as failure:
                cleanup_failures.append(failure)
        for prefix in reversed(owned_routes):
            try:
                remove_test_route(args.ip, prefix)
            except Exception as failure:
                cleanup_failures.append(failure)
        try:
            remove_test_interface(args.ip)
        except Exception as failure:
            cleanup_failures.append(failure)
        socks.shutdown()
        socks.server_close()
        http_server.shutdown()
        http_server.server_close()
        process_log.close()
        if cleanup_failures:
            raise RuntimeError(
                "Smoke network cleanup failed: " + "; ".join(str(failure) for failure in cleanup_failures)
            )
    print("Real HEV IPv4 and IPv6 TUN traffic reached the local SOCKS upstream and HTTP endpoint.")


if __name__ == "__main__":
    try:
        main()
    except Exception as failure:
        report_github_actions_failure(failure)
        raise
