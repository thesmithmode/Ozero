#!/usr/bin/env python3
"""Verify live TUN traffic is classified by sing-box process, domain, and IP rules."""

import argparse
import ctypes
import json
import os
from pathlib import Path
import re
import shutil
import socket
import socketserver
import subprocess
import tempfile
import threading
import time
import uuid


INTERFACE_PREFIX = "ozroute-"
INTERFACE = None
DESTINATION = "203.0.113.77"
UNMATCHED_DESTINATION = "203.0.113.78"
DESTINATION_PORT = 18443
DOMAIN = "priority.test"
FAKEIP_RANGE = "198.18.0.0/15"
DNS_TARGET = "192.0.2.53"
TUN_IPV4_ADDRESS = "172.19.0.1"
TUN_IPV4_PREFIX_LENGTH = 30
MARKERS = {
    "process": b"route-marker-process",
    "domain": b"route-marker-domain",
}
AUTH_OUTBOUND_FIXTURE = Path(__file__).resolve().parents[1] / "src/test/resources/singbox-authenticated-socks-outbound.json"


def read_exact(connection, count):
    result = bytearray()
    while len(result) < count:
        chunk = connection.recv(count - len(result))
        if not chunk:
            raise OSError("SOCKS client closed during handshake")
        result.extend(chunk)
    return bytes(result)


class MarkerServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, address, marker, credentials=None):
        self.marker = marker
        self.credentials = credentials
        self.traffic_received = threading.Event()
        super().__init__(address, MarkerHandler)


class MarkerHandler(socketserver.BaseRequestHandler):
    def handle(self):
        client = self.request
        client.settimeout(8)
        if not self.negotiate(client) or not self.connect(client):
            return
        request = bytearray()
        while b"\r\n\r\n" not in request:
            chunk = client.recv(4096)
            if not chunk or len(request) + len(chunk) > 16384:
                return
            request.extend(chunk)
        body = self.server.marker
        self.server.traffic_received.set()
        client.sendall(
            b"HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nConnection: close\r\nContent-Length: "
            + str(len(body)).encode("ascii")
            + b"\r\n\r\n"
            + body
        )

    def negotiate(self, client):
        version, method_count = read_exact(client, 2)
        if version != 5:
            return
        methods = read_exact(client, method_count)
        method = 2 if self.server.credentials is not None else 0
        if method not in methods:
            client.sendall(b"\x05\xff")
            return
        client.sendall(bytes((5, method)))
        if method == 2:
            auth_version, username_length = read_exact(client, 2)
            username = read_exact(client, username_length)
            password = read_exact(client, read_exact(client, 1)[0])
            if auth_version != 1 or not username or not password or (username, password) != self.server.credentials:
                client.sendall(b"\x01\x01")
                return
            client.sendall(b"\x01\x00")
        return True

    def connect(self, client):
        version, command, reserved, address_type = read_exact(client, 4)
        if version != 5 or command != 1 or reserved != 0:
            return
        if address_type == 1:
            read_exact(client, 4)
        elif address_type == 3:
            read_exact(client, read_exact(client, 1)[0])
        elif address_type == 4:
            read_exact(client, 16)
        else:
            return
        read_exact(client, 2)
        client.sendall(b"\x05\x00\x00\x01\x7f\x00\x00\x01\x00\x00")
        return True


def run(command, *, check=True):
    return subprocess.run(command, check=check, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)


def powershell(script, *, check=True):
    return run(["powershell", "-NoProfile", "-NonInteractive", "-Command", script], check=check)


def windows_fixture_tun_state():
    # Inspect only this run's generated alias and the single address requested on its interface.
    if not re.fullmatch(r"ozroute-[a-f0-9]{6}", INTERFACE or ""):
        return "unavailable"
    script = (
        f"$alias = '{INTERFACE}'; $address = '{TUN_IPV4_ADDRESS}'; $prefix = {TUN_IPV4_PREFIX_LENGTH}; "
        r"""
        $ErrorActionPreference = 'Stop'
        try { $adapter = @(Get-NetAdapter -Name $alias -IncludeHidden) }
        catch {
            if ($_.FullyQualifiedErrorId -notlike 'CmdletizationQuery_NotFound*') { throw }
            $adapter = @()
        }
        if ($adapter.Count -eq 0) { 'no-adapter'; exit }
        if ($adapter.Count -ne 1 -or $adapter[0].Name -ne $alias) { 'unavailable'; exit }
        try {
            $rows = @(Get-NetIPAddress -InterfaceIndex $adapter[0].ifIndex -IPAddress $address -AddressFamily IPv4 -PolicyStore ActiveStore)
        } catch {
            if ($_.FullyQualifiedErrorId -notlike 'CmdletizationQuery_NotFound*') { throw }
            $rows = @()
        }
        if ($rows.Count -eq 0) { 'no-address' }
        elseif ($rows.Count -ne 1) { 'multiple' }
        elseif ($rows[0].PrefixLength -ne $prefix) { 'other-prefix' }
        elseif ($rows[0].AddressState -eq 'Preferred') { 'preferred' }
        elseif ($rows[0].AddressState -eq 'Tentative') { 'tentative' }
        elseif ($rows[0].AddressState -eq 'Duplicate') { 'duplicate' }
        else { 'other-state' }
        """
    )
    try:
        result = subprocess.run(
            ["powershell", "-NoProfile", "-NonInteractive", "-Command", script],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=5, check=False,
        )
    except (OSError, subprocess.TimeoutExpired):
        return "unavailable"
    known = (b"no-adapter", b"no-address", b"multiple", b"other-prefix", b"preferred", b"tentative", b"duplicate", b"other-state")
    value = result.stdout.strip()
    return value.decode("ascii") if result.returncode == 0 and value in known else "unavailable"


def observe_fixture_tun(phase):
    if os.name == "nt":
        print(f"Smoke TUN {phase}: {windows_fixture_tun_state()}", flush=True)


def interface_ready(process, log_file):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        if process.poll() is not None:
            log_file.flush()
            log_file.seek(0)
            output = log_file.read().decode("utf-8", errors="replace")[-8000:]
            raise RuntimeError(f"sing-box exited before TUN initialization: {output}")
        if os.name == "nt":
            # A visible PnP device alone does not prove that sing-box configured its TUN.
            if "sing-box started (" not in recent_singbox_log(log_file):
                time.sleep(0.2)
                continue
            check = powershell(
                f"if (Get-NetAdapter -Name '{INTERFACE}' -ErrorAction SilentlyContinue) {{ exit 0 }}; exit 1",
                check=False,
            )
        else:
            check = run(["ip", "link", "show", "dev", INTERFACE], check=False)
        if check.returncode == 0 and process.poll() is None:
            return
        time.sleep(0.2)
    raise RuntimeError("sing-box did not create its TUN interface")


def ensure_windows_tun_address(owned_addresses, expected_index=0):
    if os.name != "nt":
        return
    if not expected_index and owned_addresses:
        expected_index = owned_addresses[0][2]
    result = powershell(
        "$ErrorActionPreference = 'Stop'; "
        f"$address = '{TUN_IPV4_ADDRESS}'; "
        f"$prefixLength = {TUN_IPV4_PREFIX_LENGTH}; "
        f"$alias = '{INTERFACE}'; "
        f"$expectedIndex = {expected_index}; "
        r"""
        $stage = 'adapter'
        try {
            $adapter = Get-NetAdapter -Name $alias -ErrorAction Stop
            if (@($adapter).Count -ne 1 -or $adapter.ifIndex -le 0) { throw 'adapter' }
            if ($expectedIndex -gt 0 -and $adapter.ifIndex -ne $expectedIndex) { throw 'adapter' }
            $stage = 'ipv4-ready'
            for ($i = 0; $i -lt 40; $i++) {
                $ipif = @(Get-NetIPInterface -InterfaceIndex $adapter.ifIndex -AddressFamily IPv4 -ErrorAction SilentlyContinue |
                    Where-Object { $_.InterfaceIndex -eq $adapter.ifIndex -and $_.InterfaceAlias -eq $alias })
                if ($ipif.Count -eq 1) { break }
                Start-Sleep -Milliseconds 200
            }
            if ($ipif.Count -ne 1) { throw 'ipv4-ready' }
            $stage = 'inspect'
            function Read-ExactAddress {
                $rows = @(Get-NetIPAddress -AddressFamily IPv4 -PolicyStore ActiveStore -ErrorAction Stop |
                    Where-Object { $_.IPAddress -eq $address })
                if ($rows.Count -eq 0) { return $false }
                $exact = @($rows | Where-Object {
                    $_.InterfaceIndex -eq $adapter.ifIndex -and $_.PrefixLength -eq $prefixLength -and
                    $_.InterfaceAlias -eq $alias -and $_.AddressState -notin @('Duplicate', 'Invalid')
                })
                if ($rows.Count -ne 1 -or $exact.Count -ne 1) { throw 'address-conflict' }
                return $true
            }
            $ownership = 'existing'
            if (-not (Read-ExactAddress)) {
                $stage = 'create'
                New-NetIPAddress -IPAddress $address -PrefixLength $prefixLength -InterfaceIndex $adapter.ifIndex -AddressFamily IPv4 -PolicyStore ActiveStore -ErrorAction Stop | Out-Null
                $ownership = 'created'
                Write-Output ('TUN_OWNED|{0}' -f $adapter.ifIndex)
            }
            $stage = 'verify'
            for ($i = 0; $i -lt 40; $i++) {
                if (Read-ExactAddress) {
                    Write-Output ('TUN_ADDRESS|{0}|{1}' -f $ownership, $adapter.ifIndex)
                    exit 0
                }
                Start-Sleep -Milliseconds 200
            }
            throw 'verify'
        } catch {
            if ($_.Exception.Message -eq 'address-conflict') { $stage = 'address-conflict' }
            $win32 = 0
            if ($_.FullyQualifiedErrorId -match 'Windows System Error (\d+)') { $win32 = $Matches[1] }
            Write-Output ('TUN_FAILURE|{0}|{1}|{2}|{3}' -f $stage, [int]$_.CategoryInfo.Category, $_.Exception.HResult, $win32)
            exit 1
        }
        """,
        check=False,
    )
    validate_windows_tun_address_result(result, owned_addresses, expected_index)


def validate_windows_tun_address_result(result, owned_addresses, expected_index):
    # Register cleanup even if the post-create query failed. Never echo the PowerShell script or raw output.
    created = re.findall(r"(?m)^TUN_OWNED\|([1-9][0-9]{0,9})\r?$", result.stdout)
    if len(created) == 1:
        entry = (TUN_IPV4_ADDRESS, TUN_IPV4_PREFIX_LENGTH, int(created[0]))
        if entry not in owned_addresses:
            owned_addresses.append(entry)
    if result.returncode:
        raise_windows_tun_failure(result)
    validate_windows_tun_ownership(result, created, owned_addresses, expected_index)


def raise_windows_tun_failure(result):
    failure = re.search(
        r"(?m)^TUN_FAILURE\|(adapter|ipv4-ready|inspect|create|verify|address-conflict)\|"
        r"([0-9]{1,3})\|(-?[0-9]{1,10})\|([0-9]{1,10})\r?$",
        result.stdout,
    )
    if failure:
        stage, category, hresult, win32 = failure.groups()
        detail = f"stage={stage} category={category} hresult={hresult} win32={win32}"
    else:
        detail = "stage=powershell"
        for code in ("ParserError", "ParameterBindingException", "CommandNotFoundException", "UnauthorizedAccess"):
            if code in result.stderr:
                detail += f" category={code}"
                break
    raise RuntimeError(f"Windows smoke TUN IPv4 failed exit={result.returncode} {detail}")


def validate_windows_tun_ownership(result, created, owned_addresses, expected_index):
    result_lines = [line.strip() for line in result.stdout.splitlines() if line.strip().startswith("TUN_ADDRESS|")]
    if len(result_lines) != 1:
        raise RuntimeError("Windows did not confirm the smoke IPv4 address on its exact TUN adapter")
    fields = result_lines[0].split("|")
    interface_index = int(fields[2]) if len(fields) == 3 and fields[2].isdigit() else 0
    if interface_index <= 0 or fields[1] not in {"created", "existing"}:
        raise RuntimeError("Windows returned invalid smoke IPv4 address ownership metadata")
    if created != ([str(interface_index)] if fields[1] == "created" else []):
        raise RuntimeError("Windows returned inconsistent smoke IPv4 address ownership metadata")
    if expected_index and interface_index != expected_index:
        raise RuntimeError("Smoke TUN adapter identity changed after opening Wintun")
    if any(previous_index != interface_index for _, _, previous_index in owned_addresses):
        raise RuntimeError("Smoke TUN adapter identity changed after IPv4 assignment")


def open_windows_tun_adapter(wintun_path):
    # Let sing-box create its own device and address. Creating either twice can fail with
    # ERROR_ALREADY_EXISTS. Keep an independent reference until route and address cleanup.
    api = ctypes.WinDLL(wintun_path, use_last_error=True)
    api.WintunOpenAdapter.argtypes = [ctypes.c_wchar_p]
    api.WintunOpenAdapter.restype = ctypes.c_void_p
    api.WintunCloseAdapter.argtypes = [ctypes.c_void_p]
    api.WintunCloseAdapter.restype = None
    api.WintunGetAdapterLUID.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_uint64)]
    api.WintunGetAdapterLUID.restype = None
    adapter_handle = api.WintunOpenAdapter(INTERFACE)
    if not adapter_handle:
        raise ctypes.WinError(ctypes.get_last_error(), "WintunOpenAdapter failed")
    try:
        luid = ctypes.c_uint64()
        index = ctypes.c_uint32()
        api.WintunGetAdapterLUID(adapter_handle, ctypes.byref(luid))
        status = ctypes.windll.iphlpapi.ConvertInterfaceLuidToIndex(ctypes.byref(luid), ctypes.byref(index))
        if status != 0 or not index.value:
            raise RuntimeError(f"Cannot identify sing-box Wintun interface: status={status}")
        return api, adapter_handle, index.value
    except BaseException:
        api.WintunCloseAdapter(adapter_handle)
        raise


def install_route(owned_routes, owned_addresses, adapter_index):
    if os.name == "nt":
        if not adapter_index:
            raise RuntimeError("Missing sing-box Wintun adapter identity")
        ensure_windows_tun_address(owned_addresses, adapter_index)
        for prefix in (f"{DESTINATION}/32", f"{UNMATCHED_DESTINATION}/32", f"{DNS_TARGET}/32", FAKEIP_RANGE):
            powershell(
                "$ErrorActionPreference = 'Stop'; "
                f"$adapter = Get-NetAdapter -Name '{INTERFACE}' -ErrorAction Stop; "
                f"if ($adapter.ifIndex -ne {adapter_index}) {{ throw 'Smoke TUN identity changed before routing' }}; "
                f"New-NetRoute -DestinationPrefix '{prefix}' -InterfaceIndex $adapter.ifIndex "
                "-NextHop '0.0.0.0' -PolicyStore ActiveStore -RouteMetric 1 | Out-Null"
            )
            owned_routes.append((prefix, adapter_index))
    else:
        run(["ip", "link", "set", "dev", INTERFACE, "up"])
        for prefix in (f"{DESTINATION}/32", f"{UNMATCHED_DESTINATION}/32", f"{DNS_TARGET}/32", FAKEIP_RANGE):
            owned_routes.append(prefix)
            run(["ip", "route", "add", prefix, "dev", INTERFACE])


def remove_owned_windows_addresses(owned_addresses):
    for address, prefix_length, interface_index in reversed(owned_addresses):
        powershell(
            "$ErrorActionPreference = 'Stop'; "
            f"$adapter = Get-NetAdapter -Name '{INTERFACE}' -ErrorAction SilentlyContinue; "
            f"$interfaceIndex = {interface_index}; $address = '{address}'; $prefixLength = {prefix_length}; "
            "if (-not $adapter) { "
            "$remaining = @(Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue | "
            "Where-Object { $_.InterfaceIndex -eq $interfaceIndex -and $_.IPAddress -eq $address }); "
            "if ($remaining.Count -gt 0) { throw 'Smoke IPv4 address remains after its owning adapter disappeared' }; exit 0 }; "
            "if ($adapter.ifIndex -ne $interfaceIndex) { throw 'Smoke TUN adapter identity changed before address cleanup' }; "
            "$owned = @(Get-NetIPAddress -InterfaceIndex $interfaceIndex -AddressFamily IPv4 -ErrorAction SilentlyContinue | "
            "Where-Object { $_.IPAddress -eq $address -and $_.PrefixLength -eq $prefixLength }); "
            "$owned | Remove-NetIPAddress -Confirm:$false -ErrorAction Stop; "
            "$remaining = @(Get-NetIPAddress -InterfaceIndex $interfaceIndex -AddressFamily IPv4 -ErrorAction SilentlyContinue | "
            "Where-Object { $_.IPAddress -eq $address }); "
            "if ($remaining.Count -gt 0) { throw 'Owned smoke IPv4 address could not be removed' }; exit 0"
        )
    owned_addresses.clear()


def assert_route_unused():
    for prefix in (f"{DESTINATION}/32", f"{UNMATCHED_DESTINATION}/32", f"{DNS_TARGET}/32", FAKEIP_RANGE):
        if os.name == "nt":
            result = powershell(
                f"if (Get-NetRoute -DestinationPrefix '{prefix}' -ErrorAction SilentlyContinue) {{ exit 1 }}; exit 0",
                check=False,
            )
        else:
            result = run(["ip", "-4", "route", "show", "exact", prefix], check=False)
        if result.returncode != 0 or result.stdout.strip():
            raise RuntimeError("A smoke destination already has an OS route")


def assert_dns_target_uses_smoke_tun():
    if os.name != "nt":
        return
    result = powershell(
        f"$adapter = Get-NetAdapter -Name '{INTERFACE}' -ErrorAction Stop; "
        f"$found = Find-NetRoute -RemoteIPAddress '{DNS_TARGET}' -ErrorAction Stop; "
        "$route = $found.NetRoute | Select-Object -First 1; "
        "if ($null -eq $route) { $route = $found | Where-Object { "
        "$_.PSObject.Properties['DestinationPrefix'] -and $_.PSObject.Properties['NextHop'] "
        "-and $_.PSObject.Properties['RouteMetric'] } | Select-Object -First 1 }; "
        "if ($null -eq $route) { throw 'No route was selected for the smoke DNS target' }; "
        "if ($route.InterfaceIndex -ne $adapter.ifIndex) { "
        "throw ('Smoke DNS target selected interface {0}, expected TUN interface {1}' -f $route.InterfaceIndex, $adapter.ifIndex) "
        "}; Write-Output ('DNS_ROUTE|{0}|{1}' -f $route.InterfaceIndex, $route.DestinationPrefix)"
    )
    fields = result.stdout.strip().split("|")
    if len(fields) != 3 or fields[0] != "DNS_ROUTE" or fields[2] != f"{DNS_TARGET}/32":
        raise RuntimeError("Windows did not confirm the exact selected route for the smoke DNS target")


def assert_interface_unused():
    if os.name == "nt":
        result = powershell(
            f"if (Get-NetAdapter -Name '{INTERFACE}' -IncludeHidden -ErrorAction SilentlyContinue) {{ exit 1 }}; exit 0",
            check=False,
        )
        if result.returncode != 0:
            raise RuntimeError("The smoke TUN interface name is already in use")
    else:
        result = run(["ip", "link", "show", "dev", INTERFACE], check=False)
        if result.returncode == 0:
            raise RuntimeError("The smoke TUN interface name is already in use")


def remove_interface():
    if os.name == "nt":
        result = powershell(
            f"$adapter = Get-NetAdapter -Name '{INTERFACE}' -IncludeHidden -ErrorAction SilentlyContinue; "
            "if ($adapter) { "
                "$devices = @(Get-CimInstance -ClassName Win32_NetworkAdapter -Filter ('InterfaceIndex = ' + $adapter.ifIndex)); "
                "if ($devices.Count -ne 1) { throw 'Smoke Wintun adapter does not have one matching PnP device' }; "
                "$instanceId = $devices[0].PNPDeviceID; "
            "if ([string]::IsNullOrWhiteSpace($instanceId)) { throw 'Smoke Wintun adapter has no PnP identity' }; "
            "pnputil.exe /remove-device $instanceId | Out-Null; "
            "if ($LASTEXITCODE -ne 0) { throw 'Could not remove the smoke Wintun adapter' } }; "
            "exit 0",
        )
    else:
        run(["ip", "link", "del", "dev", INTERFACE], check=False)

    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        if os.name == "nt":
            check = powershell(
                f"if (Get-NetAdapter -Name '{INTERFACE}' -IncludeHidden -ErrorAction SilentlyContinue) {{ exit 1 }}; exit 0",
                check=False,
            )
        else:
            check = run(["ip", "link", "show", "dev", INTERFACE], check=False)
        if (os.name == "nt" and check.returncode == 0) or (os.name != "nt" and check.returncode != 0):
            return
        time.sleep(0.2)
    raise RuntimeError("The smoke TUN interface could not be removed")


def remove_route(owned_routes):
    for entry in reversed(owned_routes):
        if os.name == "nt":
            prefix, adapter_index = entry
            powershell(
                f"$adapter = Get-NetAdapter -Name '{INTERFACE}' -ErrorAction SilentlyContinue; "
                "if ($adapter) { "
                f"if ($adapter.ifIndex -ne {adapter_index}) {{ throw 'Smoke TUN identity changed before cleanup' }}; "
                f"Get-NetRoute -DestinationPrefix '{prefix}' -InterfaceIndex $adapter.ifIndex "
                "-ErrorAction SilentlyContinue | Remove-NetRoute -Confirm:$false -ErrorAction SilentlyContinue }; "
                f"if (Get-NetRoute -DestinationPrefix '{prefix}' -ErrorAction SilentlyContinue) {{ exit 1 }}; exit 0",
            )
        else:
            prefix = entry
            run(["ip", "route", "del", prefix, "dev", INTERFACE], check=False)
            result = run(["ip", "-4", "route", "show", "exact", prefix], check=False)
            if result.returncode != 0 or result.stdout.strip():
                raise RuntimeError("A smoke destination route could not be removed")


def request_with_python(port, host):
    with socket.create_connection((DESTINATION, port), timeout=8) as connection:
        connection.settimeout(8)
        connection.sendall(
            f"GET /traffic-check HTTP/1.1\r\nHost: {host}\r\nConnection: close\r\n\r\n".encode("ascii")
        )
        response = bytearray()
        while True:
            data = connection.recv(4096)
            if not data:
                break
            response.extend(data)
    return bytes(response)


def fake_ip(domain, query_type=1):
    transaction = 0x4F5A
    labels = b"".join(bytes([len(label)]) + label.encode("ascii") for label in domain.split(".")) + b"\x00"
    query = (
        transaction.to_bytes(2, "big")
        + b"\x01\x00\x00\x01\x00\x00\x00\x00\x00\x00"
        + labels
        + query_type.to_bytes(2, "big")
        + b"\x00\x01"
    )
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as connection:
        connection.settimeout(8)
        connection.bind((TUN_IPV4_ADDRESS, 0))
        connection.sendto(query, (DNS_TARGET, 53))
        try:
            response, _ = connection.recvfrom(4096)
        except TimeoutError as failure:
            raise TimeoutError("sing-box FakeIP DNS query received no response") from failure
    if len(response) < 12 or int.from_bytes(response[:2], "big") != transaction:
        raise RuntimeError("sing-box did not return a valid DNS response")
    if int.from_bytes(response[6:8], "big") < 1:
        raise RuntimeError("sing-box did not return a FakeIP answer")
    offset = 12
    while response[offset] != 0:
        offset += response[offset] + 1
    offset += 5
    answer_count = int.from_bytes(response[6:8], "big")
    for _ in range(answer_count):
        if response[offset] & 0xC0 == 0xC0:
            offset += 2
        else:
            while response[offset] != 0:
                offset += response[offset] + 1
            offset += 1
        record_type = int.from_bytes(response[offset:offset + 2], "big")
        data_length = int.from_bytes(response[offset + 8:offset + 10], "big")
        data = response[offset + 10:offset + 10 + data_length]
        offset += 10 + data_length
        if record_type == query_type and query_type == 1 and data_length == 4:
            return socket.inet_ntop(socket.AF_INET, data)
    raise RuntimeError("sing-box FakeIP response did not contain an IPv4 address")


def request_with_fakeip(port, domain):
    return request_to_address(fake_ip(domain), port, domain)


def request_to_address(address, port, host):
    with socket.create_connection((address, port), timeout=8) as connection:
        connection.settimeout(8)
        connection.sendall(
            f"GET /traffic-check HTTP/1.1\r\nHost: {host}\r\nConnection: close\r\n\r\n".encode("ascii")
        )
        response = bytearray()
        while True:
            data = connection.recv(4096)
            if not data:
                break
            response.extend(data)
    return bytes(response)


def request_with_curl(curl, port):
    command = [
        curl,
        "--silent",
        "--show-error",
        "--max-time",
        "8",
        "--noproxy",
        "*",
        "--resolve",
        f"{DOMAIN}:{port}:{DESTINATION}",
        f"http://{DOMAIN}:{port}/traffic-check",
    ]
    response = run(command, check=False)
    if response.returncode:
        raise RuntimeError(f"curl routing probe failed ({response.returncode}): {response.stderr.strip()}")
    return response.stdout.encode("utf-8")


def assert_marker(response, marker_name, selector=None):
    expected = MARKERS[marker_name]
    if not response.endswith(expected):
        context = f" for {selector}" if selector else ""
        raise RuntimeError(f"Expected {marker_name} routing marker{context}, received {response[-256:]!r}")


def recent_singbox_log(log_file, limit=8000):
    log_file.seek(0, os.SEEK_END)
    size = log_file.tell()
    log_file.seek(max(0, size - limit))
    return log_file.read(limit).decode("utf-8", errors="replace")


def print_recent_singbox_log(log_file, limit=8000):
    output = recent_singbox_log(log_file, limit)
    print("Recent sing-box debug log (bounded):")
    print(output or "<empty>")


def assert_blocked(process, address=DESTINATION):
    if process.poll() is not None:
        raise RuntimeError("sing-box exited before the IP blocking check")
    try:
        response = request_to_address(address, DESTINATION_PORT, address)
    except (OSError, TimeoutError):
        if process.poll() is not None:
            raise RuntimeError("sing-box exited during the IP blocking check")
        return
    if not response:
        return
    raise RuntimeError(f"Expected the IP rule to block traffic, received {response[-256:]!r}")


def stop_process(process):
    if process is None or process.poll() is not None:
        return
    process.terminate()
    try:
        process.wait(timeout=5)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=5)


def build_routing_config(curl, path_curl, auth_outbound, markers):
    policy_rules = [
        {
            "priority": 30,
            "match": {"process_name": [os.path.basename(curl)]},
            "action": "engine",
        },
        {
            "priority": 30,
            "match": {"process_path": [path_curl]},
            "action": "engine",
        },
        {"priority": 20, "match": {"domain": [DOMAIN]}, "action": "direct"},
        {"priority": 20, "match": {"ip_cidr": [f"{DESTINATION}/32"]}, "action": "direct"},
        {"priority": 10, "match": {"ip_cidr": [f"{DESTINATION}/32"]}, "action": "block"},
    ]
    policy_rules.sort(key=lambda rule: -rule["priority"])
    config = {
        "log": {"level": "debug"},
        "inbounds": [{
            "type": "tun",
            "tag": "test-tun",
            "interface_name": INTERFACE,
            "address": ["172.19.0.1/30"],
            "mtu": 1500,
            "auto_route": False,
            "dns_mode": "hijack",
            "stack": "system",
        }],
        "outbounds": [
            {**auth_outbound, "tag": "engine", "server_port": markers["process"].server_address[1]},
            {"type": "socks", "tag": "direct", "server": "127.0.0.1", "server_port": markers["domain"].server_address[1]},
            {"type": "block", "tag": "block"},
        ],
        "route": {
            # Mirror Ozero's production policy TUN config so sing-box
            # initializes the same interface/process discovery path.
            "auto_detect_interface": True,
            "find_process": True,
            "rules": [
                {"action": "sniff", "sniffer": ["http", "quic", "dns"]},
                {"protocol": ["dns"], "action": "hijack-dns"},
                {"port": [53], "action": "hijack-dns"},
                *[
                    {**rule["match"], "action": "route", "outbound": rule["action"]}
                    for rule in policy_rules[:2]
                ],
                {"ip_cidr": [FAKEIP_RANGE], "action": "resolve", "server": "hosts"},
                *[
                    {**rule["match"], "action": "route", "outbound": rule["action"]}
                    for rule in policy_rules[2:]
                ],
            ],
            "final": "block",
        },
        "dns": {
            "servers": [
                {"type": "fakeip", "tag": "fakeip", "inet4_range": FAKEIP_RANGE},
                {"type": "hosts", "tag": "hosts", "predefined": {DOMAIN: DESTINATION}},
            ],
            "rules": [{"domain": [DOMAIN], "action": "route", "server": "fakeip"}],
            "final": "hosts",
        },
    }
    return config


def validate_routing_config(config):
    route = config["route"]
    if route.get("find_process") is not True:
        raise RuntimeError("The smoke must enable sing-box process metadata lookup")
    if route.get("final") != "block":
        raise RuntimeError("The synthetic priority fixture must fail closed with final block")
    validate_process_rules(route)
    validate_direct_rules(route)


def validate_process_rules(route):
    process_name_rule = next((index for index, rule in enumerate(route["rules"]) if "process_name" in rule), None)
    process_path_rule = next((index for index, rule in enumerate(route["rules"]) if "process_path" in rule), None)
    domain_rule = next((index for index, rule in enumerate(route["rules"]) if rule.get("domain") == [DOMAIN]), None)
    if process_name_rule is None or process_path_rule is None or domain_rule is None:
        raise RuntimeError("The smoke must include both process-name and process-path routes")
    if process_name_rule >= domain_rule or process_path_rule >= domain_rule:
        raise RuntimeError("Higher-priority process routes must precede the same-domain direct route")
    if route["rules"][process_name_rule].get("outbound") != "engine" or \
            route["rules"][process_path_rule].get("outbound") != "engine":
        raise RuntimeError("Both process selectors must independently route through the engine outbound")


def validate_direct_rules(route):
    or_rules = [
        rule for rule in route["rules"]
        if rule.get("outbound") == "direct" and ("domain" in rule or "ip_cidr" in rule)
    ]
    if len(or_rules) != 2 or route["rules"].index(or_rules[0]) + 1 != route["rules"].index(or_rules[1]):
        raise RuntimeError("The OR group selectors must remain adjacent and share one action")


def verify_routing_traffic(process, curl, path_curl, markers):
    process_name_response = request_with_curl(curl, DESTINATION_PORT)
    process_path_response = request_with_curl(path_curl, DESTINATION_PORT)
    process_failures = []
    if not process_name_response.endswith(MARKERS["process"]):
        process_failures.append(f"process_name received {process_name_response[-256:]!r}")
    if not process_path_response.endswith(MARKERS["process"]):
        process_failures.append(f"process_path received {process_path_response[-256:]!r}")
    if process_failures:
        raise RuntimeError("Expected process routing marker; " + "; ".join(process_failures))
    if not markers["process"].traffic_received.is_set():
        raise RuntimeError("The authenticated SOCKS outbound did not receive traffic")
    assert_dns_target_uses_smoke_tun()
    try:
        fakeip_response = request_with_fakeip(DESTINATION_PORT, DOMAIN)
    except TimeoutError as failure:
        raise RuntimeError("The smoke FakeIP DNS probe timed out") from failure
    assert_marker(fakeip_response, "domain")
    raw_ip_response = request_to_address(DESTINATION, DESTINATION_PORT, DESTINATION)
    assert_marker(raw_ip_response, "domain", "overlapping first-match OR group")
    assert_blocked(process, UNMATCHED_DESTINATION)


def report_routing_failure(failure, log_file):
    print_recent_singbox_log(log_file)
    log_tail = recent_singbox_log(log_file, 2048).replace("\r", " ").replace("\n", " | ")
    detail = f"{type(failure).__name__}: {failure}; sing-box={log_tail}"[:4096]
    detail = detail.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
    print(f"::error title=Sing-box routing smoke::{detail}")


def cleanup_routing_smoke(process, owned_routes, owned_addresses, wintun_owner, interface_may_exist, log_file):
    try:
        stop_process(process)
    finally:
        try:
            if owned_routes:
                remove_route(owned_routes)
        finally:
            try:
                cleanup_routing_interface(owned_addresses, wintun_owner, interface_may_exist)
            finally:
                try:
                    assert_route_unused()
                finally:
                    log_file.close()


def cleanup_routing_interface(owned_addresses, wintun_owner, interface_may_exist):
    try:
        if owned_addresses:
            remove_owned_windows_addresses(owned_addresses)
    finally:
        try:
            if wintun_owner is not None:
                api, handle, _ = wintun_owner
                api.WintunCloseAdapter(handle)
        finally:
            try:
                if interface_may_exist:
                    remove_interface()
            finally:
                assert_interface_unused()


def start_marker_servers():
    # This fixture is checked against DesktopRoutingProxyTarget in the JVM tests.
    auth_outbound = json.loads(AUTH_OUTBOUND_FIXTURE.read_text(encoding="utf-8"))
    credentials = tuple(auth_outbound[key].encode("utf-8") for key in ("username", "password"))
    if auth_outbound["server"] != "127.0.0.1" or auth_outbound["version"] != "5" or not all(
        1 <= len(value) <= 255 for value in credentials
    ):
        raise RuntimeError("Invalid authenticated SOCKS smoke fixture")
    markers = {
        name: MarkerServer(("127.0.0.1", 0), marker, credentials if name == "process" else None)
        for name, marker in MARKERS.items()
    }
    for server in markers.values():
        threading.Thread(target=server.serve_forever, daemon=True).start()
    return markers, auth_outbound


def prepare_linux_tun():
    # Ozero's helper owns and configures the Linux TUN before
    # sing-box starts. Recreate that startup order so its
    # process searcher sees the TUN address during discovery.
    run(["ip", "tuntap", "add", "dev", INTERFACE, "mode", "tun"])
    run([
        "ip", "address", "add",
        f"{TUN_IPV4_ADDRESS}/{TUN_IPV4_PREFIX_LENGTH}",
        "dev", INTERFACE,
    ])
    run(["ip", "link", "set", "dev", INTERFACE, "up"])


def run_routing_smoke(singbox, wintun, curl, markers, auth_outbound):
    process = None
    with tempfile.TemporaryDirectory(prefix="ozero-singbox-route-smoke-") as directory:
        log_path = os.path.join(directory, "sing-box.log")
        config_path = os.path.join(directory, "config.json")
        path_curl_name = "ozero-path-curl.exe" if os.name == "nt" else "ozero-path-curl"
        path_curl = os.path.realpath(os.path.join(directory, path_curl_name))
        shutil.copy2(curl, path_curl)
        config = build_routing_config(curl, path_curl, auth_outbound, markers)
        validate_routing_config(config)
        with open(config_path, "w", encoding="utf-8") as output:
            json.dump(config, output)
        owned_routes = []
        owned_addresses = []
        wintun_owner = None
        interface_may_exist = False
        log_file = open(log_path, "w+b")
        try:
            assert_interface_unused()
            assert_route_unused()
            run([singbox, "check", "-c", config_path])
            interface_may_exist = True
            if os.name != "nt":
                prepare_linux_tun()
            observe_fixture_tun("before-start")
            # Keep the diagnostic reader independent of the process output cursor.
            with open(log_path, "ab") as writer:
                process = subprocess.Popen(
                    [singbox, "run", "-c", config_path],
                    stdin=subprocess.DEVNULL,
                    stdout=writer,
                    stderr=subprocess.STDOUT,
                    cwd=os.path.dirname(singbox) if os.name == "nt" else None,
                )
            try:
                interface_ready(process, log_file)
            finally:
                observe_fixture_tun("after-start")
            if os.name == "nt":
                wintun_owner = open_windows_tun_adapter(wintun)
            install_route(owned_routes, owned_addresses, wintun_owner[2] if wintun_owner else None)

            verify_routing_traffic(process, curl, path_curl, markers)
        except Exception as failure:
            report_routing_failure(failure, log_file)
            raise
        finally:
            cleanup_routing_smoke(process, owned_routes, owned_addresses, wintun_owner, interface_may_exist, log_file)


def main():
    global INTERFACE
    parser = argparse.ArgumentParser()
    parser.add_argument("--singbox", required=True)
    parser.add_argument("--wintun")
    args = parser.parse_args()
    if os.name == "nt":
        if not ctypes.windll.shell32.IsUserAnAdmin():
            raise SystemExit("Run the sing-box routing smoke test with administrator rights")
        if not args.wintun:
            raise SystemExit("--wintun is required for the Windows sing-box routing smoke")
    elif os.geteuid() != 0:
        raise SystemExit("Run the sing-box routing smoke test as root")

    singbox = os.path.abspath(args.singbox)
    # Wintun adapters persist after the process closes. A per-run alias avoids stale adapters
    # from an interrupted previous attempt blocking this run; the owned alias is removed below.
    INTERFACE = INTERFACE_PREFIX + uuid.uuid4().hex[:6]
    curl = shutil.which("curl")
    if not curl:
        raise SystemExit("curl is required for process-aware routing verification")
    curl = os.path.realpath(curl)
    markers, auth_outbound = start_marker_servers()

    try:
        run_routing_smoke(singbox, args.wintun, curl, markers, auth_outbound)
    finally:
        for server in markers.values():
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    try:
        main()
    except Exception as failure:
        detail = f"{type(failure).__name__}: {failure}"[:2048]
        detail = detail.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
        print(f"::error title=Sing-box routing smoke terminated::{detail}", flush=True)
        raise
