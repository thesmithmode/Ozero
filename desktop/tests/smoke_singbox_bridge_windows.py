#!/usr/bin/env python3
"""Prove sing-box Bridge sends and receives traffic through an isolated Wintun peer."""

import argparse
import ctypes
import ipaddress
import json
import os
import socket
import struct
import subprocess
import tempfile
import threading
import time


PEER_IPV4 = "192.0.2.2"
EGRESS_IPV4 = "192.0.2.1"
# TEST-NET, disjoint from the peer and CI runner private networking.
TUN_IPV4 = "192.0.2.5"
TUN_IPV4_PREFIX = "192.0.2.4/30"
FAKE_IPV4_RANGE = "198.18.0.0/15"
DNS_IPV4 = "192.0.2.53"
DOMAIN = "bridge.test"
PORT = 18443
REQUEST = b"ozero-windows-bridge-request"
RESPONSE = b"ozero-windows-bridge-peer-response"
ERROR_NO_MORE_ITEMS = 259
WAIT_OBJECT_0 = 0
WAIT_TIMEOUT = 258


def run(command, *, check=True):
    return subprocess.run(command, check=check, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)


def powershell(script, *, check=True):
    return run(["powershell", "-NoProfile", "-NonInteractive", "-Command", script], check=check)


def checksum(data):
    if len(data) & 1:
        data += b"\x00"
    total = sum(struct.unpack(f"!{len(data) // 2}H", data))
    total = (total & 0xFFFF) + (total >> 16)
    total = (total & 0xFFFF) + (total >> 16)
    return (~total) & 0xFFFF


def udp_reply(packet):
    if len(packet) < 28 or packet[0] >> 4 != 4:
        return None
    header_size = (packet[0] & 15) * 4
    total_size = struct.unpack_from("!H", packet, 2)[0]
    if header_size < 20 or total_size > len(packet) or total_size < header_size + 8:
        return None
    if packet[9] != socket.IPPROTO_UDP:
        return None
    source = packet[12:16]
    destination = packet[16:20]
    source_port, destination_port, udp_size, _ = struct.unpack_from("!HHHH", packet, header_size)
    if destination != socket.inet_aton(PEER_IPV4) or destination_port != PORT:
        return None
    if udp_size < 8 or header_size + udp_size > total_size:
        return None
    payload = packet[header_size + 8:header_size + udp_size]
    if payload != REQUEST:
        return None

    udp = bytearray(struct.pack("!HHHH", destination_port, source_port, 8 + len(RESPONSE), 0) + RESPONSE)
    pseudo = destination + source + bytes((0, socket.IPPROTO_UDP)) + struct.pack("!H", len(udp))
    udp_sum = checksum(pseudo + udp) or 0xFFFF
    struct.pack_into("!H", udp, 6, udp_sum)
    ip = bytearray(struct.pack(
        "!BBHHHBBH4s4s",
        0x45,
        0,
        20 + len(udp),
        0,
        0x4000,
        64,
        socket.IPPROTO_UDP,
        0,
        destination,
        source,
    ))
    struct.pack_into("!H", ip, 10, checksum(ip))
    return bytes(ip + udp)


class WintunPeer:
    def __init__(self, dll_path, adapter_name):
        self.api = ctypes.WinDLL(dll_path, use_last_error=True)
        self.adapter_name = adapter_name
        self.adapter = None
        self.session = None
        self.event = None
        self.stop_event = threading.Event()
        self.received = threading.Event()
        self.failure = None
        self.thread = None
        self._bind_api()

    def _bind_api(self):
        self.api.WintunCreateAdapter.argtypes = [ctypes.c_wchar_p, ctypes.c_wchar_p, ctypes.c_void_p]
        self.api.WintunCreateAdapter.restype = ctypes.c_void_p
        self.api.WintunCloseAdapter.argtypes = [ctypes.c_void_p]
        self.api.WintunStartSession.argtypes = [ctypes.c_void_p, ctypes.c_uint32]
        self.api.WintunStartSession.restype = ctypes.c_void_p
        self.api.WintunEndSession.argtypes = [ctypes.c_void_p]
        self.api.WintunGetReadWaitEvent.argtypes = [ctypes.c_void_p]
        self.api.WintunGetReadWaitEvent.restype = ctypes.c_void_p
        self.api.WintunReceivePacket.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_uint32)]
        self.api.WintunReceivePacket.restype = ctypes.POINTER(ctypes.c_ubyte)
        self.api.WintunReleaseReceivePacket.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_ubyte)]
        self.api.WintunAllocateSendPacket.argtypes = [ctypes.c_void_p, ctypes.c_uint32]
        self.api.WintunAllocateSendPacket.restype = ctypes.POINTER(ctypes.c_ubyte)
        self.api.WintunSendPacket.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_ubyte)]
        self.kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        self.kernel32.WaitForSingleObject.argtypes = [ctypes.c_void_p, ctypes.c_uint32]
        self.kernel32.WaitForSingleObject.restype = ctypes.c_uint32

    def open(self):
        self.adapter = self.api.WintunCreateAdapter(self.adapter_name, "Ozero isolated Bridge smoke", None)
        if not self.adapter:
            raise ctypes.WinError(ctypes.get_last_error(), "WintunCreateAdapter failed")
        self.session = self.api.WintunStartSession(self.adapter, 0x200000)
        if not self.session:
            code = ctypes.get_last_error()
            self.close()
            raise ctypes.WinError(code, "WintunStartSession failed")
        self.event = self.api.WintunGetReadWaitEvent(self.session)
        if not self.event:
            self.close()
            raise ctypes.WinError(ctypes.get_last_error(), "WintunGetReadWaitEvent failed")
        self.thread = threading.Thread(target=self._serve, daemon=True)
        self.thread.start()

    def _serve(self):
        try:
            while not self.stop_event.is_set():
                result = self.kernel32.WaitForSingleObject(self.event, 200)
                if result == WAIT_TIMEOUT:
                    continue
                if result != WAIT_OBJECT_0:
                    raise ctypes.WinError(ctypes.get_last_error(), "Wintun peer wait failed")
                self._drain_packets()
        except BaseException as error:
            self.failure = error
            self.stop_event.set()

    def _drain_packets(self):
        while True:
            size = ctypes.c_uint32()
            packet = self.api.WintunReceivePacket(self.session, ctypes.byref(size))
            if not packet:
                code = ctypes.get_last_error()
                if code == ERROR_NO_MORE_ITEMS:
                    break
                raise ctypes.WinError(code, "WintunReceivePacket failed")
            try:
                data = ctypes.string_at(packet, size.value)
            finally:
                self.api.WintunReleaseReceivePacket(self.session, packet)
            reply = udp_reply(data)
            if reply:
                self._send_reply(reply)

    def _send_reply(self, reply):
        self.received.set()
        outgoing = self.api.WintunAllocateSendPacket(self.session, len(reply))
        if not outgoing:
            raise ctypes.WinError(ctypes.get_last_error(), "WintunAllocateSendPacket failed")
        ctypes.memmove(outgoing, reply, len(reply))
        self.api.WintunSendPacket(self.session, outgoing)

    def close(self):
        self.stop_event.set()
        if self.thread and self.thread.is_alive():
            self.thread.join(timeout=3)
        if self.session:
            self.api.WintunEndSession(self.session)
            self.session = None
        if self.adapter:
            self.api.WintunCloseAdapter(self.adapter)
            self.adapter = None


def build_config(tun_name, egress_name):
    return {
        "log": {"level": "warn"},
        "inbounds": [{
            "type": "tun",
            "tag": "fakeip-tun",
            "interface_name": tun_name,
            "address": [f"{TUN_IPV4}/30"],
            "mtu": 1500,
            "auto_route": False,
            "dns_mode": "hijack",
            "stack": "system",
        }],
        "outbounds": [
            {"type": "bridge", "tag": "bridge", "interface": egress_name},
            {"type": "block", "tag": "block"},
        ],
        "route": {
            "rules": [
                {"port": [53], "action": "hijack-dns"},
                {"action": "resolve", "server": "hosts", "strategy": "ipv4_only"},
                {
                    "domain": [DOMAIN],
                    "action": "route",
                    "outbound": "bridge",
                    "preferred_by": ["bridge"],
                },
                {"ip_cidr": [FAKE_IPV4_RANGE], "action": "reject"},
            ],
            "final": "block",
        },
        "dns": {
            "servers": [
                {"type": "fakeip", "tag": "fakeip", "inet4_range": FAKE_IPV4_RANGE},
                {"type": "hosts", "tag": "hosts", "predefined": {DOMAIN: [PEER_IPV4]}},
            ],
            "rules": [{"domain": [DOMAIN], "action": "route", "server": "fakeip"}],
            "final": "hosts",
        },
    }


def assert_admin():
    if not ctypes.windll.shell32.IsUserAnAdmin():
        raise SystemExit("Run the Windows Bridge traffic smoke as administrator")


def wait_adapter(name, timeout=12):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        result = powershell(
            f"if (Get-NetAdapter -Name '{name}' -ErrorAction SilentlyContinue) {{ exit 0 }}; exit 1",
            check=False,
        )
        if result.returncode == 0:
            return
        time.sleep(0.2)
    raise RuntimeError(f"Wintun adapter {name} did not become available")


def configure_address(name, address, prefix, route=None):
    script = (
        "$ErrorActionPreference='Stop'; "
        f"$adapter=Get-NetAdapter -Name '{name}' -ErrorAction Stop; "
        f"$existing=@(Get-NetIPAddress -IPAddress '{address}' -AddressFamily IPv4 -ErrorAction SilentlyContinue); "
        "$onAdapter=@($existing | Where-Object { $_.InterfaceIndex -eq $adapter.ifIndex }); "
        f"if ($existing.Count -gt 0) {{ if ($existing.Count -ne 1 -or $onAdapter.Count -ne 1 -or $onAdapter[0].PrefixLength -ne {prefix}) "
        "{ throw 'Address already exists outside the expected adapter or prefix' } } "
        "else { "
        f"New-NetIPAddress -IPAddress '{address}' -PrefixLength {prefix} "
        "-InterfaceIndex $adapter.ifIndex -AddressFamily IPv4 -PolicyStore ActiveStore | Out-Null }; "
    )
    if route:
        script += (
            f"New-NetRoute -DestinationPrefix '{route}' -InterfaceIndex $adapter.ifIndex "
            "-NextHop '0.0.0.0' -PolicyStore ActiveStore -RouteMetric 1 | Out-Null; "
        )
    result = powershell(script, check=False)
    if result.returncode != 0:
        details = " ".join((result.stdout + " " + result.stderr).split())
        details = details.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
        print(f"::error title=Windows Bridge address setup::{details[-2048:]}")
        raise RuntimeError(f"Wintun address setup failed: {details[-1500:]}")


def configure_route(name, prefix):
    powershell(
        "$ErrorActionPreference='Stop'; "
        f"$adapter=Get-NetAdapter -Name '{name}' -ErrorAction Stop; "
        f"New-NetRoute -DestinationPrefix '{prefix}' -InterfaceIndex $adapter.ifIndex "
        "-NextHop '0.0.0.0' -PolicyStore ActiveStore -RouteMetric 1 | Out-Null"
    )


def verify_dns_route(name, address):
    if not name.startswith("ozbt") or not name[4:].isalnum():
        raise ValueError("Invalid Windows Bridge smoke TUN adapter name")
    parsed_address = ipaddress.ip_address(address)
    if parsed_address.version != 4:
        raise ValueError("Windows Bridge smoke DNS route must use IPv4")
    prefix = f"{parsed_address}/32"
    script = (
        "$ErrorActionPreference='Stop'; "
        f"$adapter=Get-NetAdapter -Name '{name}' -ErrorAction Stop; "
        f"$routes=@(Get-NetRoute -DestinationPrefix '{prefix}' -AddressFamily IPv4 "
        "-PolicyStore ActiveStore -ErrorAction SilentlyContinue); "
        f"$selected=Find-NetRoute -RemoteIPAddress '{parsed_address}' -ErrorAction Stop; "
        "$routeState=@($routes | ForEach-Object { "
        "@{interfaceIndex=[int]$_.InterfaceIndex;nextHop=[string]$_.NextHop;routeMetric=[int]$_.RouteMetric} "
        "}); "
        "$state=@{expectedInterfaceIndex=[int]$adapter.ifIndex; "
        "selectedInterfaceIndex=[int]$selected[0].InterfaceIndex; routes=$routeState}; "
        "$state | ConvertTo-Json -Compress -Depth 3; "
        "if ($selected[0].InterfaceIndex -ne $adapter.ifIndex -or $routes.Count -ne 1 -or "
        "$routes[0].InterfaceIndex -ne $adapter.ifIndex -or $routes[0].NextHop -ne '0.0.0.0') { exit 2 }; exit 0"
    )
    result = powershell(script, check=False)
    validate_dns_route_result(result)


def validate_dns_route_result(result):
    try:
        state = json.loads(result.stdout)
    except (TypeError, ValueError):
        state = {}
    expected_index = _positive_int(state.get("expectedInterfaceIndex"))
    selected_index = _positive_int(state.get("selectedInterfaceIndex"))
    routes = state.get("routes")
    safe_routes = []
    if isinstance(routes, list):
        for route in routes[:4]:
            if not isinstance(route, dict):
                continue
            safe_routes.append({
                "interfaceIndex": _positive_int(route.get("interfaceIndex")),
                "nextHop": "0.0.0.0" if route.get("nextHop") == "0.0.0.0" else "non-zero",
                "routeMetric": _nonnegative_int(route.get("routeMetric")),
            })
    exact_route = (
        len(safe_routes) == 1
        and expected_index is not None
        and safe_routes[0]["interfaceIndex"] == expected_index
        and safe_routes[0]["nextHop"] == "0.0.0.0"
    )
    if expected_index is None or selected_index != expected_index:
        raise RuntimeError(
            "The Windows DNS route selected interface " + str(selected_index) +
            " instead of expected " + str(expected_index) +
            "; route state: " + json.dumps(safe_routes, sort_keys=True)
        )
    if result.returncode != 0 or not exact_route:
        raise RuntimeError(
            "The exact DNS route is not owned by the expected tunnel; route state: " +
            json.dumps(safe_routes, sort_keys=True)
        )


def _positive_int(value):
    if isinstance(value, int) and not isinstance(value, bool) and value > 0:
        return value
    return None


def _nonnegative_int(value):
    if isinstance(value, int) and not isinstance(value, bool) and value >= 0:
        return value
    return None


def remove_network_state(tun_name, peer_name):
    script = (
        "$ErrorActionPreference='SilentlyContinue'; "
        f"foreach ($name in @('{tun_name}','{peer_name}')) {{ "
        "$adapter=Get-NetAdapter -Name $name; if ($adapter) { "
        "Get-NetRoute -InterfaceIndex $adapter.ifIndex -PolicyStore ActiveStore | "
        "Remove-NetRoute -Confirm:$false; "
        "Get-NetIPAddress -InterfaceIndex $adapter.ifIndex -AddressFamily IPv4 | "
        "Remove-NetIPAddress -Confirm:$false; } }; "
    )
    powershell(script, check=False)


def remove_wintun_adapter(name):
    # WintunCloseAdapter only releases the handle. Remove the exact PnP device
    # created by this smoke so repeated Actions runs do not leave adapters behind.
    script = (
        "$ErrorActionPreference='Stop'; "
        f"$adapter=Get-NetAdapter -Name '{name}' -ErrorAction SilentlyContinue; "
        "if ($adapter) { "
        "$devices=@(Get-CimInstance -ClassName Win32_NetworkAdapter -Filter ('InterfaceIndex = ' + $adapter.ifIndex)); "
        "if ($devices.Count -ne 1) { throw ('Expected one PnP adapter for interface index {0}, found {1}' -f $adapter.ifIndex, $devices.Count) }; "
        "$instanceId=$devices[0].PNPDeviceID; if (-not $instanceId) { throw 'Wintun PnP identity is missing' }; "
        "& pnputil.exe /remove-device $instanceId | Out-Null; "
        "if ($LASTEXITCODE -ne 0) { throw 'pnputil could not remove the temporary Wintun device' }; "
        "}; "
        "$deadline=(Get-Date).AddSeconds(8); "
        f"while ((Get-NetAdapter -Name '{name}' -ErrorAction SilentlyContinue) -and (Get-Date) -lt $deadline) {{ Start-Sleep -Milliseconds 100 }}; "
        f"if (Get-NetAdapter -Name '{name}' -ErrorAction SilentlyContinue) {{ exit 1 }}; exit 0"
    )
    result = powershell(script, check=False)
    if result.returncode != 0:
        details = " ".join((result.stdout + " " + result.stderr).split())
        details = details.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
        print(f"::error title=Windows Bridge Wintun cleanup::{details[-2048:]}")
        raise RuntimeError(f"Wintun adapter removal failed: {details[-1500:]}")


def assert_names_unused(tun_name, peer_name):
    # Distinct exits distinguish an occupied fixture from a shell failure without
    # enumerating unrelated host networking or changing cleanup behavior.
    probes = [
        ("adapter", "Get-NetAdapter -Name", tun_name),
        ("adapter", "Get-NetAdapter -Name", peer_name),
        ("route", "Get-NetRoute -DestinationPrefix", FAKE_IPV4_RANGE),
        ("route", "Get-NetRoute -DestinationPrefix", f"{DNS_IPV4}/32"),
        ("route", "Get-NetRoute -DestinationPrefix", "192.0.2.0/30"),
        ("route", "Get-NetRoute -DestinationPrefix", TUN_IPV4_PREFIX),
        ("address", "Get-NetIPAddress -IPAddress", PEER_IPV4),
        ("address", "Get-NetIPAddress -IPAddress", EGRESS_IPV4),
        ("address", "Get-NetIPAddress -IPAddress", TUN_IPV4),
    ]
    first_conflict = 11
    script = "".join(
        f"if ({query} '{value}' -ErrorAction SilentlyContinue) {{ exit {code} }}; "
        for code, (_, query, value) in enumerate(probes, start=first_conflict)
    )
    result = powershell(script + "exit 0", check=False)
    index = result.returncode - first_conflict
    if 0 <= index < len(probes):
        kind, _, value = probes[index]
        raise RuntimeError(f"Bridge smoke {kind} {value} is already in use")
    if result.returncode != 0:
        raise RuntimeError(f"Bridge smoke isolation query failed (PowerShell exit {result.returncode})")


def wait_interface(process, tun_name, log_file):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        if process.poll() is not None:
            log_file.flush()
            log_file.seek(0)
            output = log_file.read().decode("utf-8", errors="replace")[-8000:]
            raise RuntimeError(f"sing-box exited before TUN initialization: {output}")
        result = powershell(
            f"if (Get-NetAdapter -Name '{tun_name}' -ErrorAction SilentlyContinue) {{ exit 0 }}; exit 1",
            check=False,
        )
        if result.returncode == 0:
            return
        time.sleep(0.2)
    raise RuntimeError("sing-box did not create its TUN interface")


def fake_ip(process):
    transaction = 0x4F5A
    labels = b"".join(bytes((len(label),)) + label.encode("ascii") for label in DOMAIN.split(".")) + b"\x00"
    query = struct.pack("!HHHHHH", transaction, 0x0100, 1, 0, 0, 0) + labels + struct.pack("!HH", 1, 1)
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as connection:
        connection.settimeout(8)
        connection.sendto(query, (DNS_IPV4, 53))
        response, _ = connection.recvfrom(4096)
    if process.poll() is not None or len(response) < 12 or struct.unpack_from("!H", response)[0] != transaction:
        raise RuntimeError("sing-box did not return a valid FakeIP DNS response")
    answer_count = struct.unpack_from("!H", response, 6)[0]
    if answer_count < 1:
        raise RuntimeError("sing-box did not return a FakeIP answer")
    offset = 12
    while response[offset] != 0:
        offset += response[offset] + 1
    offset += 5
    for _ in range(answer_count):
        if response[offset] & 0xC0 == 0xC0:
            offset += 2
        else:
            while response[offset] != 0:
                offset += response[offset] + 1
            offset += 1
        record_type, _, _, size = struct.unpack_from("!HHIH", response, offset)
        offset += 10
        value = response[offset:offset + size]
        offset += size
        if record_type == 1 and size == 4:
            answer = socket.inet_ntop(socket.AF_INET, value)
            if ipaddress.ip_address(answer) in ipaddress.ip_network(FAKE_IPV4_RANGE):
                return answer
    raise RuntimeError("sing-box returned an address outside the configured FakeIP range")


def verify_bridge_traffic(singbox, peer):
    target = fake_ip(singbox)
    if singbox.poll() is not None:
        raise RuntimeError("sing-box exited before the UDP peer request")
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as client:
        client.settimeout(8)
        client.sendto(REQUEST, (target, PORT))
        response, _ = client.recvfrom(2048)
    if response != RESPONSE:
        raise RuntimeError(f"Unexpected response returned through Bridge: {response!r}")
    if not peer.received.wait(3):
        if peer.failure:
            raise RuntimeError(f"The isolated Wintun peer failed: {peer.failure}")
        raise RuntimeError("The isolated peer did not receive the Bridge UDP packet")
    if peer.failure:
        raise RuntimeError(f"The isolated Wintun peer failed: {peer.failure}")


def report_bridge_failure(failure, log_file):
    if log_file:
        log_file.flush()
        log_file.seek(0, os.SEEK_END)
        size = log_file.tell()
        log_file.seek(max(0, size - 2048))
        log_tail = log_file.read(2048).decode("utf-8", errors="replace")
    else:
        log_tail = ""
    detail = f"{type(failure).__name__}: {failure}; sing-box={log_tail}"[:4096]
    detail = detail.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
    print(f"::error title=Windows Bridge traffic smoke::{detail}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--singbox", required=True)
    parser.add_argument("--wintun", required=True)
    args = parser.parse_args()
    if os.name != "nt":
        raise SystemExit("This smoke only runs on Windows")
    assert_admin()
    if not os.path.isfile(args.singbox) or not os.path.isfile(args.wintun):
        raise SystemExit("sing-box or the pinned Wintun runtime is missing")

    suffix = f"{os.getpid() % 10000:04d}"
    tun_name = f"ozbt{suffix}"
    peer_name = f"ozbp{suffix}"
    assert_names_unused(tun_name, peer_name)

    peer = WintunPeer(os.path.abspath(args.wintun), peer_name)
    singbox = None
    log_file = None
    try:
        peer.open()
        wait_adapter(peer_name)
        configure_address(peer_name, EGRESS_IPV4, 30)

        config = build_config(tun_name, peer_name)
        with tempfile.TemporaryDirectory(prefix="ozero-bridge-win-") as directory:
            config_path = os.path.join(directory, "config.json")
            with open(config_path, "w", encoding="utf-8") as output:
                json.dump(config, output)
            run([os.path.abspath(args.singbox), "check", "-c", config_path])
            log_file = tempfile.TemporaryFile(mode="w+b")
            singbox = subprocess.Popen(
                [os.path.abspath(args.singbox), "run", "-c", config_path],
                stdin=subprocess.DEVNULL,
                stdout=log_file,
                stderr=subprocess.STDOUT,
                cwd=os.path.dirname(os.path.abspath(args.singbox)),
            )
            wait_interface(singbox, tun_name, log_file)
            configure_address(tun_name, TUN_IPV4, 30, FAKE_IPV4_RANGE)
            configure_route(tun_name, f"{DNS_IPV4}/32")
            verify_dns_route(tun_name, DNS_IPV4)

            verify_bridge_traffic(singbox, peer)
    except Exception as failure:
        report_bridge_failure(failure, log_file)
        raise
    finally:
        remove_network_state(tun_name, peer_name)
        if singbox and singbox.poll() is None:
            singbox.terminate()
            try:
                singbox.wait(timeout=5)
            except subprocess.TimeoutExpired:
                singbox.kill()
                singbox.wait(timeout=5)
        if log_file:
            log_file.close()
        peer.close()
        remove_wintun_adapter(peer_name)
        # sing-box may have created its adapter even when TUN initialization timed out.
        remove_wintun_adapter(tun_name)
        assert_names_unused(tun_name, peer_name)

    print("Windows Bridge sent a UDP packet to a distinct Wintun peer and returned the peer marker.")


if __name__ == "__main__":
    main()
