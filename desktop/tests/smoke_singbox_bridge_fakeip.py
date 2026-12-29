#!/usr/bin/env python3
"""Exercise sing-box 1.14 Bridge and FakeIP against an isolated Linux peer."""

import argparse
import ctypes
import importlib.machinery
import importlib.util
import ipaddress
import json
import os
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import time
from pathlib import Path


BRIDGE_DOMAIN = "a.test"
IP_DOMAIN = "b.test"
SNIFF_DOMAIN = "c.test"
DESTINATION_PORT = 18443
FAKE_IPV4_RANGE = "198.18.0.0/15"
FAKE_IPV6_RANGE = "2001:db8:100::/64"
DNS_IPV4 = "192.0.2.53"
DNS_IPV6 = "2001:db8:ffff::53"
# Keep the peer link clear of sing-box 1.14.6's allocated Bridge ports, which
# begin at 192.0.2.1 and 2001:db8::1.
PEER_IPV4 = "10.254.254.2"
HOST_IPV4 = "10.254.254.1"
PEER_IPV6 = "fd42:4242::2"
HOST_IPV6 = "fd42:4242::1"
BRIDGE_HOST_IPV4 = "192.0.2.1"
BRIDGE_HOST_IPV6 = "2001:db8::1"
TUN_IPV4 = "172.20.0.1/30"
TUN_IPV6 = "fd42:4243::1/126"
MARKER4 = b"ozero-bridge-fakeip-ipv4"
MARKER6 = b"ozero-bridge-fakeip-ipv6"
LINUX_DIAGNOSTIC_COMMAND_TIMEOUT_SECONDS = 1
MAX_LINUX_DIAGNOSTIC_COMMAND_CHARS = 900
MAX_LINUX_DIAGNOSTIC_CHARS = 28_000
MAX_PACKET_TRACE_EVENTS = 64
MAX_PACKET_TRACE_CHARS = 3_000
PACKET_TRACE_READY_TIMEOUT_SECONDS = 5

NETWORK_HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
NETWORK_HELPER_LOADER = importlib.machinery.SourceFileLoader(
    "ozero_bridge_network_helper", str(NETWORK_HELPER_PATH)
)
NETWORK_HELPER_SPEC = importlib.util.spec_from_loader(NETWORK_HELPER_LOADER.name, NETWORK_HELPER_LOADER)
NETWORK_HELPER = importlib.util.module_from_spec(NETWORK_HELPER_SPEC)
NETWORK_HELPER_LOADER.exec_module(NETWORK_HELPER)


def run(command, *, check=True):
    result = subprocess.run(command, check=False, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if check and result.returncode != 0:
        details = " ".join((result.stdout + " " + result.stderr).split())
        raise RuntimeError(
            f"Command {command!r} exited {result.returncode}: {details[-2000:]}"
        )
    return result


def build_config(tun_name, bridge_name, egress_interface, table_index, rule_index):
    return {
        "log": {"level": "debug"},
        "inbounds": [{
            "type": "tun",
            "tag": "fakeip-tun",
            "interface_name": tun_name,
            "address": [TUN_IPV4, TUN_IPV6],
            "mtu": 1500,
            "auto_route": False,
            "dns_mode": "hijack",
            "stack": "system",
        }],
        "outbounds": [
            {
                "type": "bridge",
                "tag": "bridge",
                "interface": egress_interface,
                "bridge_name": bridge_name,
                "iproute2_table_index": table_index,
                "iproute2_rule_index": rule_index,
            },
            {"type": "block", "tag": "block"},
        ],
        "route": {
            "rules": [
                {"protocol": ["dns"], "action": "hijack-dns"},
                {"port": [53], "action": "hijack-dns"},
                {"action": "resolve", "server": "hosts"},
                {
                    "domain": [BRIDGE_DOMAIN, SNIFF_DOMAIN],
                    "action": "route",
                    "outbound": "bridge",
                    "preferred_by": ["bridge"],
                },
                {"ip_cidr": [f"{PEER_IPV4}/32", f"{PEER_IPV6}/128"], "action": "reject"},
                {"ip_cidr": [FAKE_IPV4_RANGE, FAKE_IPV6_RANGE], "action": "reject"},
            ],
            "final": "block",
        },
        "dns": {
            "servers": [
                {
                    "type": "fakeip",
                    "tag": "fakeip",
                    "inet4_range": FAKE_IPV4_RANGE,
                    "inet6_range": FAKE_IPV6_RANGE,
                },
                {
                    "type": "hosts",
                    "tag": "hosts",
                    "predefined": {
                        BRIDGE_DOMAIN: [PEER_IPV4, PEER_IPV6],
                        IP_DOMAIN: [PEER_IPV4, PEER_IPV6],
                        SNIFF_DOMAIN: [PEER_IPV4, PEER_IPV6],
                    },
                },
            ],
            "rules": [{"domain": [BRIDGE_DOMAIN, IP_DOMAIN, SNIFF_DOMAIN], "action": "route", "server": "fakeip"}],
            "final": "hosts",
        },
    }


def bridge_tun_interface_name(bridge_name):
    """Return the Linux TUN name created by sing-box for a Bridge outbound."""
    return f"{bridge_name}0"


def dns_query(name, record_type, server_address):
    transaction = 0x4F5A
    labels = b"".join(bytes([len(label)]) + label.encode("ascii") for label in name.split(".")) + b"\x00"
    query = (
        struct.pack("!HHHHHH", transaction, 0x0100, 1, 0, 0, 0)
        + labels
        + struct.pack("!HH", record_type, 1)
    )
    family = socket.AF_INET6 if ":" in server_address else socket.AF_INET
    with socket.socket(family, socket.SOCK_DGRAM) as connection:
        connection.settimeout(8)
        connection.sendto(query, (server_address, 53))
        response, _ = connection.recvfrom(4096)
    if len(response) < 12 or struct.unpack("!H", response[:2])[0] != transaction:
        raise RuntimeError("sing-box did not return a valid DNS response")
    if struct.unpack("!H", response[6:8])[0] < 1:
        raise RuntimeError("sing-box did not return a FakeIP answer")
    offset = 12
    while response[offset] != 0:
        offset += response[offset] + 1
    offset += 5
    answer_count = struct.unpack("!H", response[6:8])[0]
    for _ in range(answer_count):
        if response[offset] & 0xC0 == 0xC0:
            offset += 2
        else:
            while response[offset] != 0:
                offset += response[offset] + 1
            offset += 1
        answer_type = struct.unpack("!H", response[offset:offset + 2])[0]
        size = struct.unpack("!H", response[offset + 8:offset + 10])[0]
        value = response[offset + 10:offset + 10 + size]
        offset += 10 + size
        if answer_type == record_type:
            expected_size = 4 if record_type == 1 else 16
            if size != expected_size:
                raise RuntimeError("FakeIP answer has an unexpected address size")
            return socket.inet_ntop(family, value)
    raise RuntimeError("sing-box FakeIP response did not contain the requested address family")


def fetch(address, host):
    family = socket.AF_INET6 if ":" in address else socket.AF_INET
    sockaddr = (address, DESTINATION_PORT, 0, 0) if family == socket.AF_INET6 else (address, DESTINATION_PORT)
    with socket.socket(family, socket.SOCK_STREAM) as connection:
        connection.settimeout(8)
        connection.connect(sockaddr)
        connection.sendall(
            f"GET /bridge-check HTTP/1.1\r\nHost: {host}\r\nConnection: close\r\n\r\n".encode("ascii")
        )
        response = bytearray()
        while True:
            chunk = connection.recv(4096)
            if not chunk:
                break
            response.extend(chunk)
    return bytes(response)


def recent_process_log(log_file, limit=4096):
    position = log_file.tell()
    log_file.flush()
    log_file.seek(0, os.SEEK_END)
    size = log_file.tell()
    log_file.seek(max(0, size - limit))
    output = log_file.read().decode("utf-8", errors="replace")
    log_file.seek(position)
    return " ".join(output.split())[-2048:] or "<empty>"


def tcp_network_header(frame):
    if len(frame) < 14:
        return None
    ether_type = struct.unpack("!H", frame[12:14])[0]
    network_offset = 14
    while ether_type in (0x8100, 0x88A8):
        if len(frame) < network_offset + 4:
            return None
        ether_type = struct.unpack("!H", frame[network_offset + 2:network_offset + 4])[0]
        network_offset += 4

    if ether_type == 0x0800:
        if len(frame) < network_offset + 20 or frame[network_offset + 9] != socket.IPPROTO_TCP:
            return None
        header_size = (frame[network_offset] & 0x0F) * 4
        fragment = struct.unpack("!H", frame[network_offset + 6:network_offset + 8])[0] & 0x1FFF
        if header_size < 20 or fragment != 0 or len(frame) < network_offset + header_size + 20:
            return None
        family = socket.AF_INET
        source_bytes = frame[network_offset + 12:network_offset + 16]
        destination_bytes = frame[network_offset + 16:network_offset + 20]
        transport_offset = network_offset + header_size
    elif ether_type == 0x86DD:
        if len(frame) < network_offset + 60 or frame[network_offset + 6] != socket.IPPROTO_TCP:
            return None
        family = socket.AF_INET6
        source_bytes = frame[network_offset + 8:network_offset + 24]
        destination_bytes = frame[network_offset + 24:network_offset + 40]
        transport_offset = network_offset + 40
    else:
        return None

    return family, source_bytes, destination_bytes, transport_offset


def summarize_tcp_frame(frame, interface, packet_type):
    network_header = tcp_network_header(frame)
    if network_header is None:
        return None
    family, source_bytes, destination_bytes, transport_offset = network_header
    source_port, destination_port = struct.unpack("!HH", frame[transport_offset:transport_offset + 4])
    if DESTINATION_PORT not in (source_port, destination_port):
        return None
    tcp_header_size = (frame[transport_offset + 12] >> 4) * 4
    if tcp_header_size < 20 or len(frame) < transport_offset + tcp_header_size:
        return None
    raw_flags = frame[transport_offset + 13]
    flags = [
        name for mask, name in (
            (0x02, "SYN"),
            (0x10, "ACK"),
            (0x01, "FIN"),
            (0x04, "RST"),
            (0x08, "PSH"),
            (0x20, "URG"),
            (0x40, "ECE"),
            (0x80, "CWR"),
        ) if raw_flags & mask
    ]
    direction = "outgoing" if packet_type == getattr(socket, "PACKET_OUTGOING", 4) else "incoming"
    source = socket.inet_ntop(family, source_bytes)
    destination = socket.inet_ntop(family, destination_bytes)
    return {
        "interface": interface,
        "direction": direction,
        "source": f"{source}:{source_port}",
        "destination": f"{destination}:{destination_port}",
        "flags": "+".join(flags) or "none",
    }


def packet_trace_worker(interface, readiness_file=None):
    if not hasattr(socket, "AF_PACKET"):
        raise RuntimeError("Linux packet capture is unavailable")
    protocol = socket.htons(0x0003)
    with socket.socket(socket.AF_PACKET, socket.SOCK_RAW, protocol) as capture:
        capture.bind((interface, protocol))
        capture.settimeout(0.25)
        if readiness_file is not None:
            Path(readiness_file).touch()
        events = 0
        while events < MAX_PACKET_TRACE_EVENTS:
            try:
                frame, address = capture.recvfrom(65535)
            except socket.timeout:
                continue
            summary = summarize_tcp_frame(frame, interface, address[2])
            if summary is not None:
                print(json.dumps(summary, sort_keys=True), flush=True)
                events += 1


def start_packet_trace(namespace, interface):
    output = tempfile.TemporaryFile(mode="w+b")
    readiness_descriptor, readiness_file = tempfile.mkstemp(prefix="ozero-packet-trace-ready-")
    os.close(readiness_descriptor)
    os.unlink(readiness_file)
    command = [
        sys.executable,
        os.path.abspath(__file__),
        "--packet-capture-interface",
        interface,
        "--packet-capture-ready-file",
        readiness_file,
    ]
    if namespace is not None:
        command = ["ip", "netns", "exec", namespace, *command]
    try:
        process = subprocess.Popen(
            command,
            stdin=subprocess.DEVNULL,
            stdout=output,
            stderr=subprocess.STDOUT,
            close_fds=True,
        )
    except OSError as failure:
        output.close()
        try:
            os.unlink(readiness_file)
        except FileNotFoundError:
            pass
        return {"interface": interface, "failure": f"{type(failure).__name__}: {failure}"}
    trace = {
        "interface": interface,
        "process": process,
        "output": output,
        "readiness_file": readiness_file,
        "ready": False,
    }
    deadline = time.monotonic() + PACKET_TRACE_READY_TIMEOUT_SECONDS
    while time.monotonic() < deadline:
        if os.path.isfile(readiness_file):
            trace["ready"] = True
            return trace
        if process.poll() is not None:
            result = stop_packet_trace(trace)
            trace["result"] = f"Capture exited before readiness: {result}"
            return trace
        time.sleep(0.05)
    result = stop_packet_trace(trace)
    trace["result"] = f"Capture did not become ready within {PACKET_TRACE_READY_TIMEOUT_SECONDS}s: {result}"
    return trace


def stop_packet_trace(trace):
    if "result" in trace:
        return trace["result"]
    if "failure" in trace:
        trace["result"] = trace["failure"]
        return trace["result"]
    process = trace["process"]
    output = trace["output"]
    try:
        if process.poll() is None:
            process.terminate()
        try:
            process.wait(timeout=2)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=2)
        output.flush()
        output.seek(0)
        trace_output = output.read(MAX_PACKET_TRACE_CHARS + 1).decode("utf-8", errors="replace")
        if len(trace_output) > MAX_PACKET_TRACE_CHARS:
            trace_output = trace_output[:MAX_PACKET_TRACE_CHARS] + " [truncated]"
        if process.returncode not in (0, -15, -9):
            trace_output = f"capture exited with status {process.returncode}: {trace_output}"
        trace["result"] = trace_output.strip() or "<no TCP packets captured>"
    except Exception as failure:
        trace["result"] = f"capture failed: {type(failure).__name__}: {failure}"
    return trace["result"]


def collect_packet_trace_diagnostics(diagnostics_context):
    traces = diagnostics_context.get("packet_traces", ())
    return "; ".join(
        f"{trace['interface']}: {stop_packet_trace(trace)}"
        for trace in traces
    )


def close_packet_traces(traces):
    for trace in traces:
        stop_packet_trace(trace)
        output = trace.get("output")
        if output is not None and not output.closed:
            output.close()
        readiness_file = trace.get("readiness_file")
        if readiness_file is not None:
            try:
                os.unlink(readiness_file)
            except FileNotFoundError:
                pass


def linux_bridge_diagnostic_commands(context):
    bridge_tun_name = context["bridge_tun_name"]
    tun_name = context["tun_name"]
    egress_interface = context["egress_interface"]
    namespace = context["namespace"]
    peer_interface = context["peer_interface"]
    table_index = str(context["table_index"])
    table_name = f"sing-box-{bridge_tun_name}"
    route_tables = (
        ("Bridge", table_index),
        ("tunnel capture", str(NETWORK_HELPER.ROUTE_TABLE)),
        ("main", "main"),
    )
    commands = []
    for family, label in (("-4", "IPv4"), ("-6", "IPv6")):
        commands.append((f"{label} policy rules", ["ip", "-j", family, "rule", "show"]))
        for table_label, table in route_tables:
            commands.append((
                f"{label} {table_label} routes",
                ["ip", "-j", family, "route", "show", "table", table],
            ))
    for name, label in (
        (tun_name, "capture TUN link counters"),
        (bridge_tun_name, "Bridge TUN link counters"),
        (egress_interface, "host egress link counters"),
    ):
        commands.append((label, ["ip", "-s", "-j", "link", "show", "dev", name]))
    commands.extend((
        (
            "peer namespace interface counters",
            ["ip", "-n", namespace, "-s", "-j", "link", "show", "dev", peer_interface],
        ),
        (
            "peer namespace interface addresses",
            ["ip", "-n", namespace, "-j", "address", "show", "dev", peer_interface],
        ),
    ))
    for family, label in (("-4", "IPv4"), ("-6", "IPv6")):
        commands.append((
            f"peer namespace {label} routes",
            ["ip", "-n", namespace, "-j", family, "route", "show", "table", "main"],
        ))
    commands.append((
        "Bridge nftables rules and counters",
        ["nft", "-a", "list", "table", "inet", table_name],
    ))
    for binary in ("iptables", "ip6tables"):
        commands.append((
            f"Host {binary} FORWARD policy and rules",
            [binary, "-w", "1", "-t", "filter", "-S", "FORWARD"],
        ))
        for table in ("nat", "mangle", "filter"):
            commands.append((
                f"Bridge {binary} {table} rules and counters",
                [binary, "-w", "1", "-t", table, "-L", table_name, "-v", "-n", "-x"],
            ))
    return commands


def run_diagnostic_command(command):
    try:
        return subprocess.run(
            command,
            check=False,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=LINUX_DIAGNOSTIC_COMMAND_TIMEOUT_SECONDS,
        )
    except subprocess.TimeoutExpired as failure:
        stdout = failure.stdout or ""
        stderr = failure.stderr or ""
        return subprocess.CompletedProcess(
            command,
            124,
            stdout,
            f"{stderr}\ndiagnostic command timed out after "
            f"{LINUX_DIAGNOSTIC_COMMAND_TIMEOUT_SECONDS}s",
        )


def collect_linux_bridge_diagnostics(context):
    lines = []
    total_chars = 0
    for label, command in linux_bridge_diagnostic_commands(context):
        try:
            result = run_diagnostic_command(command)
            stdout = result.stdout or ""
            stderr = result.stderr or ""
            if isinstance(stdout, bytes):
                stdout = stdout.decode("utf-8", errors="replace")
            if isinstance(stderr, bytes):
                stderr = stderr.decode("utf-8", errors="replace")
            output = " ".join((stdout + " " + stderr).split()) or "<empty>"
            diagnostic = (
                f"{label}: $ {' '.join(command)} (exit {result.returncode}): {output}"
            )
        except Exception as failure:
            diagnostic = (
                f"{label}: $ {' '.join(command)} (diagnostic failed: "
                f"{type(failure).__name__}: {failure})"
            )
        command_truncation_marker = " [truncated]"
        if len(diagnostic) > MAX_LINUX_DIAGNOSTIC_COMMAND_CHARS:
            diagnostic = (
                diagnostic[:MAX_LINUX_DIAGNOSTIC_COMMAND_CHARS - len(command_truncation_marker)]
                + command_truncation_marker
            )
        separator = "; " if lines else ""
        remaining = MAX_LINUX_DIAGNOSTIC_CHARS - total_chars - len(separator)
        if remaining <= 0:
            break
        if len(diagnostic) > remaining:
            total_truncation_marker = " [total output limit reached]"
            marker = total_truncation_marker[:remaining]
            lines.append(diagnostic[:remaining - len(marker)] + marker)
            total_chars += len(separator) + remaining
            break
        lines.append(diagnostic)
        total_chars += len(separator) + len(diagnostic)
    return "; ".join(lines)


def fetch_positive(address, host, probe, singbox_log, *, diagnostics_context=None):
    try:
        return fetch(address, host)
    except OSError as failure:
        try:
            log_tail = recent_process_log(singbox_log)
        except Exception as diagnostic_failure:
            log_tail = f"<sing-box log unavailable: {type(diagnostic_failure).__name__}: {diagnostic_failure}>"
        linux_diagnostics = ""
        if diagnostics_context is not None:
            try:
                linux_diagnostics = collect_linux_bridge_diagnostics(diagnostics_context)
            except Exception as diagnostic_failure:
                linux_diagnostics = (
                    f"<Linux diagnostics unavailable: {type(diagnostic_failure).__name__}: "
                    f"{diagnostic_failure}>"
                )
        packet_trace_diagnostics = ""
        if diagnostics_context is not None and diagnostics_context.get("packet_traces"):
            try:
                packet_trace_diagnostics = collect_packet_trace_diagnostics(diagnostics_context)
            except Exception as diagnostic_failure:
                packet_trace_diagnostics = (
                    f"<packet capture unavailable: {type(diagnostic_failure).__name__}: "
                    f"{diagnostic_failure}>"
                )
        diagnostic_suffix = (
            f"; Linux network state: {linux_diagnostics}" if linux_diagnostics else ""
        )
        if packet_trace_diagnostics:
            diagnostic_suffix += f"; Bridge TCP packet trace: {packet_trace_diagnostics}"
        raise RuntimeError(
            f"{probe} failed ({type(failure).__name__}: {failure}); "
            f"sing-box log tail: {log_tail}{diagnostic_suffix}"
        ) from failure


def assert_blocked(address, host, singbox_process):
    if singbox_process.poll() is not None:
        raise RuntimeError("sing-box exited before the IP priority check")
    try:
        response = fetch(address, host)
    except (OSError, TimeoutError):
        if singbox_process.poll() is not None:
            raise RuntimeError("sing-box exited during the IP priority check")
        return
    if not response:
        return
    raise RuntimeError(f"The lower-priority IP rule did not block {host}: {response[-256:]!r}")


def assert_windows_admin():
    if not ctypes.windll.shell32.IsUserAnAdmin():
        raise SystemExit("Run the sing-box Bridge config check with administrator rights")


def run_windows_config_check(executable, config):
    with tempfile.TemporaryDirectory(prefix="ozero-bridge-config-") as directory:
        config_path = os.path.join(directory, "config.json")
        with open(config_path, "w", encoding="utf-8") as output:
            json.dump(config, output)
        run([executable, "check", "-c", config_path])
    print("Windows Bridge/FakeIP config validated; Bridge traffic is not exercised on Windows by this smoke.")


def interface_exists(name):
    return run(["ip", "link", "show", "dev", name], check=False).returncode == 0


def interface_is_up(name):
    result = run(["ip", "-j", "link", "show", "dev", name], check=False)
    if result.returncode != 0:
        return False
    try:
        interfaces = json.loads(result.stdout)
    except json.JSONDecodeError as failure:
        raise RuntimeError("The TUN interface returned invalid JSON link state") from failure
    if not isinstance(interfaces, list) or len(interfaces) != 1 or not isinstance(interfaces[0], dict):
        raise RuntimeError("The TUN interface returned an invalid JSON link entry")
    flags = interfaces[0].get("flags")
    if not isinstance(flags, list) or any(not isinstance(flag, str) for flag in flags):
        raise RuntimeError("The TUN interface returned invalid JSON link flags")
    return "UP" in flags


def wait_for_interface_up(name, process, log_file, timeout=15):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(
                "sing-box exited before its TUN interface became UP; "
                f"sing-box log tail: {recent_process_log(log_file)}"
            )
        if interface_is_up(name):
            return
        time.sleep(0.1)
    raise RuntimeError(
        f"sing-box TUN interface {name} did not become administratively UP; "
        f"sing-box log tail: {recent_process_log(log_file)}"
    )


def remove_interface_if_present(name):
    if interface_exists(name):
        run(["ip", "link", "del", "dev", name], check=False)
    if interface_exists(name):
        raise RuntimeError(f"Temporary interface {name} could not be removed")


def namespace_exists(name):
    return any(line.split()[0] == name for line in run(["ip", "netns", "list"], check=True).stdout.splitlines())


def assert_routes_unused():
    for family, prefix in (
        ("-4", FAKE_IPV4_RANGE),
        ("-6", FAKE_IPV6_RANGE),
        ("-4", f"{DNS_IPV4}/32"),
        ("-6", f"{DNS_IPV6}/128"),
        ("-4", f"{PEER_IPV4}/32"),
        ("-6", f"{PEER_IPV6}/128"),
    ):
        result = run(["ip", family, "route", "show", "exact", prefix], check=False)
        if result.returncode != 0 or result.stdout.strip():
            raise RuntimeError(f"The FakeIP route {prefix} is already in use")


def assert_bridge_slots_unused(table_index, rule_index):
    helper_table = NETWORK_HELPER.ROUTE_TABLE
    for family, label in (("-4", "ipv4"), ("-6", "ipv6")):
        for route_table, purpose in (
            (table_index, "temporary Bridge"),
            (helper_table, "temporary tunnel guard"),
        ):
            result = run(["ip", family, "route", "show", "table", str(route_table)], check=False)
            missing_table = (
                result.returncode == 2
                and not result.stdout.strip()
                and result.stderr.splitlines() == [
                    f"Error: {label}: FIB table does not exist.",
                    "Dump terminated",
                ]
            )
            if not missing_table and (result.returncode != 0 or result.stdout.strip()):
                raise RuntimeError(f"The {purpose} route table is already in use")
    assert_bridge_rule_slots_unused(rule_index)


def assert_bridge_rule_slots_unused(rule_index):
    allocated = set(range(rule_index, rule_index + 32))
    for family, label in (("-4", "ipv4"), ("-6", "ipv6")):
        result = run(["ip", "-j", family, "rule", "show"], check=False)
        if result.returncode != 0:
            details = " ".join((result.stdout + " " + result.stderr).split())
            raise RuntimeError(f"The {label} policy rules could not be inspected: {details or 'no command output'}")
        try:
            rules = json.loads(result.stdout)
        except (json.JSONDecodeError, RecursionError):
            raise RuntimeError(f"The {label} policy rules returned invalid JSON") from None
        if not isinstance(rules, list) or any(not isinstance(rule, dict) for rule in rules):
            raise RuntimeError(f"The {label} policy rules returned an invalid shape")
        for rule in rules:
            priority = rule.get("priority", rule.get("pref"))
            if isinstance(priority, str) and priority.isdecimal():
                priority = int(priority)
            if priority == NETWORK_HELPER.TUNNEL_PRIORITY:
                raise RuntimeError(f"A temporary {label} tunnel-guard policy-rule priority is already in use")
            if priority in allocated:
                raise RuntimeError(f"A temporary {label} Bridge policy-rule priority is already in use")


def install_tunnel_capture_guard(owned, tun_name):
    helper = NETWORK_HELPER
    for family in ("-4", "-6"):
        run([
            "ip", family, "route", "add", "unreachable", "default", "table", str(helper.ROUTE_TABLE),
            "metric", str(helper.ROUTE_GUARD_METRIC),
        ])
        owned.append((family, "route"))
        run([
            "ip", family, "rule", "add", "iif", tun_name, "lookup", str(helper.ROUTE_TABLE),
            "priority", str(helper.TUNNEL_PRIORITY),
        ])
        owned.append((family, "rule"))


def remove_tunnel_capture_guard(owned, tun_name):
    helper = NETWORK_HELPER
    for family, kind in reversed(owned):
        if kind == "rule":
            run([
                "ip", family, "rule", "del", "iif", tun_name, "lookup", str(helper.ROUTE_TABLE),
                "priority", str(helper.TUNNEL_PRIORITY),
            ], check=False)
        else:
            run([
                "ip", family, "route", "del", "unreachable", "default", "table", str(helper.ROUTE_TABLE),
                "metric", str(helper.ROUTE_GUARD_METRIC),
            ], check=False)
    verify_tunnel_capture_guard_clean(tun_name)
    owned.clear()


def verify_tunnel_capture_guard_clean(tun_name):
    helper = NETWORK_HELPER
    for family, label in (("-4", "ipv4"), ("-6", "ipv6")):
        verify_tunnel_guard_rules_clean(family, label, tun_name)
        routes_result = run(["ip", family, "route", "show", "table", str(helper.ROUTE_TABLE)], check=False)
        if is_missing_fib_table(routes_result, label):
            continue
        if routes_result.returncode != 0 or routes_result.stdout.strip():
            raise RuntimeError(f"The {label} tunnel-guard route table remains after cleanup")


def verify_tunnel_guard_rules_clean(family, label, tun_name):
    helper = NETWORK_HELPER
    rules_result = run(["ip", "-j", family, "rule", "show"], check=False)
    try:
        rules = json.loads(rules_result.stdout)
    except (json.JSONDecodeError, RecursionError):
        raise RuntimeError(f"The {label} tunnel-guard policy rules could not be verified") from None
    if rules_result.returncode != 0 or not isinstance(rules, list):
        raise RuntimeError(f"The {label} tunnel-guard policy rules could not be verified")
    for rule in rules:
        if not isinstance(rule, dict):
            raise RuntimeError(f"The {label} tunnel-guard policy rules could not be verified")
        priority = rule.get("priority", rule.get("pref"))
        if isinstance(priority, str) and priority.isdecimal():
            priority = int(priority)
        table = rule.get("table", rule.get("lookup"))
        if isinstance(table, str) and table.isdecimal():
            table = int(table)
        if priority == helper.TUNNEL_PRIORITY and table == helper.ROUTE_TABLE and rule.get("iif") == tun_name:
            raise RuntimeError(f"The {label} tunnel-guard policy rule remains after cleanup")


def is_missing_fib_table(result, label):
    return (
        result.returncode == 2
        and result.stdout.strip() in ("", "[]", "[")
        and result.stderr.splitlines() == [
            f"Error: {label}: FIB table does not exist.",
            "Dump terminated",
        ]
    )


def is_host_rule_destination(rule, destination, family):
    raw_destination = rule.get("dst")
    if not isinstance(raw_destination, str):
        return False
    try:
        expected = ipaddress.ip_address(destination)
        network = ipaddress.ip_network(raw_destination, strict=False)
    except ValueError:
        return False
    if expected.version != family or network.version != family:
        return False
    if network.network_address != expected or network.prefixlen != expected.max_prefixlen:
        return False
    explicit_prefix = rule.get("dstlen", rule.get("dst_len"))
    if explicit_prefix is not None:
        if isinstance(explicit_prefix, str) and explicit_prefix.isdecimal():
            explicit_prefix = int(explicit_prefix)
        if type(explicit_prefix) is not int or explicit_prefix != expected.max_prefixlen:
            return False
    return True


def bridge_route_selects_egress(routes, destination, egress_interface):
    if not isinstance(routes, list):
        return False
    try:
        target = ipaddress.ip_address(destination)
    except ValueError:
        return False
    candidates = bridge_route_candidates(routes, target)
    if not candidates:
        return False
    longest_prefix = max(candidate[0] for candidate in candidates)
    lowest_metric = min(candidate[1] for candidate in candidates if candidate[0] == longest_prefix)
    selected = [
        route
        for prefix_length, metric, route in candidates
        if prefix_length == longest_prefix and metric == lowest_metric
    ]
    return bool(selected) and all(
        route_selects_interface(route, egress_interface)
        for route in selected
    )


def bridge_route_candidates(routes, target):
    default_prefix = "0.0.0.0/0" if target.version == 4 else "::/0"
    candidates = []
    for route in routes:
        if not isinstance(route, dict):
            continue
        prefix = route.get("dst") or default_prefix
        if prefix == "default":
            prefix = default_prefix
        try:
            network = ipaddress.ip_network(prefix, strict=False)
        except ValueError:
            continue
        if network.version != target.version or target not in network:
            continue
        raw_metric = route.get("metric", route.get("priority", 0))
        if isinstance(raw_metric, str) and raw_metric.isdecimal():
            raw_metric = int(raw_metric)
        if type(raw_metric) is not int or raw_metric < 0:
            return None
        candidates.append((network.prefixlen, raw_metric, route))
    return candidates


def route_selects_interface(route, egress_interface):
    if route.get("type", "unicast") != "unicast":
        return False
    interface = route.get("dev")
    if isinstance(interface, str):
        return interface == egress_interface
    next_hops = route.get("nexthops", route.get("multipath"))
    if not isinstance(next_hops, list) or not next_hops:
        return False
    return all(
        isinstance(next_hop, dict)
        and next_hop.get("type", "unicast") == "unicast"
        and next_hop.get("dev") == egress_interface
        for next_hop in next_hops
    )


def read_bridge_route_entries(family, label, table_index, log_file):
    routes_result = run(["ip", "-j", family, "route", "show", "table", str(table_index)], check=False)
    if is_missing_fib_table(routes_result, label):
        route_entries = []
    elif routes_result.returncode != 0:
        details = " ".join((routes_result.stdout + " " + routes_result.stderr).split())
        raise RuntimeError(
            f"The {label} Bridge route table could not be inspected: "
            f"{details or 'no command output'}; sing-box log tail: {recent_process_log(log_file)}"
        )
    else:
        try:
            route_entries = json.loads(routes_result.stdout)
        except (json.JSONDecodeError, RecursionError):
            raise RuntimeError(
                f"The {label} Bridge route table returned invalid JSON; "
                f"sing-box log tail: {recent_process_log(log_file)}"
            ) from None
        if not isinstance(route_entries, list) or any(not isinstance(entry, dict) for entry in route_entries):
            raise RuntimeError(
                f"The {label} Bridge route table returned an invalid shape; "
                f"sing-box log tail: {recent_process_log(log_file)}"
            )
    return route_entries


def read_bridge_policy_rules(family, label, log_file):
    rules_result = run(["ip", "-j", family, "rule", "show"], check=False)
    if rules_result.returncode != 0:
        details = " ".join((rules_result.stdout + " " + rules_result.stderr).split())
        raise RuntimeError(
            f"The {label} Bridge policy rules could not be inspected: "
            f"{details or 'no command output'}; sing-box log tail: {recent_process_log(log_file)}"
        )
    try:
        rules = json.loads(rules_result.stdout)
    except (json.JSONDecodeError, RecursionError):
        raise RuntimeError(
            f"The {label} Bridge policy rules returned invalid JSON; "
            f"sing-box log tail: {recent_process_log(log_file)}"
        ) from None
    if not isinstance(rules, list) or any(not isinstance(rule, dict) for rule in rules):
        raise RuntimeError(
            f"The {label} Bridge policy rules returned an invalid shape; "
            f"sing-box log tail: {recent_process_log(log_file)}"
        )

    return rules


def observe_bridge_family(
    family, label, address_family, destination, peer_destination, bridge_tun_name,
    egress_interface, table_index, rule_index, log_file, observations,
):
    rules = read_bridge_policy_rules(family, label, log_file)

    def number(rule, key, fallback):
        value = rule.get(key, rule.get(fallback))
        if isinstance(value, str) and value.isdecimal():
            return int(value)
        return value

    route_rule = any(
        number(rule, "priority", "pref") == rule_index
        and number(rule, "table", "lookup") == table_index
        and rule.get("iif") == bridge_tun_name
        for rule in rules
    )
    main_rule = any(
        number(rule, "priority", "pref") == rule_index + 1
        and number(rule, "table", "lookup") in (254, "main")
        and is_host_rule_destination(rule, destination, address_family)
        for rule in rules
    )
    route_entries = read_bridge_route_entries(family, label, table_index, log_file)
    egress_route_ready = bridge_route_selects_egress(route_entries, peer_destination, egress_interface)
    observations[label] = {
        "rules": [
            rule
            for rule in rules
            if number(rule, "priority", "pref") == rule_index
            or number(rule, "priority", "pref") == rule_index + 1
            or rule.get("iif") == bridge_tun_name
        ],
        "routeTable": route_entries[:32],
        "expected": {
            "routeRule": route_rule,
            "hostRule": main_rule,
            "egressRouteReady": egress_route_ready,
        },
    }
    return bool(route_rule and main_rule and egress_route_ready)


def wait_for_bridge_rules_and_tables(
    bridge_tun_name, egress_interface, table_index, rule_index, process, log_file, timeout=15
):
    deadline = time.monotonic() + timeout
    observations = {}
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(
                "sing-box exited before its Bridge policy rules and route tables became ready; "
                f"sing-box log tail: {recent_process_log(log_file)}"
            )
        ready = True
        for family, label, address_family, destination, peer_destination in (
            ("-4", "ipv4", 4, BRIDGE_HOST_IPV4, PEER_IPV4),
            ("-6", "ipv6", 6, BRIDGE_HOST_IPV6, PEER_IPV6),
        ):
            if not observe_bridge_family(
                family, label, address_family, destination, peer_destination, bridge_tun_name,
                egress_interface, table_index, rule_index, log_file, observations,
            ):
                ready = False
        if ready:
            return
        time.sleep(0.1)
    raise RuntimeError(
        "sing-box Bridge policy rules and route tables did not become ready; "
        f"observed ip rules and route tables: {json.dumps(observations, sort_keys=True)}; "
        f"sing-box log tail: {recent_process_log(log_file)}"
    )


def verify_bridge_egress_route(
    destination, bridge_tun_name, egress_interface, table_index, family, *, log_file=None
):
    family_arg = "-4" if family == 4 else "-6"
    result = run(["ip", "-j", family_arg, "route", "show", "table", str(table_index)], check=False)
    try:
        routes = json.loads(result.stdout)
    except (json.JSONDecodeError, RecursionError):
        routes = None
    routes_valid = (
        result.returncode == 0
        and isinstance(routes, list)
        and all(isinstance(route, dict) for route in routes)
    )
    if not routes_valid or not bridge_route_selects_egress(routes, destination, egress_interface):
        detail = " ".join((result.stdout + " " + result.stderr).split())
        diagnostics = []
        for command in (
            ["ip", family_arg, "rule", "show"],
            ["ip", "-j", "link", "show", "dev", bridge_tun_name],
            ["ip", "-j", "link", "show", "dev", egress_interface],
        ):
            snapshot = run(command, check=False)
            output = " ".join((snapshot.stdout + " " + snapshot.stderr).split()) or "<empty>"
            diagnostics.append(f"{' '.join(command)} (exit {snapshot.returncode}): {output[:1000]}")
        if log_file is not None:
            diagnostics.append(f"sing-box log tail: {recent_process_log(log_file)}")
        diagnostic_detail = "; ".join(diagnostics)
        raise RuntimeError(
            f"Bridge route table {table_index} does not select a usable longest-prefix unicast route for "
            f"{destination} via {egress_interface}: {detail or 'no route output'}; "
            f"route diagnostics: {diagnostic_detail}"
        )


def verify_bridge_slots_clean(table_index, rule_index, *, shutdown=None, process_log="", cleanup_status=None):
    route_entries = bridge_cleanup_route_entries(table_index)
    leaked_routes = [
        entry for entry in route_entries if not entry.split("=", maxsplit=1)[1].startswith("<empty")
    ]
    rule_entries = bridge_cleanup_rule_entries(table_index, rule_index)
    problems = []
    if leaked_routes:
        problems.append("route tables: " + "; ".join(route_entries))
    if rule_entries:
        problems.append("policy rules: " + "; ".join(rule_entries))
    if problems:
        context = []
        if shutdown is not None:
            context.append(f"shutdown={shutdown}")
        if cleanup_status is not None:
            context.append(f"helper_cleanup={cleanup_status}")
        if process_log.strip():
            context.append(f"sing-box log tail: {' '.join(process_log.split())[-4000:]}")
        suffix = f"; {'; '.join(context)}" if context else ""
        raise RuntimeError("sing-box Bridge cleanup left resources: " + " | ".join(problems) + suffix)


def bridge_cleanup_route_entries(table_index):
    route_entries = []
    for family, label in (("-4", "ipv4"), ("-6", "ipv6")):
        result = run(["ip", family, "route", "show", "table", str(table_index)], check=False)
        missing_table = (
            result.returncode == 2
            and not result.stdout.strip()
            and result.stderr.splitlines() == [
                f"Error: {label}: FIB table does not exist.",
                "Dump terminated",
            ]
        )
        if missing_table:
            route_entries.append(f"{label}=<empty: table absent>")
        elif result.returncode != 0 or result.stdout.strip():
            details = " ".join((result.stdout + " " + result.stderr).split())
            route_entries.append(
                f"{label}=<ip exit {result.returncode}: {details or 'no command output'}>"
            )
        else:
            route_entries.append(f"{label}=<empty>")

    return route_entries


def bridge_cleanup_rule_entries(table_index, rule_index):
    allocated = set(range(rule_index, rule_index + 32))
    rule_entries = []
    for family, label in (("-4", "ipv4"), ("-6", "ipv6")):
        result = run(["ip", "-j", family, "rule", "show"], check=False)
        if result.returncode != 0:
            rule_entries.append(
                f"{label}=<ip exit {result.returncode}: "
                f"{' '.join((result.stdout + ' ' + result.stderr).split())}>"
            )
            continue
        try:
            rules = json.loads(result.stdout)
        except (json.JSONDecodeError, RecursionError):
            rule_entries.append(f"{label}=<invalid JSON>")
            continue
        if not isinstance(rules, list):
            rule_entries.append(f"{label}=<invalid rule list>")
            continue
        for rule in rules:
            if not isinstance(rule, dict):
                rule_entries.append(f"{label}=<invalid rule entry>")
                continue
            priority = rule.get("priority", rule.get("pref"))
            if isinstance(priority, str) and priority.isdigit():
                priority = int(priority)
            target_table = rule.get("table", rule.get("lookup"))
            if isinstance(target_table, str) and target_table.isdigit():
                target_table = int(target_table)
            if priority in allocated or target_table == table_index:
                rule_entries.append(f"{label}={json.dumps(rule, sort_keys=True)}")

    return rule_entries


def install_test_routes(tun_name, owned_routes):
    for prefix in (FAKE_IPV4_RANGE, f"{DNS_IPV4}/32", f"{PEER_IPV4}/32"):
        run(["ip", "route", "add", prefix, "dev", tun_name])
        owned_routes.append(("-4", prefix))
    for prefix in (FAKE_IPV6_RANGE, f"{DNS_IPV6}/128", f"{PEER_IPV6}/128"):
        run(["ip", "-6", "route", "add", prefix, "dev", tun_name])
        owned_routes.append(("-6", prefix))


def remove_test_routes(tun_name, owned_routes):
    for family, prefix in reversed(owned_routes):
        run(["ip", family, "route", "del", prefix, "dev", tun_name], check=False)
        result = run(["ip", family, "route", "show", "exact", prefix], check=False)
        if result.returncode != 0 or result.stdout.strip():
            raise RuntimeError(f"The FakeIP route {prefix} could not be removed")


def forward_allowance_rules(bridge_tun_name, host_interface):
    """Return the FORWARD rules that let only this smoke's Bridge traffic cross the host.

    Hosts such as GitHub's Ubuntu runners run Docker, which sets the iptables FORWARD
    policy to DROP. sing-box's own nftables table cannot override a drop verdict from
    another base chain, so the smoke owns narrowly scoped ACCEPT rules for its own
    Bridge TUN and isolated peer link and removes them afterwards.
    """
    return [
        ["-i", bridge_tun_name, "-o", host_interface, "-j", "ACCEPT"],
        ["-i", host_interface, "-o", bridge_tun_name, "-j", "ACCEPT"],
    ]


def install_forward_allowance(owned, bridge_tun_name, host_interface):
    for binary in ("iptables", "ip6tables"):
        if shutil.which(binary) is None:
            continue
        for rule in forward_allowance_rules(bridge_tun_name, host_interface):
            run([binary, "-w", "5", "-I", "FORWARD", "1", *rule])
            owned.append((binary, rule))


def remove_forward_allowance(owned):
    problems = []
    while owned:
        binary, rule = owned.pop()
        run([binary, "-w", "5", "-D", "FORWARD", *rule], check=False)
        if run([binary, "-w", "5", "-C", "FORWARD", *rule], check=False).returncode == 0:
            problems.append(f"{binary} FORWARD {' '.join(rule)}")
    if problems:
        raise RuntimeError("Bridge smoke FORWARD rules remain after cleanup: " + "; ".join(problems))


def setup_peer(namespace, host_interface, peer_interface, ownership):
    run(["ip", "netns", "add", namespace])
    ownership["namespace_created"] = True
    run(["ip", "link", "add", host_interface, "type", "veth", "peer", "name", peer_interface])
    ownership["host_interface_created"] = True
    run(["ip", "link", "set", peer_interface, "netns", namespace])
    run(["ip", "addr", "add", f"{HOST_IPV4}/24", "dev", host_interface])
    run(["ip", "-6", "addr", "add", f"{HOST_IPV6}/64", "dev", host_interface])
    run(["ip", "link", "set", host_interface, "up"])
    run(["ip", "-n", namespace, "link", "set", "lo", "up"])
    run(["ip", "-n", namespace, "addr", "add", f"{PEER_IPV4}/24", "dev", peer_interface])
    run(["ip", "-n", namespace, "-6", "addr", "add", f"{PEER_IPV6}/64", "dev", peer_interface])
    run(["ip", "-n", namespace, "link", "set", peer_interface, "up"])
    run(["ip", "-n", namespace, "route", "add", "172.20.0.0/30", "via", HOST_IPV4])
    run(["ip", "-n", namespace, "-6", "route", "add", "fd42:4243::/126", "via", HOST_IPV6])


def ipv6_address_lines(output, address):
    matching = []
    for line in output.splitlines():
        fields = line.split()
        for index, field in enumerate(fields[:-1]):
            if field == "inet6" and fields[index + 1].partition("/")[0] == address:
                matching.append(line)
                break
    return matching


def wait_for_ipv6_address(interface, address, namespace=None, timeout=8):
    deadline = time.monotonic() + timeout
    last_output = ""
    while time.monotonic() < deadline:
        command = ["ip"]
        if namespace:
            command.extend(["-n", namespace])
        command.extend(["-6", "address", "show", "dev", interface])
        result = run(command, check=False)
        last_output = result.stdout.strip()
        if result.returncode == 0:
            matching = ipv6_address_lines(result.stdout, address)
            if matching:
                line = matching[0]
                if "dadfailed" in line:
                    raise RuntimeError(f"IPv6 address {address} failed duplicate-address detection")
                if "tentative" not in line:
                    return
        time.sleep(0.1)
    raise RuntimeError(f"IPv6 address {address} was not ready on {interface}: {last_output}")


def start_http(namespace, bind_address, body):
    code = (
        "import http.server,sys\n"
        "body=sys.argv[2].encode('ascii')\n"
        "class Handler(http.server.BaseHTTPRequestHandler):\n"
        " def do_GET(self):\n"
        "  self.send_response(200); self.send_header('Content-Length',str(len(body))); "
        "self.send_header('Connection','close'); self.end_headers(); self.wfile.write(body)\n"
        " def log_message(self,*args): pass\n"
        "class Server(http.server.ThreadingHTTPServer):\n"
        " address_family=10 if ':' in sys.argv[1] else 2\n"
        "Server((sys.argv[1],int(sys.argv[3])),Handler).serve_forever()\n"
    )
    return subprocess.Popen(
        ["ip", "netns", "exec", namespace, sys.executable, "-c", code, bind_address, body.decode("ascii"), str(DESTINATION_PORT)],
        stdin=subprocess.DEVNULL,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.PIPE,
    )


def wait_for_http(process, address):
    deadline = time.monotonic() + 8
    family = socket.AF_INET6 if ":" in address else socket.AF_INET
    sockaddr = (address, DESTINATION_PORT, 0, 0) if family == socket.AF_INET6 else (address, DESTINATION_PORT)
    while time.monotonic() < deadline:
        if process.poll() is not None:
            _, stderr = process.communicate()
            details = stderr.decode("utf-8", errors="replace").strip() if stderr else "no startup diagnostics"
            raise RuntimeError(
                f"The isolated HTTP endpoint on {address} exited with code {process.returncode}: {details}"
            )
        try:
            with socket.socket(family, socket.SOCK_STREAM) as connection:
                connection.settimeout(0.5)
                connection.connect(sockaddr)
            return
        except OSError:
            time.sleep(0.1)
    raise RuntimeError("The isolated HTTP endpoint did not become ready")


def stop_process(process):
    if process is None:
        return "not-started"
    if process.poll() is not None:
        return f"already-exited (exit {process.returncode})"
    process.terminate()
    try:
        process.wait(timeout=5)
        return f"terminated (exit {process.returncode})"
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=5)
        return f"killed after graceful shutdown timeout (exit {process.returncode})"


def wait_for_bridge_test_tun(tun_name, singbox_process, log_file):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline and not interface_exists(tun_name):
        if singbox_process.poll() is not None:
            log_file.flush()
            log_file.seek(0)
            raise RuntimeError(
                "sing-box exited before TUN initialization: "
                + log_file.read().decode("utf-8", errors="replace")[-8000:]
            )
        time.sleep(0.2)
    if not interface_exists(tun_name):
        raise RuntimeError("sing-box did not create its Bridge test TUN")


def verify_bridge_ipv4_traffic(singbox_process, log_file, diagnostics_context):
    fake4 = dns_query(BRIDGE_DOMAIN, 1, DNS_IPV4)
    if ipaddress.ip_address(fake4) not in ipaddress.ip_network(FAKE_IPV4_RANGE):
        raise RuntimeError("A query through sing-box did not return an IPv4 FakeIP")
    response4 = fetch_positive(
        fake4,
        BRIDGE_DOMAIN,
        "IPv4 FakeIP a.test",
        log_file,
        diagnostics_context=diagnostics_context,
    )
    if not response4.endswith(MARKER4):
        raise RuntimeError("IPv4 FakeIP traffic did not reach the isolated Bridge peer")
    fake4_sniff = dns_query(SNIFF_DOMAIN, 1, DNS_IPV4)
    response4_sniff = fetch_positive(
        fake4_sniff,
        SNIFF_DOMAIN,
        "IPv4 FakeIP c.test",
        log_file,
        diagnostics_context=diagnostics_context,
    )
    if not response4_sniff.endswith(MARKER4):
        raise RuntimeError("IPv4 FakeIP c.test traffic did not reach the isolated Bridge peer")
    fake4_ip_rule = dns_query(IP_DOMAIN, 1, DNS_IPV4)
    assert_blocked(fake4_ip_rule, IP_DOMAIN, singbox_process)


def verify_bridge_ipv6_traffic(singbox_process, log_file, diagnostics_context):
    fake6 = dns_query(BRIDGE_DOMAIN, 28, DNS_IPV6)
    if ipaddress.ip_address(fake6) not in ipaddress.ip_network(FAKE_IPV6_RANGE):
        raise RuntimeError("A query through sing-box did not return an IPv6 FakeIP")
    response6 = fetch_positive(
        fake6,
        BRIDGE_DOMAIN,
        "IPv6 FakeIP a.test",
        log_file,
        diagnostics_context=diagnostics_context,
    )
    if not response6.endswith(MARKER6):
        raise RuntimeError("IPv6 FakeIP traffic did not reach the isolated Bridge peer")
    fake6_sniff = dns_query(SNIFF_DOMAIN, 28, DNS_IPV6)
    response6_sniff = fetch_positive(
        fake6_sniff,
        SNIFF_DOMAIN,
        "IPv6 FakeIP c.test",
        log_file,
        diagnostics_context=diagnostics_context,
    )
    if not response6_sniff.endswith(MARKER6):
        raise RuntimeError("IPv6 FakeIP c.test traffic did not reach the isolated Bridge peer")
    fake6_ip_rule = dns_query(IP_DOMAIN, 28, DNS_IPV6)
    assert_blocked(fake6_ip_rule, IP_DOMAIN, singbox_process)


def cleanup_bridge_interfaces(
    owned_tunnel_guard, tun_name, bridge_interface_created, bridge_tun_name, tun_interface_created,
    bridge_resources_started, log_file, table_index, rule_index, shutdown, cleanup_status,
):
    try:
        if owned_tunnel_guard:
            remove_tunnel_capture_guard(owned_tunnel_guard, tun_name)
    finally:
        if bridge_interface_created or interface_exists(bridge_tun_name):
            remove_interface_if_present(bridge_tun_name)
        if tun_interface_created:
            remove_interface_if_present(tun_name)
        if interface_exists(bridge_tun_name):
            raise RuntimeError("The sing-box Bridge TUN interface could not be removed")
        if interface_exists(tun_name):
            raise RuntimeError("The sing-box test TUN interface could not be removed")
        if bridge_resources_started:
            log_file.flush()
            log_file.seek(0)
            process_log = log_file.read().decode("utf-8", errors="replace")[-8000:]
            verify_bridge_slots_clean(
                table_index, rule_index, shutdown=shutdown, process_log=process_log,
                cleanup_status=cleanup_status,
            )


def cleanup_bridge_shutdown(
    singbox_process, bridge_resources_started, table_index, rule_index, owned_tunnel_guard,
    tun_name, bridge_interface_created, bridge_tun_name, tun_interface_created, log_file,
):
    shutdown = "unknown"
    cleanup_status = "not-started"
    try:
        shutdown = stop_process(singbox_process)
        if bridge_resources_started:
            cleanup_status = "running"
            try:
                NETWORK_HELPER.cleanup_bridge_route_table(table_index)
            except NETWORK_HELPER.HelperError as failure:
                raise RuntimeError(f"Bridge route-table cleanup failed: {failure}") from failure
            cleanup_status = "completed"
    finally:
        try:
            cleanup_bridge_interfaces(
                owned_tunnel_guard, tun_name, bridge_interface_created, bridge_tun_name,
                tun_interface_created, bridge_resources_started, log_file, table_index,
                rule_index, shutdown, cleanup_status,
            )
        finally:
            log_file.close()


def cleanup_bridge_process_smoke(
    packet_traces, owned_routes, tun_name, singbox_process, bridge_resources_started,
    table_index, rule_index, owned_tunnel_guard, bridge_interface_created,
    bridge_tun_name, tun_interface_created, log_file,
):
    close_packet_traces(packet_traces)
    try:
        if owned_routes:
            remove_test_routes(tun_name, owned_routes)
    finally:
        cleanup_bridge_shutdown(
            singbox_process, bridge_resources_started, table_index, rule_index, owned_tunnel_guard,
            tun_name, bridge_interface_created, bridge_tun_name, tun_interface_created, log_file,
        )


def run_bridge_process_smoke(
    executable, tun_name, bridge_tun_name, host_interface, peer_interface, namespace,
    table_index, rule_index, config,
):
    singbox_process = None
    tun_interface_created = False
    bridge_interface_created = False
    bridge_resources_started = False
    owned_routes = []
    owned_tunnel_guard = []
    packet_traces = []
    with tempfile.TemporaryDirectory(prefix="ozero-bridge-fakeip-") as directory:
        log_file = tempfile.TemporaryFile(mode="w+b")
        config_path = os.path.join(directory, "config.json")
        with open(config_path, "w", encoding="utf-8") as output:
            json.dump(config, output)
        try:
            run([executable, "check", "-c", config_path])
            singbox_process = subprocess.Popen(
                [executable, "run", "-c", config_path],
                stdin=subprocess.DEVNULL,
                stdout=log_file,
                stderr=subprocess.STDOUT,
                cwd=os.path.dirname(executable),
            )
            bridge_resources_started = True
            wait_for_bridge_test_tun(tun_name, singbox_process, log_file)
            tun_interface_created = True
            wait_for_interface_up(tun_name, singbox_process, log_file)
            install_tunnel_capture_guard(owned_tunnel_guard, tun_name)
            install_test_routes(tun_name, owned_routes)
            wait_for_interface_up(bridge_tun_name, singbox_process, log_file)
            bridge_interface_created = True
            wait_for_bridge_rules_and_tables(
                bridge_tun_name,
                host_interface,
                table_index,
                rule_index,
                singbox_process,
                log_file,
            )

            verify_bridge_egress_route(
                PEER_IPV4, bridge_tun_name, host_interface, table_index, 4, log_file=log_file
            )
            verify_bridge_egress_route(
                PEER_IPV6, bridge_tun_name, host_interface, table_index, 6, log_file=log_file
            )

            diagnostics_context = {
                "bridge_tun_name": bridge_tun_name,
                "tun_name": tun_name,
                "egress_interface": host_interface,
                "namespace": namespace,
                "peer_interface": peer_interface,
                "table_index": table_index,
            }
            packet_traces.extend((
                start_packet_trace(None, host_interface),
                start_packet_trace(namespace, peer_interface),
            ))
            diagnostics_context["packet_traces"] = packet_traces
            verify_bridge_ipv4_traffic(singbox_process, log_file, diagnostics_context)
            verify_bridge_ipv6_traffic(singbox_process, log_file, diagnostics_context)
        finally:
            cleanup_bridge_process_smoke(
                packet_traces, owned_routes, tun_name, singbox_process, bridge_resources_started,
                table_index, rule_index, owned_tunnel_guard, bridge_interface_created,
                bridge_tun_name, tun_interface_created, log_file,
            )


def cleanup_bridge_peer(ownership, host_interface, namespace):
    try:
        if ownership["host_interface_created"] and interface_exists(host_interface):
            run(["ip", "link", "del", "dev", host_interface], check=False)
        if interface_exists(host_interface):
            raise RuntimeError("The isolated peer interface could not be removed")
    finally:
        if ownership["namespace_created"]:
            run(["ip", "netns", "del", namespace], check=False)
            if namespace_exists(namespace):
                raise RuntimeError("The isolated peer namespace could not be removed")


def cleanup_bridge_peer_servers(server4, server6, owned_forward_rules, ownership, host_interface, namespace):
    try:
        try:
            stop_process(server4)
        finally:
            remove_forward_allowance(owned_forward_rules)
    finally:
        try:
            stop_process(server6)
        finally:
            cleanup_bridge_peer(ownership, host_interface, namespace)


def run_linux_bridge_smoke(
    executable,
    tun_name,
    bridge_name,
    host_interface,
    peer_interface,
    namespace,
    table_index,
    rule_index,
):
    if os.geteuid() != 0:
        raise SystemExit("Run the sing-box Bridge traffic smoke as root")
    bridge_tun_name = bridge_tun_interface_name(bridge_name)
    if namespace_exists(namespace) or any(
        interface_exists(name) for name in (host_interface, peer_interface, tun_name, bridge_tun_name)
    ):
        raise RuntimeError("A temporary Bridge smoke network name is already in use")
    assert_routes_unused()
    assert_bridge_slots_unused(table_index, rule_index)
    try:
        NETWORK_HELPER.validate_bridge_route_tables_available({"bridgeRouteTables": [table_index]})
    except NETWORK_HELPER.HelperError as failure:
        raise RuntimeError(f"Bridge route-table preflight failed: {failure}") from failure

    config = build_config(tun_name, bridge_name, host_interface, table_index, rule_index)
    server4 = None
    server6 = None
    ownership = {"namespace_created": False, "host_interface_created": False}
    owned_forward_rules = []
    try:
        setup_peer(namespace, host_interface, peer_interface, ownership)
        install_forward_allowance(owned_forward_rules, bridge_tun_name, host_interface)
        wait_for_ipv6_address(host_interface, HOST_IPV6)
        wait_for_ipv6_address(peer_interface, PEER_IPV6, namespace=namespace)
        server4 = start_http(namespace, PEER_IPV4, MARKER4)
        server6 = start_http(namespace, PEER_IPV6, MARKER6)
        wait_for_http(server4, PEER_IPV4)
        wait_for_http(server6, PEER_IPV6)
        run_bridge_process_smoke(
            executable, tun_name, bridge_tun_name, host_interface, peer_interface, namespace,
            table_index, rule_index, config,
        )
    finally:
        cleanup_bridge_peer_servers(server4, server6, owned_forward_rules, ownership, host_interface, namespace)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--singbox")
    parser.add_argument("--packet-capture-interface", help=argparse.SUPPRESS)
    parser.add_argument("--packet-capture-ready-file", help=argparse.SUPPRESS)
    args = parser.parse_args()
    if args.packet_capture_interface:
        packet_trace_worker(args.packet_capture_interface, args.packet_capture_ready_file)
        return
    if not args.singbox:
        parser.error("--singbox is required")
    executable = os.path.abspath(args.singbox)
    suffix = f"{os.getpid() % 10000:04d}"
    tun_name = f"ozbt{suffix}"
    bridge_name = f"ozbb{suffix}"
    host_interface = f"ozbh{suffix}"
    peer_interface = f"ozbp{suffix}"
    namespace = f"ozero-bridge-{suffix}"
    table_index = NETWORK_HELPER.BRIDGE_TABLE_INDEX_BASE if os.name != "nt" else 0
    rule_index = NETWORK_HELPER.BRIDGE_RULE_INDEX_BASE if os.name != "nt" else 0
    egress_interface = host_interface if os.name != "nt" else ""
    config = build_config(tun_name, bridge_name, egress_interface, table_index, rule_index)

    if os.name == "nt":
        assert_windows_admin()
        run_windows_config_check(executable, config)
        return
    run_linux_bridge_smoke(
        executable,
        tun_name,
        bridge_name,
        host_interface,
        peer_interface,
        namespace,
        table_index,
        rule_index,
    )
    print(
        "IPv4 and IPv6 FakeIP traffic for a.test and c.test used Bridge; "
        "the shared-IP rule blocked b.test."
    )


if __name__ == "__main__":
    try:
        main()
    except Exception as failure:
        detail = f"{type(failure).__name__}: {failure}"[:4096]
        detail = detail.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
        print(f"::error title=Linux Bridge FakeIP smoke::{detail}")
        raise
