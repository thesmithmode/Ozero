#!/usr/bin/env python3
"""Installed URnetwork packet bridge and Policy TUN against a synthetic peer.

This does not start the URnetwork SDK or prove a provider connection. The peer
forwards raw fixture packets between a second kernel TUN and an isolated UDP
socket; the only public egress is the existing unprivileged GitHub HTTPS relay.
"""

import argparse
from contextlib import ExitStack
import fcntl
import http.client
import ipaddress
import json
import os
from pathlib import Path
import pwd
import runpy
import select
import socket
import struct
import subprocess
import sys
import tempfile
import threading
from types import SimpleNamespace

policy = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_policy.py"))))
https = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_warp_https.py"))))
probe = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_gfvpn_https.py"))))
proxy = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_proxy_https.py"))))
lab, require = policy.lab, policy.require
SCRIPT = str(Path(__file__).resolve())
DESTINATION = "203.0.113.20"
TUNNEL_ADDRESS = "10.88.0.2"
PEER_TUN = "urnet-fixture"
TABLE = "ozero_urnet_fixture"
PORT = 19443
TUN_MTU = 1500
OUTER_IPV4_UDP_BYTES = 20 + 8
UNDERLAY_MTU = 1600
stage = "setup"
restoration = "not_verified"


HELPER_DIAGNOSTIC_FUNCTIONS = {
    "start_session_lease", "start_singbox_tun", "validate_singbox_parent_lease",
    "validate_singbox_parent_group", "policy_native_states", "native_parent_identity_current",
    "validate_session_start_payload", "startup_guard_for_broker", "owned_startup_guard",
    "require_startup_guard_blocked", "start_singbox_run_lease", "start_routes", "run_ip",
    "validate_tun_device_access", "find_active_urnetwork_tun_lease", "ensure_singbox_tun_interface",
    "validate_bridge_return_ports_available", "planned_bridge_return_guards",
}


def safe_helper_location(value):
    if value == "unavailable":
        return True
    parts = value.split(":")
    return (len(parts) == 2 and parts[0] in HELPER_DIAGNOSTIC_FUNCTIONS and parts[1].isascii()
            and parts[1].isdigit() and 1 <= int(parts[1]) <= 100000)


def worker(action, *arguments):
    return [*policy.RUN, "-c",
            'import runpy,sys; runpy.run_path(sys.argv[1])[sys.argv[2]](*sys.argv[3:])',
            SCRIPT, action, *map(str, arguments)]


def rules():
    return f'''table inet {TABLE} {{
 counter direct {{ }}
 chain output {{
  type filter hook output priority -10; policy accept;
  oifname "lab0" ip daddr {DESTINATION} tcp dport 443 counter name direct drop
 }}
}}
'''


def require_link_mtu(document, name, minimum, exact=None):
    links = json.loads(document)
    require(isinstance(links, list) and len(links) == 1 and links[0].get("ifname") == name,
            "Fixture link identity unavailable")
    mtu = links[0].get("mtu")
    require(type(mtu) is int and mtu >= minimum and (exact is None or mtu == exact),
            "Fixture link MTU is unsuitable")


def prepare_underlay_mtu(client, peer):
    # UDP carries a complete 1500-byte IP packet; leave room for IPv4 and UDP headers.
    for namespace, interface in ((client, "lab0"), (peer, "lab1")):
        lab.deb.run_ip(namespace, "link", "set", "dev", interface, "mtu", str(UNDERLAY_MTU))
        require_link_mtu(lab.deb.run_ip(namespace, "-j", "link", "show", "dev", interface),
                         interface, TUN_MTU + OUTER_IPV4_UDP_BYTES, exact=UNDERLAY_MTU)


def direct_count(client):
    result = json.loads(lab.command(*lab.netns(client), "/usr/sbin/nft", "-j", "list", "table", "inet", TABLE))
    values = [item["counter"]["packets"] for item in result["nftables"] if "counter" in item and
              item["counter"].get("name") == "direct"]
    require(len(values) == 1 and type(values[0]) is int and values[0] >= 0, "Invalid direct counter")
    return values[0]


def tunnel_counters(client, interface):
    require(interface in {policy.TUN, "ozero-urnet"}, "Unexpected fixture interface")
    links = json.loads(lab.deb.run_ip(client, "-j", "-s", "link", "show", "dev", interface))
    require(len(links) == 1 and links[0].get("ifname") == interface, "Fixture TUN counters unavailable")
    statistics = links[0].get("stats64", links[0].get("stats", {}))
    values = tuple(statistics.get(direction, {}).get("bytes") for direction in ("rx", "tx"))
    require(all(type(value) is int and value >= 0 for value in values), "Invalid fixture TUN counters")
    return values


def lease_identity(uid):
    helper = runpy.run_path(lab.deb.HELPER)
    states = [helper["read_state"](lease) for lease in helper["lease_files"]()]
    native = [state for state in states if state and state["mode"] == "urnetwork-tun" and
              state["phase"] == "active"]
    classifier = [state for state in states if state and state["mode"] == "singbox-tun" and
                  state["phase"] == "active"]
    require(len(native) == len(classifier) == 1, "Expected one active URnetwork and policy TUN lease")
    parent, child = native[0], classifier[0]
    require(parent["uid"] == uid and child["uid"] == uid and
            helper["policy_parent_ids"](child) == [parent["uuid"]], "Policy TUN has the wrong fixture owner")
    return parent["uuid"], child["uuid"]


def assert_direct_blocked(client, user):
    before = direct_count(client)
    subprocess.run(probe.client_command(client, user, "direct_blocked", DESTINATION),
                   check=True, timeout=8, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    require(direct_count(client) > before, "Direct HTTPS did not hit the physical drop")


def packet_matches(packet, source, destination):
    return (len(packet) >= 20 and packet[0] >> 4 == 4 and 20 <= (packet[0] & 15) * 4 <= len(packet) and
            int.from_bytes(packet[2:4], "big") == len(packet) and
            socket.inet_ntoa(packet[12:16]) == source and socket.inet_ntoa(packet[16:20]) == destination)


def router_alert_option(options):
    router_alert = False
    position = 0
    while position < len(options):
        kind = options[position]
        if kind == 0:  # Pad1
            position += 1
            continue
        if position + 2 > len(options):
            return None
        length = options[position + 1]
        end = position + 2 + length
        if end > len(options) or kind not in (1, 5):  # PadN or Router Alert
            return None
        if kind == 5:
            if length != 2 or options[position + 2:end] != b"\0\0" or router_alert:
                return None
            router_alert = True
        if kind == 1 and any(options[position + 2:end]):
            return None
        position = end
    return router_alert


def multicast_listener_control(packet, offset, destination):
    kind = packet[offset]
    if kind == 143:
        return destination == ipaddress.IPv6Address("ff02::16")
    if len(packet) < offset + 24:
        return False
    group = ipaddress.IPv6Address(packet[offset + 8:offset + 24])
    return destination == (group if kind == 131 else ipaddress.IPv6Address("ff02::2"))


def neighbor_discovery_control(packet, offset, destination):
    kind = packet[offset]
    if kind == 133:  # router solicitation
        return destination == ipaddress.IPv6Address("ff02::2")
    if kind == 135:  # neighbour solicitation, including duplicate-address detection
        if len(packet) < offset + 24 or destination not in ipaddress.IPv6Network("ff02::1:ff00:0/104"):
            return False
        return packet[37:40] == packet[offset + 21:offset + 24]
    if kind == 136:  # unsolicited neighbour advertisement
        return len(packet) >= offset + 24 and destination == ipaddress.IPv6Address("ff02::1")
    return False


def icmpv6_control_payload(packet):
    protocol, offset, has_hop_options = packet[6], 40, packet[6] == 0
    router_alert = False
    if has_hop_options:
        size = (packet[offset + 1] + 1) * 8
        if offset + size > len(packet):
            return None
        router_alert = router_alert_option(packet[offset + 2:offset + size])
        if router_alert is None:
            return None
        protocol, offset = packet[offset], offset + size
    if protocol != 58 or len(packet) < offset + 8 or packet[offset + 1] != 0:
        return None
    return offset, has_hop_options, router_alert


def local_ipv6_control(packet):
    """Drop only local host ICMPv6 maintenance; it is not fixture traffic evidence."""
    if len(packet) < 48 or packet[0] >> 4 != 6:
        return False
    payload_size = int.from_bytes(packet[4:6], "big")
    if payload_size != len(packet) - 40:
        return False
    source = ipaddress.IPv6Address(packet[8:24])
    destination = ipaddress.IPv6Address(packet[24:40])
    if not (source.is_link_local or source.is_unspecified):
        return False
    if packet[24:26] != b"\xff\x02":
        return False
    payload = icmpv6_control_payload(packet)
    if payload is None:
        return False
    offset, has_hop_options, router_alert = payload
    if packet[offset] in (131, 132, 143):
        return has_hop_options and router_alert and packet[7] == 1 and multicast_listener_control(
            packet, offset, destination,
        )
    return not has_hop_options and packet[7] == 255 and neighbor_discovery_control(packet, offset, destination)


class FixturePacketError(Exception):
    def __init__(self, reason):
        self.reason = reason


def require_fixture_packet(condition, reason):
    if not condition:
        raise FixturePacketError(reason)


def safe_peer_error(line):
    prefix = "OZERO_URNETWORK_FIXTURE_PUMP_ERROR="
    reasons = {"sender", "sender_changed", "unexpected_ipv4", "unexpected_ipv6", "unexpected_packet",
               "reply_before_request", "unexpected_reply", "io_error", "no_packet_timeout", "peer_ended"}
    return line.startswith(prefix) and line[len(prefix):] in reasons


PEER_STAGES = {"channel_address", "channel_handoff", "relay_begin", "relay_done", "relay_failed"}
PEER_STAGES.update(
    f"relay_{side}_{operation}_{number}"
    for side in ("client", "channel") for operation in ("recv", "sent") for number in range(1, 5)
)
PEER_STAGES.update(f"relay_{side}_eof" for side in ("client", "channel"))
PEER_STAGES.update(
    f"relay_{side}_{operation}_failed" for side in ("client", "channel") for operation in ("recv", "sent")
)
PEER_STAGES.update(
    f"cleanup_{process}_{state}"
    for process in ("client", "relay", "app") for state in ("begin", "done", "failed")
)
CLIENT_STAGES = ("connect", "tls", "http", "http_sent", "http_response")
CLIENT_FAILURES = {"timeout", "eof", "http", "http_status", "io", "other"}


def egress_event(event):
    try:
        print("OZERO_URNETWORK_FIXTURE_EGRESS=" + event, flush=True)
    except OSError:
        pass


class EgressStream:
    def __init__(self, stream, side):
        self.stream, self.side = stream, side

    def fileno(self):
        return self.stream.fileno()

    @property
    def is_tls(self):
        return https.is_tls(self.stream)

    def recv(self, size):
        data = self.stream.recv(size)
        if not data:
            egress_event(self.side + "_eof")
        return data

    def sendall(self, data):
        self.stream.sendall(data)

    def shutdown(self, how):
        self.stream.shutdown(how)


def observe_egress(stream, side):
    require(side in ("channel", "remote"), "Unexpected egress side")
    return EgressStream(stream, side)


def delayed_egress(data_fd, gate_fd):
    try:
        proxy.delayed_egress(data_fd, gate_fd, observe=observe_egress)
    except Exception as error:
        egress_event("timeout" if isinstance(error, TimeoutError) else "error")
        raise


def client_failure_category(error):
    if isinstance(error, TimeoutError):
        return "timeout"
    if isinstance(error, EOFError):
        return "eof"
    if isinstance(error, http.client.HTTPException):
        return "http"
    if isinstance(error, OSError):
        return "io"
    if isinstance(error, RuntimeError) and str(error) == "Unexpected HTTP status from GitHub":
        return "http_status"
    return "other"


def client_https(address):
    try:
        https.check_https(address, progress=lambda current: print(current, flush=True))
    except Exception as error:
        print("failure=" + client_failure_category(error), flush=True)
        raise


def write_peer_event(descriptor, event):
    try:
        os.write(int(descriptor), (event + "\n").encode("ascii"))
    except OSError:
        # Diagnostics must never stop the fixture transport.
        return


class ObservedRelayStream:
    """Record bounded relay progress without recording traffic or exception details."""

    def __init__(self, stream, side, event):
        require(side in ("client", "channel"), "Unexpected relay side")
        self.stream, self.side, self.event = stream, side, event
        self.received = self.sent = 0

    def fileno(self):
        return self.stream.fileno()

    @property
    def is_tls(self):
        return https.is_tls(self.stream)

    def shutdown(self, how):
        self.stream.shutdown(how)

    def recv(self, size):
        try:
            data = self.stream.recv(size)
        except Exception:
            self.event(f"relay_{self.side}_recv_failed")
            raise
        if not data:
            self.event(f"relay_{self.side}_eof")
        elif self.received < 4:
            self.received += 1
            self.event(f"relay_{self.side}_recv_{self.received}")
        return data

    def sendall(self, data):
        try:
            self.stream.sendall(data)
        except Exception:
            self.event(f"relay_{self.side}_sent_failed")
            raise
        if self.sent < 4:
            self.sent += 1
            self.event(f"relay_{self.side}_sent_{self.sent}")


def stop_with_diagnostics(process, name, event, stop):
    event(f"cleanup_{name}_begin")
    try:
        stop(process)
    except Exception:
        event(f"cleanup_{name}_failed")
        raise
    event(f"cleanup_{name}_done")


def print_cleanup_event(event):
    if event not in {"cleanup_app_begin", "cleanup_app_done", "cleanup_app_failed"}:
        return
    try:
        print("OZERO_URNETWORK_FIXTURE_PEER_STAGE=" + event, flush=True)
    except OSError:
        pass


def safe_peer_events(text):
    if len(text) > 4096:
        return []
    return [line for line in text.splitlines()
            if line in PEER_STAGES or safe_peer_error(line)]


def report_peer_events(stream, relay_output=""):
    try:
        data = os.pread(stream.fileno(), 4097, 0).decode("ascii", errors="strict")
    except (OSError, UnicodeError, ValueError):
        data = ""
    events = list(dict.fromkeys(safe_peer_events(data) + safe_peer_events(relay_output)))
    for event in events:
        if event in PEER_STAGES:
            print("OZERO_URNETWORK_FIXTURE_PEER_STAGE=" + event, flush=True)
        else:
            print(event, flush=True)


def safe_client_stage(text):
    if len(text) > 1024:
        return "invalid"
    lines = text.splitlines()
    if not lines:
        return "not_started"
    if tuple(lines) != CLIENT_STAGES[:len(lines)]:
        return "invalid"
    return lines[-1]


def report_client_stage(stream):
    try:
        stream.seek(0)
        content = stream.read(1025)
        lines = content.splitlines()
        failure = lines[-1].removeprefix("failure=") if lines and lines[-1].startswith("failure=") else "none"
        if failure in CLIENT_FAILURES:
            content = "\n".join(lines[:-1])
        else:
            failure = "none"
        result = safe_client_stage(content)
    except (OSError, ValueError):
        result = "unavailable"
        failure = "unavailable"
    print("OZERO_URNETWORK_FIXTURE_CLIENT_STAGE=" + result, flush=True)
    print("OZERO_URNETWORK_FIXTURE_CLIENT_FAILURE=" + failure, flush=True)


def wait_peer_line(relay, expected, timeout):
    readable = select.select([relay.stdout], [], [], timeout)[0]
    line = relay.stdout.readline().strip() if readable else ""
    if not line:
        reason = "peer_ended" if readable else "no_packet_timeout"
        print("OZERO_URNETWORK_FIXTURE_PUMP_ERROR=" + reason, flush=True)
    if safe_peer_error(line):
        print(line, flush=True)
    require(line == expected, "Fixture peer did not reach the expected stage")


def unexpected_packet_reason(packet):
    version = packet[0] >> 4 if packet else 0
    return "unexpected_ipv6" if version == 6 else "unexpected_ipv4" if version == 4 else "unexpected_packet"


def pump_packets(tun, packets, stop, failures, counts, local_ipv6_dropped, event_fd):
    remote = None
    try:
        while not stop.is_set():
            readable, _, _ = select.select([tun, packets], [], [], .1)
            if packets in readable:
                packet, source = packets.recvfrom(65535)
                require_fixture_packet(source[0] == lab.BRIDGE_CLIENT, "sender")
                require_fixture_packet(remote is None or source == remote, "sender_changed")
                if local_ipv6_control(packet):
                    local_ipv6_dropped[0] += 1
                    continue
                require_fixture_packet(packet_matches(packet, TUNNEL_ADDRESS, DESTINATION),
                                       unexpected_packet_reason(packet))
                remote = source
                os.write(tun.fileno(), packet)
                counts[0] += 1
            if tun in readable:
                packet = os.read(tun.fileno(), 65535)
                require_fixture_packet(remote is not None, "reply_before_request")
                require_fixture_packet(packet_matches(packet, DESTINATION, TUNNEL_ADDRESS), "unexpected_reply")
                packets.sendto(packet, remote)
                counts[1] += 1
    except Exception as failure:
        reason = failure.reason if isinstance(failure, FixturePacketError) else "io_error"
        event = "OZERO_URNETWORK_FIXTURE_PUMP_ERROR=" + reason
        try:
            write_peer_event(event_fd, event)
        finally:
            print(event, flush=True)
            failures.append(failure)


def relay_connection(listener, channel, event_fd):
    connection, source = listener.accept()
    with connection:
        require(source[0] == TUNNEL_ADDRESS, "HTTPS did not arrive from the fixture TUN")
        print("accepted", flush=True)
        channel.settimeout(15)
        proxy.read_egress_address(channel)
        write_peer_event(event_fd, "channel_address")
        channel.sendall(b"H")
        write_peer_event(event_fd, "channel_handoff")
        connection.settimeout(10)
        event = lambda name: write_peer_event(event_fd, name)
        event("relay_begin")
        try:
            https.bridge(ObservedRelayStream(connection, "client", event),
                         ObservedRelayStream(channel, "channel", event))
        except Exception:
            event("relay_failed")
            raise
        event("relay_done")


def serve(descriptor, uid, event_fd):
    user = pwd.getpwuid(int(uid))
    fd = os.open("/dev/net/tun", os.O_RDWR | os.O_NONBLOCK | os.O_CLOEXEC)
    with os.fdopen(fd, "r+b", buffering=0) as tun, https.inherited_channel(descriptor) as channel:
        fcntl.ioctl(tun.fileno(), 0x400454CA, struct.pack("16sH", PEER_TUN.encode(), 0x1001))
        lab.command("/usr/sbin/sysctl", "-q", "-w", f"net.ipv6.conf.{PEER_TUN}.disable_ipv6=1")
        lab.command(lab.deb.IP, "address", "add", "10.88.0.1/32", "dev", PEER_TUN)
        lab.command(lab.deb.IP, "link", "set", "dev", PEER_TUN, "mtu", str(TUN_MTU), "up")
        require_link_mtu(lab.command(lab.deb.IP, "-j", "link", "show", "dev", PEER_TUN),
                         PEER_TUN, TUN_MTU, exact=TUN_MTU)
        lab.command(lab.deb.IP, "route", "add", TUNNEL_ADDRESS + "/32", "dev", PEER_TUN)
        lab.command(lab.deb.IP, "address", "add", DESTINATION + "/32", "dev", "lo")
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as packets, socket.socket() as listener:
            packets.bind((lab.BRIDGE_ENDPOINT, PORT))
            listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            listener.bind((DESTINATION, 443))
            listener.listen(1)
            listener.settimeout(120)
            os.setgroups([])
            os.setgid(user.pw_gid)
            os.setuid(user.pw_uid)
            require(os.geteuid() != 0, "Fixture peer must be unprivileged")
            stop = threading.Event()
            failures = []
            counts = [0, 0]
            local_ipv6_dropped = [0]

            thread = threading.Thread(
                target=pump_packets, args=(tun, packets, stop, failures, counts, local_ipv6_dropped, event_fd),
                daemon=True,
            )
            thread.start()
            print("ready", flush=True)
            try:
                relay_connection(listener, channel, event_fd)
                require(not failures and all(counts), "Fixture TUN did not carry packets both ways")
                print("relayed", flush=True)
            finally:
                stop.set()
                thread.join(2)
                require(not thread.is_alive(), "Fixture packet pump did not stop")
                print("OZERO_URNETWORK_FIXTURE_LOCAL_IPV6_DROPPED=" + str(local_ipv6_dropped[0]), flush=True)


def report_startup_failure(log):
    log.flush()
    log.seek(0)
    prefix = "OZERO_URNETWORK_FIXTURE_APP_STAGE="
    allowed = {"entry", "lab_validation", "tun_lease", "tun_open", "metadata", "target", "bundle",
               "policy_start", "policy_started", "policy_rejected", "policy_cancelled", "policy_failed",
               "fixture_session", "fixture_bridge_ready", "route_check", "await_https"}
    lines = [line.strip() for line in log]
    observed = [line[len(prefix):] for line in lines if line.startswith(prefix)]
    safe_stage = observed[-1] if observed and observed[-1] in allowed else "not_entered"
    print("OZERO_URNETWORK_FIXTURE_APP_LAST_STAGE=" + safe_stage, flush=True)
    print("OZERO_URNETWORK_FIXTURE_SESSION_ENTERED=" + str("fixture_session" in observed).lower(), flush=True)
    print("OZERO_URNETWORK_FIXTURE_BRIDGE_READY=" + str("fixture_bridge_ready" in observed).lower(), flush=True)
    report_helper_failure(lines)


def report_helper_failure(lines):
    detail_prefix = "OZERO_URNETWORK_FIXTURE_FAILURE="
    allowed_codes = {"NONE", "OTHER", "ROUTE_CONFLICT", "ROUTE_SETUP_FAILED", "TUN_UNAVAILABLE",
                     "ENGINE_START_FAILED", "ROUTING_POLICY_UNVERIFIED", "RESOLVER_UNAVAILABLE",
                     "SESSION_ACTIVE", "STALE_SESSION", "INSTALLATION_INVALID", "HELPER_FAILED"}
    allowed_categories = {"none", "helper", "route", "argument", "io", "other"}
    location_prefix = "OZERO_URNETWORK_FIXTURE_HELPER_LOCATION="
    reason_prefix = "OZERO_URNETWORK_FIXTURE_HELPER_REASON="
    reasons = {"unavailable", "parent_unavailable", "parent_inactive", "parent_identity", "foreign_lease",
               "parent_required", "guard_parent_conflict", "guard_owner", "guard_unavailable",
               "bridge_return_in_use"}
    for line in lines:
        if line.startswith(reason_prefix):
            if line[len(reason_prefix):] in reasons:
                print(line, flush=True)
            continue
        if line.startswith(location_prefix):
            if safe_helper_location(line[len(location_prefix):]):
                print(line, flush=True)
            continue
        if not line.startswith(detail_prefix):
            continue
        parts = line[len(detail_prefix):].split(":")
        if (len(parts) == 3 and parts[0] in allowed_codes and parts[1] in allowed_categories
                and parts[2] in {"true", "false"}):
            print(line, flush=True)


def run_https_probe(client_probe, relay, gate, peer_events, client_log):
    global stage
    try:
        stage = "https_listener"
        wait_peer_line(relay, "accepted", 10)
        stage = "https_gate"
        gate.sendall(b"G")
        gate.close()
        stage = "https_tls"
        require(client_probe.wait(timeout=30) == 0, "GitHub TLS or HTTPS failed")
        stage = "https_peer_completion"
        relay_exit = relay.wait(timeout=10)
        relay_result = relay.stdout.readline().strip()
        if safe_peer_error(relay_result):
            print(relay_result, flush=True)
        require(relay_exit == 0 and relay_result == "relayed", "Fixture HTTPS relay did not complete")
        local_control = relay.stdout.readline().strip()
        prefix = "OZERO_URNETWORK_FIXTURE_LOCAL_IPV6_DROPPED="
        count = local_control.removeprefix(prefix)
        require(local_control.startswith(prefix) and count.isascii() and count.isdigit() and len(count) <= 9,
                "Invalid local IPv6 control counter")
        print(prefix + count, flush=True)
    except Exception:
        event = lambda name: write_peer_event(peer_events.fileno(), name)
        try:
            stop_with_diagnostics(client_probe, "client", event, lab.stop_process)
            stop_with_diagnostics(relay, "relay", event, lab.stop_process)
        finally:
            report_client_stage(client_log)
            output = relay.stdout.read(4097) if relay.poll() is not None else ""
            report_peer_events(peer_events, output)
        raise
    report_client_stage(client_log)
    report_peer_events(peer_events)


def prepare_fixture_lab(user, handover_fixture):
    global stage
    client, peer = lab.create_bridge_pair()
    stage = "underlay_mtu"
    prepare_underlay_mtu(client, peer)
    policy.LAB.mkdir()
    namespace = lab.command(*lab.netns(client), "/usr/bin/readlink", "/proc/self/ns/net")
    (policy.LAB / "client-netns").write_text(namespace)
    scenario = "urnetwork-handover" if handover_fixture else "urnetwork-fixture"
    environment = policy.isolated_native_workspace_environment(user, scenario)
    calls, state = policy.install_private_resolver()
    # This gateway exists only inside the lab; the peer itself has no default route.
    require(not lab.deb.run_ip(peer, "route", "show", "default"), "Fixture peer has an external route")
    lab.deb.run_ip(client, "route", "add", "default", "via", lab.BRIDGE_ENDPOINT, "dev", "lab0")
    lab.deb.run_ip(client, "route", "add", DESTINATION + "/32", "via", lab.BRIDGE_ENDPOINT, "dev", "lab0")
    lab.command(*lab.netns(client), "/usr/sbin/nft", "-f", "-", data=rules())
    control = policy.LAB / "urnetwork-fixture-https-control"
    control.mkdir(mode=0o700)
    os.chown(control, user.pw_uid, user.pw_gid)
    return client, peer, environment, calls, state, control


def verify_fixture_https(stack, client, user_name, uid, relay, gate, peer_events):
    global stage
    stage = "owner_and_route"
    require_link_mtu(lab.deb.run_ip(client, "-j", "link", "show", "dev", "ozero-urnet"),
                     "ozero-urnet", TUN_MTU, exact=TUN_MTU)
    identity = lease_identity(uid)
    route = json.loads(lab.deb.run_ip(client, "-j", "route", "get", DESTINATION, "uid", str(uid)))
    require(len(route) == 1 and route[0]["dev"] == policy.TUN, "HTTPS bypassed the Policy TUN")
    classifier_before = tunnel_counters(client, policy.TUN)
    urnet_before = tunnel_counters(client, "ozero-urnet")
    direct_before = direct_count(client)
    client_log = stack.enter_context(tempfile.TemporaryFile(mode="w+", encoding="ascii", errors="replace"))
    client_probe = subprocess.Popen([*lab.netns(client), "/usr/sbin/runuser", "-u", user_name, "--",
                                     *worker("client_https", DESTINATION)],
                                    stdout=client_log, stderr=subprocess.DEVNULL)
    stack.callback(lab.stop_process, client_probe)
    run_https_probe(client_probe, relay, gate, peer_events, client_log)
    stage = "https_tunnel_counters"
    for name, before in ((policy.TUN, classifier_before), ("ozero-urnet", urnet_before)):
        after = tunnel_counters(client, name)
        require(all(end > start for start, end in zip(before, after)), "TUN did not transfer both ways")
    stage = "https_physical_guard"
    require(direct_count(client) == direct_before, "HTTPS attempted the physical route")
    stage = "https_ownership"
    require(lease_identity(uid) == identity, "Fixture TUN ownership changed during HTTPS")
    # Once the synthetic peer has exited, the classifier must not turn
    # its protected traffic into a successful direct HTTPS request.
    stage = "peer_loss"
    failed_probe = subprocess.run(probe.client_command(client, user_name, "client_https", DESTINATION),
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=20)
    require(failed_probe.returncode != 0, "HTTPS succeeded after fixture peer loss")
    require(direct_count(client) == direct_before, "Peer loss attempted the physical route")


def exercise(uid, launcher, channel, gate, handover_fixture=False):
    global stage, restoration
    user = pwd.getpwuid(uid)
    client, peer, environment, calls, state, control = prepare_fixture_lab(user, handover_fixture)
    with ExitStack() as stack:
        handover = None
        if handover_fixture:
            fixture_module = SimpleNamespace(**runpy.run_path(
                str(Path(__file__).with_name("smoke_linux_fixture_handover.py"))))
            handover = fixture_module.Fixture(stack, client, peer, uid, "urnetwork")
        stage = "fixture_peer"
        policy.start_service(stack, client, user.pw_name, "stub", uid)
        peer_events = stack.enter_context(tempfile.TemporaryFile(mode="w+b"))
        relay = subprocess.Popen([*lab.netns(peer), *worker("serve", channel.fileno(), uid, peer_events.fileno())],
                                 pass_fds=(channel.fileno(), peer_events.fileno()), stdin=subprocess.DEVNULL,
                                 stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
        stack.callback(relay.stdout.close)
        stack.callback(lab.stop_process, relay)
        channel.close()
        require(select.select([relay.stdout], [], [], 10)[0] and relay.stdout.readline() == "ready\n",
                "URnetwork fixture peer did not start")
        policy.wait_ipv6_ready(client)
        stage = "direct_control_before"
        assert_direct_blocked(client, user.pw_name)
        # Do not let the control route outrank the policy TUN's split defaults.
        lab.deb.run_ip(client, "route", "delete", DESTINATION + "/32", "via", lab.BRIDGE_ENDPOINT, "dev", "lab0")
        with (policy.LAB / "urnetwork-fixture.log").open("w+", encoding="utf-8") as log:
            stage = "application_start"
            command = [*lab.netns(client), "/usr/sbin/runuser", "-u", user.pw_name, "--", "/usr/bin/env",
                       "HOME=" + user.pw_dir, *environment, "OZERO_INSTALLED_POLICY_LAB=1",
                       "OZERO_INSTALLED_URNETWORK_FIXTURE_HTTPS_LAB=1",
                       *(handover.environment if handover else []), "/usr/bin/xvfb-run", "-a", launcher,
                       "--linux-installed-vpn-smoke"]
            app = subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT)
            stack.callback(
                stop_with_diagnostics, app, "app", print_cleanup_event, lab.stop_process,
            )
            try:
                probe.wait_ready(control / "ready", app)
            except Exception:
                report_startup_failure(log)
                raise
            verify_fixture_https(stack, client, user.pw_name, uid, relay, gate, peer_events)
            pending = control / "result.pending"
            pending.write_text("ok", encoding="ascii")
            pending.replace(control / "result")
            stage = "application_cleanup"
            require(app.wait(timeout=120) == 0, "Installed fixture smoke failed")
            log.seek(0)
            lines = log.read().splitlines()
            if handover:
                handover.verify("\n".join(lines))
            for marker in ("OZERO_INSTALLED_URNETWORK_PACKET_FIXTURE_CLEANUP_OK",
                           "OZERO_INSTALLED_LINUX_POLICY_TUN_OK"):
                require(marker in lines, "Missing installed fixture assertion: " + marker)
        stage = "network_cleanup"
        policy.verify_cleanup(client, calls, state)
        stage = "workspace_cleanup"
        policy.verify_native_workspaces_retired()
        stage = "native_tun_cleanup"
        lab.deb.assert_interface_absent(client, "ozero-urnet")
        lab.deb.run_ip(client, "route", "add", DESTINATION + "/32", "via", lab.BRIDGE_ENDPOINT, "dev", "lab0")
        stage = "direct_control_after"
        assert_direct_blocked(client, user.pw_name)
        lab.deb.run_ip(client, "route", "delete", DESTINATION + "/32", "via", lab.BRIDGE_ENDPOINT, "dev", "lab0")
        lab.command(*lab.netns(client), "/usr/sbin/nft", "delete", "table", "inet", TABLE)
        restoration = "verified"
    print("OZERO_URNETWORK_FIXTURE_RESTORATION=" + restoration, flush=True)
    print("OZERO_INSTALLED_URNETWORK_PACKET_FIXTURE_TUN_HTTPS_OK", flush=True)


def isolated(uid, launcher, handover_fixture, descriptors):
    require(len(descriptors) == len(lab.NS_TYPES) + 2, "Missing isolated HTTPS channels")
    with https.inherited_channel(descriptors[-2]) as channel, https.inherited_channel(descriptors[-1]) as gate:
        try:
            policy.isolated(uid, launcher, descriptors[:-2],
                            scenario=lambda owner, app: exercise(owner, app, channel, gate, handover_fixture == "1"))
        except Exception:
            print("OZERO_URNETWORK_FIXTURE_RESTORATION=" + restoration, flush=True)
            print("OZERO_URNETWORK_FIXTURE_FAILED stage=" + stage, flush=True)
            sys.exit(1)


def main():
    global stage
    parser = argparse.ArgumentParser()
    parser.add_argument("--owner-uid", type=int, required=True)
    parser.add_argument("--launcher", required=True)
    parser.add_argument("--handover-fixture", action="store_true")
    args = parser.parse_args()
    launcher = Path(args.launcher).resolve(strict=True)
    require(launcher.name == "Ozero", "Expected installed Ozero launcher")
    saved_stderr = os.dup(2)
    try:
        with open(os.devnull, "w", encoding="ascii") as sink:
            os.dup2(sink.fileno(), 2)
            stage = "supervisor"
            proxy.launch_delayed(args.owner_uid, SCRIPT, launcher, "1" if args.handover_fixture else "0",
                                 egress_script=SCRIPT)
    finally:
        os.dup2(saved_stderr, 2)
        os.close(saved_stderr)


if __name__ == "__main__":
    try:
        main()
    except Exception:
        print("OZERO_URNETWORK_FIXTURE_FAILED stage=" + stage, flush=True)
        sys.exit(1)
