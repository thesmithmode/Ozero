#!/usr/bin/env python3
"""Verify a real Telegram WebSocket upgrade through the marked Linux underlay helper."""

import argparse
import base64
import binascii
import errno
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import select
import secrets
import signal
import socket
import ssl
import struct
import subprocess
import sys
import threading
import uuid


HELPER = Path("/usr/libexec/ozero/ozero-net-helper")
IP = Path("/usr/sbin/ip")
IPTABLES = Path("/usr/sbin/iptables")
HOSTS = ("kws1.web.telegram.org", "pluto.web.telegram.org", "pluto-1.web.telegram.org")
PORT = 443
SOCKS_USERNAME = b"ozero-tgwss"
SO_MARK = 36
SOCKET_MARK = 438
MAX_RESPONSE_BYTES = 16_384
def iproute(*arguments, check=True):
    result = subprocess.run(
        [str(IP), "-4", *arguments],
        check=False,
        capture_output=True,
        text=True,
        timeout=5,
    )
    if check and result.returncode != 0:
        raise RuntimeError("ip " + " ".join(arguments) + " failed: " + result.stderr.strip()[:240])
    return result


def iptables(*arguments, check=True):
    result = subprocess.run(
        [str(IPTABLES), "-w", "5", "-t", "filter", *arguments],
        check=False,
        capture_output=True,
        text=True,
        timeout=5,
    )
    if check and result.returncode != 0:
        raise RuntimeError("iptables " + " ".join(arguments) + " failed: " + result.stderr.strip()[:240])
    return result


class DifferentialRouteGate:
    """Block only unmarked local Telegram HTTPS output without changing reverse FIB."""

    def __init__(self, addresses):
        self.addresses = sorted({str(ipaddress.IPv4Address(address)) for address in addresses})
        if not self.addresses:
            raise RuntimeError("DNS returned no IPv4 Telegram endpoints for the route gate")
        if any(not ipaddress.IPv4Address(address).is_global for address in self.addresses):
            raise RuntimeError("Telegram DNS returned a non-global endpoint")
        self.mark_priority = self._choose_priorities(1)
        self.rule_entries = []
        self.firewall_rules = []
        self.firewall_prefix = "ozero-tgwss-" + format(os.getpid(), "x") + "-" + secrets.token_hex(6)
        self.closed = False

    def _choose_priorities(self, count):
        used = set()
        for line in iproute("rule", "show").stdout.splitlines():
            priority = line.partition(":")[0].strip()
            if priority.isdigit():
                used.add(int(priority))
        for first in range(10_000, 30_000 - count):
            if all(priority not in used for priority in range(first, first + count)):
                return first
        raise RuntimeError("Could not find free temporary routing rule priorities")

    def install(self):
        try:
            mark_rule = ["priority", str(self.mark_priority), "fwmark", "438", "lookup", "main"]
            iproute("rule", "add", *mark_rule)
            self.rule_entries.append(mark_rule)

            output_rules = iptables("-S", "OUTPUT").stdout.splitlines()
            for offset, address in enumerate(self.addresses, start=1):
                comment = self.firewall_prefix + "-" + str(offset)
                if any("--comment " + comment in line for line in output_rules):
                    raise RuntimeError("Temporary Telegram output-rule identity is already in use")
                rule = [
                    "-d", address + "/32",
                    "-m", "mark", "!", "--mark", str(SOCKET_MARK) + "/0xffffffff",
                    "-m", "comment", "--comment", comment,
                    "-j", "REJECT", "--reject-with", "icmp-host-unreachable",
                ]
                iptables("-I", "OUTPUT", "1", *rule)
                self.firewall_rules.append((comment, rule))

            for address in self.addresses:
                marked = iproute("route", "get", address, "mark", "438", check=False)
                if marked.returncode != 0:
                    raise RuntimeError("fwmark=438 cannot use the main route to " + address)
        except Exception:
            self.close()
            raise

    def assert_unmarked_connect_blocked(self, address):
        if address not in self.addresses:
            raise RuntimeError("Unmarked connection check used an endpoint outside the route gate")
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
            probe.settimeout(3)
            try:
                probe.connect((address, PORT))
            except OSError as failure:
                if failure.errno not in {errno.ENETUNREACH, errno.EHOSTUNREACH}:
                    raise RuntimeError("Unmarked Telegram connection failed for an unexpected reason") from failure
            else:
                raise RuntimeError("Unmarked connection reached Telegram despite the route gate")

    def close(self):
        if self.closed:
            return
        self.closed = True
        failures = []
        owned_priorities = {int(selectors[1]) for selectors in self.rule_entries}
        try:
            output_rules = iptables("-S", "OUTPUT").stdout.splitlines()
        except Exception as failure:
            output_rules = []
            failures.append("OUTPUT firewall-rule inspection failed: " + str(failure))

        unexpected_firewall_state = False
        owned_comments = [comment for comment, _rule in self.firewall_rules]
        for comment, rule in self.firewall_rules:
            matches = [line for line in output_rules if "--comment " + comment in line]
            exact = iptables("-C", "OUTPUT", *rule, check=False)
            if len(matches) != 1 or exact.returncode != 0:
                failures.append("temporary output-rule ownership changed for " + comment)
                unexpected_firewall_state = True
        if not unexpected_firewall_state:
            for comment, rule in reversed(self.firewall_rules):
                try:
                    iptables("-D", "OUTPUT", *rule)
                except Exception as failure:
                    failures.append("output rule " + comment + ": " + str(failure))
        for selectors in reversed(self.rule_entries):
            try:
                result = iproute("rule", "del", *selectors, check=False)
                if result.returncode != 0:
                    failures.append("rule " + " ".join(selectors) + ": " + result.stderr.strip())
            except Exception as failure:
                failures.append("rule " + " ".join(selectors) + ": " + str(failure))
        self.rule_entries.clear()
        remaining_rules = iproute("rule", "show").stdout
        remaining_priorities = {
            int(line.partition(":")[0].strip())
            for line in remaining_rules.splitlines()
            if line.partition(":")[0].strip().isdigit()
        }
        if owned_priorities & remaining_priorities:
            failures.append("temporary policy rule priorities remain")
        try:
            remaining_output_rules = iptables("-S", "OUTPUT").stdout.splitlines()
        except Exception as failure:
            failures.append("OUTPUT firewall-rule verification failed: " + str(failure))
        else:
            for comment in owned_comments:
                if any("--comment " + comment in line for line in remaining_output_rules):
                    failures.append("temporary output rule remains: " + comment)
        self.firewall_rules.clear()
        if failures:
            raise RuntimeError("Could not clean the temporary Telegram route gate: " + "; ".join(failures))

    def __enter__(self):
        self.install()
        return self

    def __exit__(self, _exception_type, _exception, _traceback):
        self.close()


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
        raise RuntimeError(
            "TGWSS helper rejected endpoint " + address + " with SOCKS reply " + str(response[1])
        )
    address_size = {1: 4, 4: 16}.get(response[3])
    if address_size is None:
        raise RuntimeError("TGWSS helper returned an invalid connect response")
    read_exact(connection, address_size + 2)
    return connection


def read_ip_reverse_path_filter_counter():
    try:
        lines = Path("/proc/net/netstat").read_text(encoding="ascii").splitlines()
    except OSError:
        return None
    for header, values in zip(lines, lines[1:]):
        header_fields = header.split()
        value_fields = values.split()
        if not header_fields or header_fields[0] != "TcpExt:" or value_fields[:1] != ["TcpExt:"]:
            continue
        names = header_fields[1:]
        numbers = value_fields[1:]
        if len(names) != len(numbers) or "IPReversePathFilter" not in names:
            return None
        try:
            return int(numbers[names.index("IPReversePathFilter")])
        except ValueError:
            return None
    return None


def probe_marked_tcp(address):
    """Diagnose the marked route and correlate packets with the exact TCP socket."""
    try:
        route = iproute("route", "get", address, "mark", str(SOCKET_MARK), check=False)
        route_text = (route.stdout or route.stderr).strip().replace("\n", " ")[:160]
        interface_match = re.search(r"(?:^|\s)dev\s+(\S+)", route.stdout)
        source_match = re.search(r"(?:^|\s)src\s+(\S+)", route.stdout)
        interface = interface_match.group(1) if interface_match else None
        source_address = source_match.group(1) if source_match else None
    except Exception as failure:
        route_text = type(failure).__name__ + ": " + str(failure)[:120]
        interface = None
        source_address = None

    packet_trace = TcpPacketTrace(interface, address, source_address)
    failure_text = "TCP connected"
    local_endpoint = "unavailable"
    observed_mark = "unavailable"
    tcp_state = "unavailable"
    local_port = None
    rpf_before = read_ip_reverse_path_filter_counter()
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
            probe.setsockopt(socket.SOL_SOCKET, SO_MARK, SOCKET_MARK)
            try:
                observed_mark = str(probe.getsockopt(socket.SOL_SOCKET, SO_MARK))
            except OSError as failure:
                observed_mark = "getsockopt failed: " + type(failure).__name__
            probe.bind((source_address or "0.0.0.0", 0))
            local_port = probe.getsockname()[1]
            packet_trace.set_local_port(local_port)
            probe.settimeout(10)
            try:
                probe.connect((address, PORT))
            except OSError as failure:
                code = "errno=" + str(failure.errno) if failure.errno is not None else "no errno"
                failure_text = type(failure).__name__ + " (" + code + ")"
            try:
                local = probe.getsockname()
                local_endpoint = str(local[0]) + ":" + str(local[1])
            except OSError:
                pass
            try:
                tcp_info = probe.getsockopt(socket.IPPROTO_TCP, socket.TCP_INFO, 104)
                tcp_state = tcp_state_name(tcp_info[0])
            except (AttributeError, OSError, IndexError):
                pass
    finally:
        packet_trace.close()
    rpf_after = read_ip_reverse_path_filter_counter()

    reverse_path_route = "not queried"
    if source_address and interface and local_port is not None:
        try:
            reverse = iproute(
                "route", "get", address, "from", source_address, "iif", interface,
                "mark", "0", "ipproto", "tcp", "sport", str(local_port),
                "dport", str(PORT), check=False,
            )
            reverse_path_route = (reverse.stdout or reverse.stderr).strip().replace("\n", " ")[:160]
        except Exception as failure:
            reverse_path_route = type(failure).__name__ + ": " + str(failure)[:100]
    try:
        rules = iproute("rule", "show", check=False)
        relevant_rules = [
            line.strip()
            for line in rules.stdout.splitlines()
            if "fwmark" in line or "iif lo" in line
        ]
        rules_text = ";".join(relevant_rules)[:240] or "no marked/local guard rules found"
    except Exception as failure:
        rules_text = type(failure).__name__ + ": " + str(failure)[:100]
    rpf_values = []
    for name in ("all", interface or "unknown"):
        path = Path("/proc/sys/net/ipv4/conf") / name / "rp_filter"
        try:
            rpf_values.append(name + ":" + path.read_text(encoding="ascii").strip())
        except OSError:
            rpf_values.append(name + ":unavailable")
    try:
        src_valid_mark = Path("/proc/sys/net/ipv4/conf/all/src_valid_mark").read_text(encoding="ascii").strip()
    except OSError:
        src_valid_mark = "unavailable"

    return (
        failure_text
        + "; mark=" + observed_mark
        + "; local=" + local_endpoint
        + "; tcp_state=" + tcp_state
        + "; route=" + route_text
        + "; reverse_path_route=" + reverse_path_route
        + "; ip_reverse_path_filter="
        + (
            "unavailable"
            if rpf_before is None or rpf_after is None
            else str(rpf_before) + "->" + str(rpf_after) + " delta=" + str(rpf_after - rpf_before)
        )
        + "; rules=" + rules_text
        + "; rp_filter=" + ",".join(rpf_values)
        + "; src_valid_mark=" + src_valid_mark
        + "; " + packet_trace.summary
    )


class TcpPacketTrace:
    """Count only TCP handshake headers on the selected interface; never retain payloads."""

    def __init__(self, interface, address, local_address):
        self.address = address
        self.local_address = local_address
        self.counts = {"out_syn": 0, "in_syn_ack": 0, "out_ack": 0, "in_rst": 0, "out_rst": 0}
        self.local_port = None
        self.error = None
        self.stop_event = threading.Event()
        self.packet_socket = None
        self.thread = None
        if not interface or not local_address or not hasattr(socket, "AF_PACKET"):
            self.error = "packet capture unavailable: missing Linux egress interface or source address"
            return
        try:
            self.packet_socket = socket.socket(
                socket.AF_PACKET, socket.SOCK_RAW, socket.htons(0x0003)
            )
            self.packet_socket.bind((interface, 0))
            self.thread = threading.Thread(target=self._capture, name="tgwss-packet-trace", daemon=True)
            self.thread.start()
        except OSError as failure:
            self.error = "packet capture unavailable: " + type(failure).__name__
            if self.packet_socket is not None:
                self.packet_socket.close()
                self.packet_socket = None

    @property
    def summary(self):
        if self.error:
            return self.error
        return "TCP tuple_port=" + str(self.local_port) + " packets=" + ",".join(
            f"{name}:{count}" for name, count in self.counts.items()
        )

    def set_local_port(self, local_port):
        self.local_port = local_port

    def _capture(self):
        while not self.stop_event.is_set():
            readable, _, _ = select.select([self.packet_socket], [], [], 0.2)
            if not readable:
                continue
            try:
                frame = self.packet_socket.recv(65_535)
            except OSError:
                return
            packet = classify_tcp_packet(frame, self.address, self.local_address, self.local_port)
            if packet:
                self.counts[packet] += 1

    def close(self):
        if self.packet_socket is None:
            return
        self.stop_event.set()
        if self.thread is not None:
            self.thread.join(timeout=1)
        self.packet_socket.close()
        self.packet_socket = None


def tcp_state_name(state):
    return {1: "ESTABLISHED", 2: "SYN_SENT", 3: "SYN_RECV"}.get(state, str(state))


def classify_tcp_packet(frame, address, local_address, local_port):
    """Return a TCP event only when its tuple matches the probed socket."""
    if len(frame) < 14:
        return None
    ether_type = struct.unpack_from("!H", frame, 12)[0]
    offset = 14
    while ether_type in {0x8100, 0x88A8}:
        if len(frame) < offset + 4:
            return None
        ether_type = struct.unpack_from("!H", frame, offset + 2)[0]
        offset += 4
    if ether_type != 0x0800 or len(frame) < offset + 20:
        return None
    version_ihl = frame[offset]
    if version_ihl >> 4 != 4 or frame[offset + 9] != socket.IPPROTO_TCP:
        return None
    header_size = (version_ihl & 0x0F) * 4
    tcp_offset = offset + header_size
    if len(frame) < tcp_offset + 14:
        return None
    source = socket.inet_ntoa(frame[offset + 12:offset + 16])
    destination = socket.inet_ntoa(frame[offset + 16:offset + 20])
    source_port, destination_port = struct.unpack_from("!HH", frame, tcp_offset)
    flags = frame[tcp_offset + 13]
    syn = bool(flags & 0x02)
    ack = bool(flags & 0x10)
    rst = bool(flags & 0x04)
    if (
        source == local_address and destination == address and destination_port == PORT
        and source_port == local_port
    ):
        if rst:
            return "out_rst"
        if syn and not ack:
            return "out_syn"
        if ack and not syn:
            return "out_ack"
    if (
        source == address and destination == local_address and source_port == PORT
        and destination_port == local_port
    ):
        if rst:
            return "in_rst"
        if syn and ack:
            return "in_syn_ack"
    return None


def probe_unmarked_tcp(address):
    """Check runner-to-Telegram reachability before installing the local route gate."""
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        probe.settimeout(10)
        try:
            probe.connect((address, PORT))
        except OSError as failure:
            code = "errno=" + str(failure.errno) if failure.errno is not None else "no errno"
            return type(failure).__name__ + " (" + code + ")"
    return "TCP connected"


def perform_websocket_upgrade(connection, host):
    tls = ssl.create_default_context().wrap_socket(connection, server_hostname=host)
    try:
        key = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        request = (
            f"GET /apiws HTTP/1.1\r\n"
            f"Host: {host}\r\n"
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
        return validate_websocket_response(bytes(response), key)
    finally:
        tls.close()


def validate_websocket_response(response, key):
    headers = response.decode("iso-8859-1").split("\r\n")
    status = headers[0]
    normalized = {
        line.partition(":")[0].lower(): line.partition(":")[2].strip()
        for line in headers[1:]
        if ":" in line
    }
    if " 101 " not in f" {status} ":
        raise RuntimeError("Telegram WebSocket upgrade failed: " + status[:160])
    expected_accept = base64.b64encode(
        hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode("ascii")).digest()
    ).decode("ascii")
    if normalized.get("sec-websocket-accept") != expected_accept:
        raise RuntimeError("Telegram WebSocket upgrade returned an invalid accept value")
    if normalized.get("sec-websocket-protocol", "").lower() != "binary":
        raise RuntimeError("Telegram WebSocket upgrade did not negotiate the binary protocol")
    return status


def resolve_endpoints(hosts):
    endpoints = []
    failures = []
    for host in hosts:
        try:
            addresses = sorted({
                item[4][0]
                for item in socket.getaddrinfo(host, PORT, family=socket.AF_INET, type=socket.SOCK_STREAM)
            })
        except OSError as failure:
            failures.append(host + ": " + type(failure).__name__)
            continue
        endpoints.extend((host, address) for address in addresses)
    if not endpoints:
        raise RuntimeError("Could not resolve a Telegram TGWSS endpoint: " + "; ".join(failures))
    return endpoints


def parse_helper_ready(result):
    if not isinstance(result, dict) or set(result) != {"ready", "port", "token"}:
        raise RuntimeError("TGWSS helper readiness metadata is invalid")
    ready = result.get("ready")
    port = result.get("port")
    encoded_token = result.get("token")
    if ready != "READY" or type(port) is not int or not 1 <= port <= 65535:
        raise RuntimeError("TGWSS helper readiness metadata is invalid")
    if not isinstance(encoded_token, str) or len(encoded_token) != 43:
        raise RuntimeError("TGWSS helper readiness metadata is invalid")
    try:
        token = bytearray(base64.b64decode(encoded_token + "=", altchars=b"-_", validate=True))
    except (binascii.Error, ValueError) as failure:
        raise RuntimeError("TGWSS helper readiness metadata is invalid") from failure
    if len(token) != 32:
        token[:] = b"\x00" * len(token)
        raise RuntimeError("TGWSS helper readiness metadata is invalid")
    return port, token


def start_helper(owner_uid):
    process = subprocess.Popen(
        [str(HELPER), "session"],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="ascii",
        env=dict(os.environ, PKEXEC_UID=str(owner_uid)),
    )
    authorization = read_frame(process)
    ready = read_frame(process)
    if authorization != {"event": "authorized", "version": 1, "uid": owner_uid}:
        process.stdin.close()
        process.wait(timeout=5)
        raise RuntimeError("TGWSS helper authorization stage is invalid")
    if ready != {"event": "ready", "version": 1, "uid": owner_uid}:
        process.stdin.close()
        process.wait(timeout=5)
        raise RuntimeError("TGWSS helper session failed to become ready")
    lease_id = str(uuid.uuid4())
    request_id = str(uuid.uuid4())
    request = {
        "requestId": request_id,
        "operation": "start",
        "leaseId": lease_id,
        "payload": {
            "version": 1,
            "mode": "tgwss-underlay",
            "ownerUid": owner_uid,
            "socketMark": 438,
        },
    }
    process.stdin.write(json.dumps(request, separators=(",", ":")) + "\n")
    process.stdin.flush()
    response = read_response(process, request_id)
    if response.get("ok") is not True:
        process.stdin.close()
        process.wait(timeout=5)
        raise RuntimeError("TGWSS helper rejected its session start request")
    try:
        port, token = parse_helper_ready(response.get("result"))
    except RuntimeError:
        process.stdin.close()
        process.wait(timeout=5)
        raise
    return process, port, token, lease_id


def read_frame(process):
    line = process.stdout.readline()
    if not line:
        raise RuntimeError("TGWSS helper session closed before readiness")
    try:
        return json.loads(line)
    except json.JSONDecodeError as failure:
        raise RuntimeError("TGWSS helper session returned an invalid response") from failure


def read_response(process, request_id):
    while True:
        frame = read_frame(process)
        if frame.get("event") == "exit":
            continue
        if frame.get("requestId") == request_id:
            return frame


def stop_helper(process, lease_id):
    request_id = str(uuid.uuid4())
    process.stdin.write(json.dumps({
        "requestId": request_id,
        "operation": "stop",
        "leaseId": lease_id,
        "payload": None,
    }, separators=(",", ":")) + "\n")
    process.stdin.flush()
    response = read_response(process, request_id)
    if response.get("ok") is not True:
        process.stdin.close()
        process.wait(timeout=5)
        raise RuntimeError("TGWSS helper failed to stop its session lease")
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
    def interrupt_smoke(signum, _frame):
        raise RuntimeError("Telegram underlay smoke interrupted by signal " + str(signum))

    signal.signal(signal.SIGINT, interrupt_smoke)
    signal.signal(signal.SIGTERM, interrupt_smoke)
    parser = argparse.ArgumentParser()
    parser.add_argument("--owner-uid", type=int, required=True)
    arguments = parser.parse_args()
    if os.geteuid() != 0 or arguments.owner_uid <= 0:
        raise RuntimeError("Run this smoke as root with the invoking user's UID")
    if not HELPER.is_file():
        raise RuntimeError("The installed Ozero network helper is missing")

    process, port, token, lease_id = start_helper(arguments.owner_uid)
    try:
        endpoints = resolve_endpoints(HOSTS)
        addresses = sorted({address for _, address in endpoints})
        unmarked_tcp = {}
        for address in addresses:
            unmarked_tcp[address] = probe_unmarked_tcp(address)
            print("Unmarked baseline TCP to " + address + " before route gate: " + unmarked_tcp[address])
        with DifferentialRouteGate(addresses) as route_gate:
            for address in addresses:
                route_gate.assert_unmarked_connect_blocked(address)
            marked_tcp = {}
            for address in addresses:
                marked_tcp[address] = probe_marked_tcp(address)
                print("Marked TCP preflight to " + address + ": " + marked_tcp[address])
            failures = []
            for host, address in endpoints:
                connection = None
                try:
                    connection = connect_via_socks(port, token, address)
                    status = perform_websocket_upgrade(connection, host)
                    print(
                        "Marked Telegram WSS succeeded while unmarked egress was blocked for "
                        + host + " (" + address + "): " + status
                    )
                    break
                except Exception as error:
                    failures.append(host + " (" + str(address) + "): " + str(error))
                finally:
                    if connection is not None:
                        connection.close()
            else:
                path_diagnostics = "; ".join(
                    address
                    + " unmarked_before_gate=" + unmarked_tcp[address]
                    + " marked_path={" + marked_tcp[address] + "}"
                    for address in addresses
                )
                raise RuntimeError(
                    "No marked Telegram endpoint completed a verified WSS upgrade: "
                    + "; ".join(failures)
                    + "; TCP path diagnostics: " + path_diagnostics
                )
    finally:
        token[:] = b"\x00" * len(token)
        stop_helper(process, lease_id)


if __name__ == "__main__":
    try:
        main()
    except Exception as failure:
        print("TGWSS underlay smoke failed: " + type(failure).__name__ + ": " + str(failure), file=sys.stderr)
        sys.exit(1)
