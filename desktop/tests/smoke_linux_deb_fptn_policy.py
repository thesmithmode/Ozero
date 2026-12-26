#!/usr/bin/python3
"""Installed FPTN classifier lab, native pinned upstream peer and no external network."""
import argparse
import base64
from contextlib import ExitStack
import functools
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import pwd
import queue
import runpy
import secrets
import select
import signal
import socket
import ssl
import subprocess
import tempfile
import threading
import time
from types import SimpleNamespace

policy = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_policy.py"))))
native_path = Path(__file__).parent / "native/fptn/real_peer_smoke.py"
native = SimpleNamespace(**runpy.run_path(str(native_path)))
lab, require, RUN = policy.lab, policy.require, policy.RUN
PEER, CLIENT, DESTINATION = "192.0.2.130", "192.0.2.129", "203.0.113.10"
PORT, HTTP_PORTS, SNI = 4430, (18080, 18081), "example.test"
# Each fresh installed FPTN session uses a distinct destination port so the
# kernel never has to accept a repeated TCP tuple across teardown/restart.
# Pinned upstream server assigns a peer-side NAT address per logical session.
# It rewrites the client TUN source before writing into fptn0; the client
# lease address 10.0.0.1 is not the address seen by the server's HTTP/DNS peers.
SERVER_TUN_ADDRESS = ipaddress.IPv4Interface("172.20.0.1/16")
INGRESS_TABLE = "ozero_fptn_marker_ingress"
INGRESS_COUNTERS = (
    "physical_http", "tunnel_http", "tunnel_dns", "unexpected_http", "unexpected_dns",
    "tunnel_syn", "tunnel_ack", "peer_synack", "peer_rst",
)
PEER_TCP_FIELDS = {
    "Tcp": {
        "InSegs": "tcp_in_segments",
        "OutSegs": "tcp_out_segments",
        "RetransSegs": "tcp_retrans_segments",
        "InErrs": "tcp_in_errors",
        "OutRsts": "tcp_out_resets",
        "InCsumErrors": "tcp_in_checksum_errors",
    },
    "TcpExt": {
        "TCPTimeouts": "tcp_timeouts",
        "TCPSynRetrans": "tcp_syn_retransmits",
        "PAWSActive": "tcp_paws_active",
        "PAWSEstab": "tcp_paws_established",
        "ListenOverflows": "tcp_listen_overflows",
        "ListenDrops": "tcp_listen_drops",
        "TCPReqQFullDoCookies": "tcp_req_queue_full_cookies",
        "TCPReqQFullDrop": "tcp_req_queue_full_drops",
        "TCPRcvQDrop": "tcp_receive_queue_drops",
        "TCPBacklogDrop": "tcp_backlog_drops",
    },
}
PEER_RP_FILTERS = ("all", "default", "lo", "lab1", "fptn0")


def parse_proc_net_counters(snmp, netstat, rp_filter):
    """Normalize selected kernel counters; reject malformed/duplicate records."""
    result = {name: None for fields in PEER_TCP_FIELDS.values() for name in fields.values()}
    for source, expected_prefix in ((snmp, "Tcp"), (netstat, "TcpExt")):
        lines = source.splitlines()
        index = 0
        while index < len(lines):
            header = lines[index]
            prefix, separator, names = header.partition(":")
            if not separator or prefix != expected_prefix:
                index += 1
                continue
            if index + 1 >= len(lines):
                raise ValueError("incomplete proc counter record")
            value_prefix, value_separator, values = lines[index + 1].partition(":")
            fields = PEER_TCP_FIELDS[prefix]
            if value_prefix != prefix or not value_separator:
                raise ValueError("mismatched proc counter record")
            name_list, value_list = names.split(), values.split()
            if len(name_list) != len(value_list) or len(set(name_list)) != len(name_list):
                raise ValueError("invalid proc counter columns")
            for field, output_name in fields.items():
                if field in name_list:
                    value = value_list[name_list.index(field)]
                    if not value.isdecimal():
                        raise ValueError("invalid proc counter value")
                    result[output_name] = int(value)
            index += 2
    filter_values = rp_filter.split()
    if len(filter_values) != len(PEER_RP_FILTERS) or any(value not in {"0", "1", "2"} for value in filter_values):
        raise ValueError("invalid rp_filter record")
    result.update({"rp_filter_" + key: int(value) for key, value in zip(PEER_RP_FILTERS, filter_values)})
    return result


def is_server_session_address(address):
    network = SERVER_TUN_ADDRESS.network
    return address in network and address not in {
        network.network_address, network.broadcast_address, SERVER_TUN_ADDRESS.ip,
    }


def marker_source(source):
    address = ipaddress.IPv4Address(source)
    if str(address) == CLIENT:
        return "fptn-physical", str(address)
    require(is_server_session_address(address), "Unexpected isolated FPTN peer source")
    return "fptn-tunnel", str(address)


def parse_marker_transcript(lines):
    """Accept only canonical synthetic marker addresses, never child output."""
    events = []
    for line in lines:
        kind, separator, source = line.partition(":")
        require(separator and kind in {"fptn-physical", "fptn-tunnel", "dns"},
                "Unexpected isolated FPTN marker record")
        actual_kind, address = marker_source(source)
        require(actual_kind == ("fptn-tunnel" if kind == "dns" else kind),
                "FPTN marker was attributed to the wrong ingress")
        events.append((kind, address))
    return events


def verify_marker_transcript(lines):
    """Require exact HTTP ordering and actual DNS from each protected cycle."""
    events = parse_marker_transcript(lines)
    # The source is a canonical address from the isolated test topology only.
    # This diagnostic never includes credentials or arbitrary child output.
    print("OZERO_FPTN_PEER_MARKER_TRANSCRIPT=" + ",".join(kind + ":" + address for kind, address in events),
          flush=True)
    expected = ["fptn-physical", "fptn-physical", "fptn-tunnel", "fptn-tunnel", "fptn-physical",
                "fptn-physical", "fptn-tunnel", "fptn-tunnel", "fptn-physical"]
    require([kind for kind, _ in events if kind != "dns"] == expected,
            "FPTN marker source/order did not distinguish tunnel from physical egress")
    cycle_events = {2: [], 6: []}
    http_count = 0
    for kind, address in events:
        if kind == "dns":
            # Each cycle begins after two physical controls and ends at the
            # next physical control. Do not attribute one cycle's DNS to both.
            cycle = 2 if 2 <= http_count <= 4 else 6 if 6 <= http_count <= 8 else None
            require(cycle is not None, "DNS marker arrived outside a protected FPTN cycle")
            cycle_events[cycle].append((kind, address))
        else:
            if kind == "fptn-tunnel":
                cycle_events[2 if http_count < 4 else 6].append((kind, address))
            http_count += 1
    for observed in cycle_events.values():
        require(sum(kind == "fptn-tunnel" for kind, _ in observed) == 2 and
                any(kind == "dns" for kind, _ in observed) and
                len({address for _, address in observed}) == 1,
                "HTTP and DNS did not use the same assigned FPTN session on each connection")


def marker_ingress_rules():
    # Observe the actual kernel ingress in addition to the service's source
    # address. A spoofed private source on lab1 is not a tunnel observation.
    network = SERVER_TUN_ADDRESS.network
    declarations = "\n".join(f"counter {name} {{ }}" for name in INGRESS_COUNTERS)
    http_ports = "{ " + ", ".join(str(port) for port in HTTP_PORTS) + " }"
    return f"""
table inet {INGRESS_TABLE} {{
 {declarations}
 chain input {{
  type filter hook input priority -10; policy accept;
  # These counters have no verdict: they observe handshake direction without
  # changing the existing strict ingress classification or packet handling.
  iifname "fptn0" ip saddr {network} ip daddr {DESTINATION} tcp dport {http_ports} tcp flags & (syn | ack) == syn counter name tunnel_syn
  iifname "fptn0" ip saddr {network} ip daddr {DESTINATION} tcp dport {http_ports} tcp flags & (syn | ack) == ack counter name tunnel_ack
  iifname "lab1" ip saddr {CLIENT} ip daddr {DESTINATION} tcp dport {http_ports} counter name physical_http return
  iifname "fptn0" ip saddr {network} ip daddr {DESTINATION} tcp dport {http_ports} counter name tunnel_http return
  iifname "fptn0" ip saddr {network} ip daddr {policy.DNS} udp dport 53 counter name tunnel_dns return
  ip daddr {DESTINATION} tcp dport {http_ports} counter name unexpected_http
  ip daddr {policy.DNS} udp dport 53 counter name unexpected_dns
  ip daddr {policy.DNS} tcp dport 53 counter name unexpected_dns
 }}
 chain output {{
  type filter hook output priority -10; policy accept;
  oifname "fptn0" ip saddr {DESTINATION} ip daddr {network} tcp sport {http_ports} tcp flags & (syn | ack) == (syn | ack) counter name peer_synack
  oifname "fptn0" ip saddr {DESTINATION} ip daddr {network} tcp sport {http_ports} tcp flags & rst == rst counter name peer_rst
 }}
}}
"""


def parse_marker_ingress_counters(snapshot):
    counters = {}
    for item in snapshot["nftables"]:
        if "counter" not in item:
            continue
        counter = item["counter"]
        name = counter["name"]
        packets = counter["packets"]
        require(counter["family"] == "inet" and counter["table"] == INGRESS_TABLE and
                name in INGRESS_COUNTERS and name not in counters and type(packets) is int and packets >= 0,
                "Unexpected isolated FPTN ingress counter")
        counters[name] = packets
    require(set(counters) == set(INGRESS_COUNTERS), "Missing isolated FPTN ingress counters")
    return counters


def verify_marker_ingress_counters(snapshot):
    counters = parse_marker_ingress_counters(snapshot)
    print("OZERO_FPTN_PEER_INGRESS_COUNTS=" + json.dumps(counters, sort_keys=True), flush=True)
    require(counters["physical_http"] >= 5 and counters["tunnel_http"] >= 4 and
            counters["tunnel_dns"] >= 2 and counters["unexpected_http"] == counters["unexpected_dns"] == 0,
            "Actual FPTN packet ingress disagreed with the physical/tunnel marker transcript")


def failed_peer_evidence(namespace, markers):
    # Preserve the original app failure; the marker service and nft observer
    # still belong to the isolated peer. Never emit arbitrary stderr/stdout.
    try:
        lab.stop_process(markers)
        output, _ = markers.communicate(timeout=5)
        require(isinstance(output, str) and len(output) <= 8192, "Oversized diagnostic transcript")
        lines = output.splitlines()
        require(len(lines) <= 64, "Oversized diagnostic transcript")
        events = parse_marker_transcript(lines)
        print("OZERO_FPTN_FAILURE_PEER_MARKER_TRANSCRIPT=" +
              ",".join(kind + ":" + address for kind, address in events), flush=True)
    except Exception:
        print("OZERO_FPTN_FAILURE_PEER_MARKER_TRANSCRIPT=UNAVAILABLE", flush=True)
    try:
        counters = peer_tcp_diagnostics(namespace)
        print("OZERO_FPTN_FAILURE_PEER_TCP_DIAGNOSTICS=" + json.dumps(counters, sort_keys=True), flush=True)
    except Exception:
        print("OZERO_FPTN_FAILURE_PEER_TCP_DIAGNOSTICS=UNAVAILABLE", flush=True)
    try:
        snapshot = json.loads(lab.command(*native.inside(
            namespace, "/usr/sbin/nft", "-j", "list", "table", "inet", INGRESS_TABLE)))
        counters = parse_marker_ingress_counters(snapshot)
        print("OZERO_FPTN_FAILURE_PEER_INGRESS_COUNTS=" + json.dumps(counters, sort_keys=True), flush=True)
    except Exception:
        print("OZERO_FPTN_FAILURE_PEER_INGRESS_COUNTS=UNAVAILABLE", flush=True)


def peer_tcp_diagnostics(namespace):
    snmp = lab.command(*native.inside(namespace, "/bin/cat", "/proc/net/snmp"))
    netstat = lab.command(*native.inside(namespace, "/bin/cat", "/proc/net/netstat"))
    keys = ["net.ipv4.conf." + name + ".rp_filter" for name in PEER_RP_FILTERS]
    rp_filter = lab.command(*native.inside(namespace, "/usr/sbin/sysctl", "-n", *keys))
    return parse_proc_net_counters(snmp, netstat, rp_filter)


def verify_cycle_stages(observed):
    prefix = "OZERO_INSTALLED_FPTN_CYCLE_"
    stages = ("CLASSIFIER_READY", "NUMERIC_HTTP_STARTED", "NUMERIC_HTTP_OK",
              "FAKEIP_DNS_STARTED", "FAKEIP_DNS_OK", "FAKEIP_HTTP_STARTED", "FAKEIP_HTTP_OK")
    expected = [f"{prefix}{cycle}_{stage}" for cycle in (1, 2) for stage in stages]
    require([line for line in observed if line.startswith(prefix)] == expected,
            "Installed FPTN cycle stage evidence is incomplete or out of order")


def install_marker_ingress_observer(namespace):
    # Upstream starts its listener before opening the TUN. Wait for the
    # expected exact link/address rather than observing this startup race.
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        result = native.ip(namespace, "-j", "-4", "address", "show", "dev", "fptn0", check=False)
        if result.returncode == 0:
            links = json.loads(result.stdout)
            if (len(links) == 1 and "UP" in links[0]["flags"] and
                    {(row["local"], row["prefixlen"]) for row in links[0]["addr_info"]} ==
                    {(str(SERVER_TUN_ADDRESS.ip), SERVER_TUN_ADDRESS.network.prefixlen)}):
                break
        time.sleep(.1)
    else:
        raise RuntimeError("Pinned FPTN server did not configure the expected peer-side NAT pool")
    lab.command(*native.inside(namespace, "/usr/sbin/nft", "-f", "-"), data=marker_ingress_rules())


def serve_http(listener):
    client, source = listener.accept()
    with client, client.makefile("rb") as stream:
        client.settimeout(10)
        require(stream.readline(256) == b"GET /ozero-vpn-smoke HTTP/1.1\r\n",
                "Unexpected isolated FPTN marker request")
        for _ in range(32):
            if stream.readline(2048) == b"\r\n":
                break
        else:
            raise RuntimeError("Malformed isolated FPTN marker headers")
        kind, address = marker_source(source[0])
        body = kind.encode("ascii")
        client.sendall(b"HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: %d\r\n\r\n%s"
                       % (len(body), body))
        print(body.decode("ascii") + ":" + address, flush=True)


def serve_markers():
    require(os.geteuid() != 0, "The isolated FPTN marker peer must be unprivileged")
    with ExitStack() as stack:
        listeners = []
        for port in HTTP_PORTS:
            listener = stack.enter_context(socket.socket(socket.AF_INET, socket.SOCK_STREAM))
            listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            listener.bind((DESTINATION, port))
            listener.listen(8)
            listeners.append(listener)
        dns = stack.enter_context(socket.socket(socket.AF_INET, socket.SOCK_DGRAM))
        dns.bind((policy.DNS, 53))
        print("ready", flush=True)
        while True:
            readable, _, _ = select.select([*listeners, dns], [], [], 300)
            require(readable, "Isolated FPTN marker peer timed out")
            for ready in readable:
                if ready in listeners:
                    serve_http(ready)
                else:
                    packet, source = dns.recvfrom(2048)
                    resolved = set()
                    reply = policy.policy_dns_answer(packet, resolved)
                    dns.sendto(reply, source)
                    if DESTINATION in resolved:
                        kind, address = marker_source(source[0])
                        require(kind == "fptn-tunnel", "Physical FPTN DNS marker was delivered")
                        print("dns:" + address, flush=True)


def start_markers(stack, namespace, user):
    process = subprocess.Popen(
        [*lab.netns(namespace), "/usr/sbin/runuser", "-u", user.pw_name, "--", *RUN, "-c",
         'import runpy,sys; runpy.run_path(sys.argv[1])["serve_markers"]()', str(Path(__file__).resolve())],
        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
    )
    stack.callback(process.stdout.close)
    stack.callback(lab.stop_process, process)
    require(select.select([process.stdout], [], [], 10)[0] and process.stdout.readline() == "ready\n",
            "Isolated FPTN marker peer did not start")
    return process


def create_peer(stack, namespace, root, server, passwd, user):
    key, cert, users = root / "server.key", root / "server.crt", root / "users.list"
    native.command(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                    "-keyout", key, "-out", cert, "-days", "1", "-subj", "/CN=" + SNI])
    username, password = "testuser", secrets.token_hex(24)
    subprocess.run([passwd, "--add-user", username, "--userfile", str(users)],
                   input=(password + "\n" + password + "\n").encode(), stdout=subprocess.DEVNULL,
                   stderr=subprocess.DEVNULL, check=True, timeout=20)
    require(users.is_file() and users.stat().st_size > 0, "Synthetic FPTN user was not created")
    fingerprint = hashlib.md5(ssl.PEM_cert_to_DER_cert(cert.read_text()), usedforsecurity=False).hexdigest()
    token = {
        "version": 1, "username": username, "password": password,
        "servers": [{"name": "isolated", "host": PEER, "port": PORT, "md5_fingerprint": fingerprint}],
    }
    token_path = policy.LAB / "fptn-token"
    token_path.write_text("fptn:" + base64.b64encode(json.dumps(token).encode()).decode("ascii"))
    os.chown(token_path, 0, user.pw_gid)
    token_path.chmod(0o640)
    shims = root / "shims"
    shims.mkdir()
    for name in ("systemctl", "sysctl"):
        shim = shims / name
        shim.write_text("#!/bin/sh\nexit 0\n")
        shim.chmod(0o755)
    # Same service/sysctl isolation as the existing real-peer native host test.
    peer = native.spawn(native.inside(
        namespace, "unshare", "--mount", "--propagation", "private", "--",
        *RUN, str(native_path), "--isolated-server", shims, server,
        "--server-key=" + str(key), "--server-crt=" + str(cert),
        "--out-network-interface=lab1", "--server-port=" + str(PORT),
        "--tun-interface-name=fptn0", "--userfile=" + str(users), "--data-dir=" + str(root),
        "--enable-detect-probing=false", "--enable-domain-blacklist-filter=false",
        "--enable-ads-filter=false", "--enable-torrent-filter=false",
        "--enable-spam-filter=false", "--use-remote-server-auth=false",
    ))
    stack.callback(native.reap, peer)
    native.wait_listener(namespace, peer, PORT)
    return peer


def exact_native_child(namespace, uid, launcher):
    """Admit exactly one child of the installed launcher in the synthetic namespace."""
    candidates = []
    for field in lab.command("/usr/sbin/ip", "netns", "pids", namespace).split():
        pid = int(field)
        try:
            executable = Path(os.readlink(f"/proc/{pid}/exe"))
            if executable != Path("/usr/libexec/ozero/fptn/fptn-desktop-host"):
                continue
            require(executable.stat().st_uid == 0 and executable.stat().st_mode & 0o6022 == 0,
                    "The installed FPTN launcher is not the immutable packaged executable")
            status = dict(line.split(":", 1) for line in Path(f"/proc/{pid}/status").read_text().splitlines()
                          if ":" in line)
            if int(status["Uid"].split()[0]) != uid:
                continue
            parent = int(status["PPid"])
            if Path(os.readlink(f"/proc/{parent}/exe")).resolve() != Path(launcher).resolve():
                continue
            if os.stat(f"/proc/{pid}/ns/net").st_ino != os.stat(f"/proc/{parent}/ns/net").st_ino:
                continue
            candidates.append(pid)
        except FileNotFoundError:
            continue
    require(len(candidates) == 1, "Expected exactly one owned synthetic FPTN native child")
    return candidates[0]


def verify_unprivileged_native_tun(namespace, user, launcher, cycle):
    pid = exact_native_child(namespace, user.pw_uid, launcher)
    status = dict(line.split(":", 1) for line in Path(f"/proc/{pid}/status").read_text().splitlines()
                  if ":" in line)
    require(list(map(int, status["Uid"].split())) == [user.pw_uid] * 4 and
            int(status["CapEff"].strip(), 16) == 0 and int(status["CapPrm"].strip(), 16) == 0
            and status["NoNewPrivs"].strip() == "1", "FPTN runner did not remain unprivileged")
    descriptors = []
    for path in Path(f"/proc/{pid}/fd").iterdir():
        try:
            if os.readlink(path) == "/dev/net/tun":
                descriptors.append(path.name)
        except FileNotFoundError:
            continue
    require(len(descriptors) == 1, "FPTN runner did not own exactly one actual TUN descriptor")
    fdinfo = Path(f"/proc/{pid}/fdinfo/{descriptors[0]}").read_text().splitlines()
    require(any(line.startswith("iff:") and line.split(":", 1)[1].strip() == "ozero-fptn" for line in fdinfo),
            "FPTN runner did not attach its precreated named TUN")
    links = json.loads(native.ip(namespace, "-j", "address", "show", "dev", "ozero-fptn").stdout)
    require(len(links) == 1 and links[0]["ifname"] == "ozero-fptn" and links[0]["mtu"] == 1420
            and "UP" in links[0]["flags"], "FPTN root-configured TUN state is incomplete")
    addresses = {(str(ipaddress.ip_address(row["local"])), row["prefixlen"])
                 for row in links[0]["addr_info"] if row["scope"] == "global"}
    require(addresses == {("10.0.0.1", 32), ("fd00::1", 126)},
            "FPTN root-configured TUN addresses changed")
    states = []
    for path in lab.deb.STATE_DIRECTORY.glob("*.json"):
        value = json.loads(path.read_text())
        if value.get("mode") == "fptn-tun":
            states.append(value)
    require(len(states) == 1 and states[0]["phase"] == "active" and states[0]["uid"] == user.pw_uid
            and states[0]["interfaceName"] == "ozero-fptn" and states[0]["linkIndex"] == links[0]["ifindex"],
            "FPTN native TUN did not match its root-owned active helper lease")
    require(exact_native_child(namespace, user.pw_uid, launcher) == pid,
            "FPTN native runner changed during TUN proof")
    receipt = policy.LAB / f"fptn-tun-proof-{cycle}"
    temporary = receipt.with_suffix(".tmp")
    with temporary.open("x") as stream:
        stream.write("verified\n")
    temporary.chmod(0o644)
    os.link(temporary, receipt, follow_symlinks=False)
    temporary.unlink()
    print("OZERO_INSTALLED_FPTN_NATIVE_UNPRIVILEGED_TUN_OK", flush=True)


def kill_exact_child(namespace, uid, launcher):
    pid = exact_native_child(namespace, uid, launcher)
    fd = os.pidfd_open(pid)
    try:
        require(exact_native_child(namespace, uid, launcher) == pid, "FPTN child ownership changed")
        signal.pidfd_send_signal(fd, signal.SIGKILL)
    finally:
        os.close(fd)
    print("OZERO_FPTN_LAB_EXACT_CHILD_SIGKILL", flush=True)


def run_installed(client, peer, launcher, user, runtime_environment, https_probe=None):
    extra_environment = ["OZERO_INSTALLED_FPTN_HTTPS_LAB=1"] if https_probe is not None else []
    if https_probe is not None and https_probe.handover is not None:
        extra_environment.extend(https_probe.handover.environment)
    process = subprocess.Popen(
        [*lab.netns(client), "/usr/sbin/runuser", "-u", user.pw_name, "--", "/usr/bin/env",
         "HOME=" + user.pw_dir, *runtime_environment, "OZERO_INSTALLED_POLICY_LAB=1", "OZERO_INSTALLED_POLICY_FPTN=1",
         *extra_environment, "/usr/bin/xvfb-run", "-a", launcher, "--linux-installed-vpn-smoke"],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    lines = queue.Queue()
    def collect():
        for line in process.stdout:
            lines.put(line.rstrip("\n"))
        lines.put(None)
    threading.Thread(target=collect, daemon=True).start()
    deadline = time.monotonic() + 420
    observed = []
    killed = False
    proofs = 0
    https_done = False
    try:
        while time.monotonic() < deadline:
            line = lines.get(timeout=max(0.1, deadline - time.monotonic()))
            if line is None:
                break
            if line.startswith("OZERO_"):
                print(line, flush=True)
                observed.append(line)
            if line.startswith("OZERO_INSTALLED_FPTN_EGRESS_V4="):
                proofs += 1
                require(proofs <= 2, "Unexpected extra installed FPTN TUN proof")
                # The native process waits for the proof receipt before starting
                # the classifier, so this is a pre-cycle counter baseline.
                try:
                    snapshot = json.loads(lab.command(*native.inside(
                        peer, "/usr/sbin/nft", "-j", "list", "table", "inet", INGRESS_TABLE)))
                    values = parse_marker_ingress_counters(snapshot)
                    print(f"OZERO_FPTN_CYCLE_{proofs}_PEER_BASELINE=" + json.dumps(values, sort_keys=True),
                          flush=True)
                except Exception:
                    print(f"OZERO_FPTN_CYCLE_{proofs}_PEER_BASELINE=UNAVAILABLE", flush=True)
                try:
                    tcp_values = peer_tcp_diagnostics(peer)
                    print(f"OZERO_FPTN_CYCLE_{proofs}_PEER_TCP_BASELINE=" +
                          json.dumps(tcp_values, sort_keys=True), flush=True)
                except Exception:
                    print(f"OZERO_FPTN_CYCLE_{proofs}_PEER_TCP_BASELINE=UNAVAILABLE", flush=True)
                verify_unprivileged_native_tun(client, user, launcher, proofs)
            if line == "OZERO_INSTALLED_FPTN_POLICY_TRAFFIC_OK" and https_probe is not None and not https_done:
                https_probe()
                https_done = True
            if line == "OZERO_INSTALLED_FPTN_KILL_READY":
                require(not killed, "Duplicate FPTN native loss stage")
                kill_exact_child(client, user.pw_uid, launcher)
                killed = True
        require(process.wait(timeout=max(1, deadline - time.monotonic())) == 0,
                "Installed FPTN policy app failed")
    finally:
        lab.stop_process(process)
        process.stdout.close()
    for marker, count in {
        "OZERO_INSTALLED_FPTN_AUTH_FAILURE_CLEANUP_OK": 1,
        "OZERO_INSTALLED_FPTN_AUTO_FALLBACK_READY": 1,
        "OZERO_INSTALLED_FPTN_POLICY_TRAFFIC_OK": 2,
        "OZERO_INSTALLED_FPTN_POLICY_STOP_OK": 2,
        "OZERO_INSTALLED_FPTN_FAILURE_GUARD_OK": 1,
        "OZERO_INSTALLED_FPTN_POLICY_TRAFFIC_CLEANUP_OK": 1,
        "OZERO_INSTALLED_LINUX_POLICY_TUN_OK": 1,
    }.items():
        require(observed.count(marker) == count, "Missing installed FPTN proof: " + marker)
    verify_cycle_stages(observed)
    if https_probe is not None and https_probe.handover is not None:
        https_probe.handover.verify("\n".join(observed))
    require(killed and proofs == 2, "Installed FPTN native ownership or interruption proof is incomplete")
    require(https_probe is None or https_done, "Missing FPTN HTTPS probe")
    addresses = [str(ipaddress.IPv4Address(line.split("=", 1)[1])) for line in observed
                 if line.startswith("OZERO_INSTALLED_FPTN_EGRESS_V4=")]
    require(addresses == ["10.0.0.1", "10.0.0.1"], "Missing independent FPTN TUN addresses")


def exercise(uid, launcher, server, passwd, prepare_https=None):
    user = pwd.getpwuid(uid)
    client, peer = lab.create_pair()
    # 192.0.2.1 through .3 are reserved native Bridge return addresses. Keep
    # both synthetic endpoints outside that pool instead of weakening the helper.
    for namespace, device, old, new in ((client, "lab0", "192.0.2.1", CLIENT),
                                        (peer, "lab1", "192.0.2.2", PEER)):
        lab.deb.run_ip(namespace, "address", "del", old + "/30", "dev", device)
        lab.deb.run_ip(namespace, "address", "add", new + "/30", "dev", device)
    policy.LAB.mkdir()
    (policy.LAB / "client-netns").write_text(lab.command(*lab.netns(client), "/usr/bin/readlink", "/proc/self/ns/net"))
    runtime_environment = policy.isolated_native_workspace_environment(user, "fptn")
    calls, state = policy.install_private_resolver()
    lab.deb.run_ip(client, "route", "add", "default", "via", PEER, "dev", "lab0")
    for address in (DESTINATION, policy.DNS):
        lab.deb.run_ip(peer, "address", "add", address + "/32", "dev", "lo")
    native.command(native.inside(peer, "sysctl", "-w", "net.ipv4.ip_forward=1",
                                 "net.ipv4.conf.all.rp_filter=0", "net.ipv4.conf.default.rp_filter=0",
                                 "net.ipv4.ip_unprivileged_port_start=0"))
    with tempfile.TemporaryDirectory(prefix="ozero-fptn-peer-") as directory, ExitStack() as stack:
        upstream = create_peer(stack, peer, Path(directory), server, passwd, user)
        install_marker_ingress_observer(peer)
        markers = start_markers(stack, peer, user)
        policy.wait_ipv6_ready(client)
        baseline = lab.deb.network_policy_state(client)
        https_probe = prepare_https(uid, client, peer, stack) if prepare_https is not None else None
        try:
            run_installed(client, peer, launcher, user, runtime_environment, https_probe)
        except Exception:
            failed_peer_evidence(peer, markers)
            raise
        require(upstream.poll() is None and markers.poll() is None, "Controlled FPTN peer exited early")
        lab.stop_process(markers)
        verify_marker_transcript(markers.stdout.read().splitlines())
        snapshot = json.loads(lab.command(*native.inside(
            peer, "/usr/sbin/nft", "-j", "list", "table", "inet", INGRESS_TABLE)))
        verify_marker_ingress_counters(snapshot)
        lab.command(*native.inside(peer, "/usr/sbin/nft", "delete", "table", "inet", INGRESS_TABLE))
        print("OZERO_INSTALLED_FPTN_PEER_SOURCE_AND_INGRESS_OK", flush=True)
        policy.verify_cleanup(client, calls, state, cycles=2)
        policy.verify_native_workspaces_retired()
        lab.deb.assert_interface_absent(client, "ozero-fptn")
        require(lab.deb.network_policy_state(client) == baseline, "Client routing was not restored")
        if https_probe is not None:
            https_probe.finish()
        upstream.terminate()
        require(upstream.wait(timeout=25) == 0, "Independent FPTN peer did not stop cleanly")
        require(native.ip(peer, "link", "show", "dev", "fptn0", check=False).returncode != 0,
                "Independent FPTN peer interface survived cleanup")
    print("OZERO_INSTALLED_FPTN_POLICY_LAB_OK", flush=True)


def isolated(uid, launcher, server, passwd, descriptors):
    policy.isolated(uid, launcher, descriptors, scenario=functools.partial(exercise, server=server, passwd=passwd))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--owner-uid", type=int, required=True)
    parser.add_argument("--launcher", required=True)
    parser.add_argument("--server", required=True)
    parser.add_argument("--passwd", required=True)
    args = parser.parse_args()
    require(os.geteuid() == 0 and args.owner_uid > 0, "Requires root with an unprivileged caller")
    launcher = Path(args.launcher).resolve(strict=True)
    server = Path(args.server).resolve(strict=True)
    passwd = Path(args.passwd).resolve(strict=True)
    require(launcher.name == "Ozero" and server.name == "fptn-server" and passwd.name == "fptn-passwd",
            "Expected the installed application and pinned upstream executables")
    with ExitStack() as stack:
        descriptors = []
        for kind in lab.NS_TYPES:
            fd = os.open("/proc/self/ns/" + kind, os.O_RDONLY)
            stack.callback(os.close, fd)
            descriptors.append(fd)
        subprocess.run(
            ["/usr/bin/unshare", "--mount", "--net", "--pid", "--fork", "--kill-child", "--mount-proc",
             "--propagation", "private", "--", *RUN, "-c",
             'import runpy,sys; runpy.run_path(sys.argv[1])["isolated"]('
             'int(sys.argv[2]),sys.argv[3],sys.argv[4],sys.argv[5],list(map(int,sys.argv[6:])))',
             str(Path(__file__).resolve()), str(args.owner_uid), str(launcher), str(server), str(passwd),
             *map(str, descriptors)],
            check=True, pass_fds=descriptors, timeout=540,
            env={"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "LC_ALL": "C.UTF-8", "HOME": "/",
                 **policy.coverage_child_environment()},
        )


if __name__ == "__main__":
    main()
