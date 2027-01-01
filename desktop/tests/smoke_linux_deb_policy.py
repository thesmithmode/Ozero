#!/usr/bin/python3
"""Exercise the installed app's Linux policy TUN with no path to a physical network."""

import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import pwd
import runpy
import select
import shutil
import socket
import subprocess
import sys
import threading
import time
import uuid
import zipfile
from types import SimpleNamespace


# Reuse the Debian lab's veth topology, namespace commands and resolver journal.
lab = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_warp.py"))))
require = lab.require
LAB = Path("/run/ozero-policy-lab")
DNS = "1.1.1.1"
TUN = "ozero-sbox"
EXPECTED = {"203.0.113.7": b"policy-ipv4", "2001:db8::7": b"policy-ipv6", "ozero.test": b"policy-domain"}
GROUP_EXPECTED = {
    "203.0.113.15": b"policy-process-name",
    "2001:db8::15": b"policy-process-path",
    "203.0.113.7": b"policy-ipv4",
    "2001:db8::7": b"policy-ipv6",
    "allowed.ozero.test": b"policy-allowed",
    "203.0.113.16": b"policy-process-name-retry",
    "2001:db8::16": b"policy-process-path-retry",
    "203.0.113.8": b"policy-ipv4-retry",
    "2001:db8::8": b"policy-ipv6-retry",
    "overlap.ozero.test": b"policy-overlap",
}
DIRECT_DNS = "77.88.8.8"
DIRECT_IP = "203.0.113.9"
GF_DEST = "203.0.113.14"
# Xray only permits plain VLESS on a private IP or domain. The peer is RFC1918 and isolated.
GF_PEER = "10.253.164.2"
GF_PORT = 1082
GF_MARKER = b"policy-gfvpn"
XRAY_RESOURCE = "native/gfvpn/linux-x86_64/xray"
POLICY_DOMAIN_IPS = {
    b"ozero.test": "203.0.113.10",
    b"allowed.ozero.test": "203.0.113.11",
    b"blocked.ozero.test": "203.0.113.12",
    b"overlap.ozero.test": "203.0.113.13",
}
POLICY_IP_DOMAINS = {address: name.decode("ascii") for name, address in POLICY_DOMAIN_IPS.items()}
RUN = ("/usr/bin/python3", "-I", "-B")
installed_coverage = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("installed_linux_coverage.py"))))


def coverage_child_environment():
    return installed_coverage.coverage_child_environment()


def coverage_java_environment(user, scenario, base_options=""):
    return installed_coverage.java_environment(user.pw_uid, scenario, base_options)


def read_exact(stream, size):
    data = stream.read(size)
    if len(data) != size:
        raise EOFError("Unfinished SOCKS negotiation")
    return data


def read_address(stream, kind):
    if kind == 3:
        name = read_exact(stream, read_exact(stream, 1)[0]).decode("ascii").lower().rstrip(".")
    elif kind in (1, 4):
        family, size = (socket.AF_INET, 4) if kind == 1 else (socket.AF_INET6, 16)
        name = socket.inet_ntop(family, read_exact(stream, size))
    else:
        raise RuntimeError("Unexpected SOCKS address family")
    return name, int.from_bytes(read_exact(stream, 2), "big")


def read_destination(stream, header=None, https_target=None):
    version, command, reserved, kind = header or read_exact(stream, 4)
    require((version, command, reserved) == (5, 1, 0),
            f"Expected SOCKS5 CONNECT: version={version} command={command} reserved={reserved}")
    name, port = read_address(stream, kind)
    if https_target is not None and (name, port) == (https_target, 443):
        return name, port
    require(port == 18080, "Unexpected destination port")
    return name


def policy_dns_answer(packet, resolved=None):
    # Resolve only lab names. The synthetic address is outside the policy IP groups.
    require(len(packet) >= 17 and packet[2] & 0xF8 == 0 and packet[4:6] == b"\x00\x01",
            "Invalid policy DNS query")
    offset = 12
    labels = []
    while True:
        require(offset < len(packet), "Incomplete policy DNS name")
        length = packet[offset]
        offset += 1
        require(length <= 63 and offset + length <= len(packet), "Invalid policy DNS label")
        if length == 0:
            break
        labels.append(packet[offset:offset + length].lower())
        offset += length
    require(offset + 4 <= len(packet) and offset <= 267, "Incomplete policy DNS question")
    question = packet[12:offset + 4]
    qtype = int.from_bytes(packet[offset:offset + 2], "big")
    qclass = int.from_bytes(packet[offset + 2:offset + 4], "big")
    address = POLICY_DOMAIN_IPS.get(b".".join(labels))
    if address is None or qclass != 1:
        return packet[:2] + bytes.fromhex("81830001000000000000") + question
    if qtype == 1:
        if resolved is not None:
            resolved.add(address)
        return (packet[:2] + bytes.fromhex("81800001000100000000") + question
                + bytes.fromhex("c00c00010001000000000004") + socket.inet_aton(address))
    # The lab has no IPv6 DNS answer for these names.
    return packet[:2] + bytes.fromhex("81800001000000000000") + question


def dns_datagram(packet, resolved=None):
    import io
    stream = io.BytesIO(packet)
    require(read_exact(stream, 3) == b"\x00\x00\x00", "Invalid SOCKS UDP header or fragmentation")
    kind = read_exact(stream, 1)[0]
    host, port = read_address(stream, kind)
    require((host, port) == (DNS, 53), "Unexpected SOCKS UDP destination")
    return packet[:stream.tell()] + policy_dns_answer(stream.read(), resolved)


def require_dns_association_address(host, port):
    # sing's SOCKS client supplies the destination here. RFC 1928 also allows
    # an unspecified endpoint when the client does not know its UDP address.
    require((host, port) in ((DNS, 53), ("0.0.0.0", 0), ("::", 0)),
            "Unexpected SOCKS UDP association address")


def policy_destination(destination, resolved):
    # FakeIP can restore a domain locally without issuing an upstream DNS query.
    # A numeric destination is accepted as a domain only after its exact lab A answer.
    name = POLICY_IP_DOMAINS.get(destination)
    if name is None:
        return destination
    require(resolved is not None and destination in resolved, "Policy address was not resolved by lab DNS")
    return name


def serve_dns_association(client, stream, kind, resolved=None):
    # The relay is local, accepts only the configured DNS endpoint and never forwards traffic.
    require_dns_association_address(*read_address(stream, kind))
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as relay:
        relay.bind((lab.ENDPOINT, 0))
        client.sendall(b"\x05\x00\x00\x01" + socket.inet_aton(lab.ENDPOINT)
                       + relay.getsockname()[1].to_bytes(2, "big"))
        print("OZERO_POLICY_PEER_DNS_ASSOCIATED", file=sys.stderr, flush=True)
        while True:
            readable, _, _ = select.select([client, relay], [], [], 160)
            require(readable, "SOCKS UDP association timed out")
            if client in readable:
                require(not client.recv(1), "Unexpected SOCKS UDP control data")
                return
            packet, source = relay.recvfrom(4096)
            require(source[0] == client.getpeername()[0], "Unexpected SOCKS UDP source")
            relay.sendto(dns_datagram(packet, resolved), source)


def serve_marker(listener, client, remaining, ordered=False, lock=None, resolved=None, https_relay=None):
    client.settimeout(10)
    with client.makefile("rb") as stream:
        try:
            version, count = read_exact(stream, 2)
        except EOFError:
            # A readiness TCP connection may close before the SOCKS greeting.
            return False
        require(version == 5 and 0 in read_exact(stream, count), "Expected SOCKS5 without authentication")
        client.sendall(b"\x05\x00")
        header = read_exact(stream, 4)
        if header[:3] == b"\x05\x03\x00":
            serve_dns_association(client, stream, header[3], resolved)
            return False
        destination = read_destination(stream, header, GF_DEST if https_relay is not None else None)
        if https_relay is not None and destination == (GF_DEST, 443):
            client.sendall(bytes.fromhex("05000001c00002020439"))
            https_relay(client)
            return False
        client.sendall(bytes.fromhex("05000001c00002020439"))
        require(stream.readline(256) == b"GET /ozero-vpn-smoke HTTP/1.1\r\n", "Missing HTTP marker request")
        for _ in range(32):
            if stream.readline(2048) == b"\r\n":
                break
        else:
            raise RuntimeError("Malformed HTTP headers")
        with lock or threading.Lock():
            destination = policy_destination(destination, resolved)
            require(destination in remaining, "Unexpected or repeated policy destination")
            if ordered:
                require(destination == next(iter(remaining)), "Policy group order was not respected")
            body = remaining.pop(destination)
            finished = not remaining
            print(f"OZERO_POLICY_PEER_MARKER={body.decode('ascii')}", file=sys.stderr, flush=True)
            if finished:
                # Wake a concurrent accept before acknowledging the last marker.
                listener.shutdown(socket.SHUT_RDWR)
                listener.close()  # Subsequent requests must fail while the TUN remains in place.
        client.sendall(b"HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: %d\r\n\r\n%s" % (len(body), body))
        return finished


def peer(groups=False, expected=None, https_relay=None):
    require(os.geteuid() != 0, "The SOCKS peer must run as the unprivileged user")
    remaining = (expected if expected is not None else (GROUP_EXPECTED if groups else EXPECTED)).copy()
    with socket.socket() as listener:
        listener.bind((lab.ENDPOINT, 1081))
        listener.listen()
        listener.settimeout(1)
        print("ready", flush=True)
        done = threading.Event()
        lock = threading.Lock()
        resolved = set()
        slots = threading.BoundedSemaphore(16)
        failures = []

        def handle(client):
            try:
                with client:
                    if serve_marker(
                        listener, client, remaining, ordered=groups, lock=lock, resolved=resolved, https_relay=https_relay,
                    ):
                        done.set()
            except Exception as failure:
                with lock:
                    # Do not log untrusted protocol data or destination names.
                    detail = str(failure) if isinstance(failure, RuntimeError) else "protocol error"
                    failures.append(type(failure).__name__ + ": " + detail)
                done.set()
            finally:
                slots.release()

        deadline = time.monotonic() + 160
        while not done.is_set():
            require(time.monotonic() < deadline, "Policy peer marker deadline exceeded")
            try:
                client, _ = listener.accept()
            except socket.timeout:
                continue
            except OSError:
                # The marker worker shuts down and closes under this lock.
                with lock:
                    closed = listener.fileno() == -1
                if not closed:
                    raise
                require(done.wait(10), "Final policy marker was not delivered")
                break
            if not slots.acquire(blocking=False):
                client.close()
                raise RuntimeError("Too many concurrent policy peer connections")
            threading.Thread(target=handle, args=(client,), daemon=True).start()
        require(not failures, "Policy peer failed: " + "; ".join(failures))
        require(not remaining, "Policy peer stopped before all markers")


def group_peer():
    peer(groups=True)


def gf_primary_peer():
    peer(expected={"203.0.113.7": b"policy-primary", GF_DEST: b"policy-primary-process"})


def read_gf_marker_request(stream):
    request = stream.readline(256)
    for _ in range(32):
        if stream.readline(2048) == b"\r\n":
            break
    else:
        raise RuntimeError("Malformed gfVPN marker headers")
    return request


def respond_gf_marker(connection, request, mixed_count, auto_probe, auto_data):
    if request in (b"HEAD /ozero-auto-probe HTTP/1.1\r\n", b"GET /ozero-auto-probe HTTP/1.1\r\n"):
        connection.sendall(b"HTTP/1.1 204 No Content\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")
        if not auto_probe:
            print("auto-probe", flush=True)
        auto_probe = True
        return mixed_count, auto_probe, auto_data
    if request == b"GET /ozero-auto-data HTTP/1.1\r\n":
        marker = b"policy-auto"
        auto_data = True
        print("auto-data", flush=True)
    else:
        require(request == b"GET /ozero-vpn-smoke HTTP/1.1\r\n", "Missing gfVPN marker request")
        marker = GF_MARKER
        mixed_count += 1
        print("marker", flush=True)
    connection.sendall(
        b"HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: %d\r\n\r\n%s"
        % (len(marker), marker)
    )
    return mixed_count, auto_probe, auto_data


def gf_marker_peer(single=False):
    require(os.geteuid() != 0, "The gfVPN marker peer must be unprivileged")
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        listener.bind((GF_DEST, 18080))
        listener.listen()
        listener.settimeout(120)
        print("ready", flush=True)
        mixed_count = 0
        auto_probe = False
        auto_data = False
        while mixed_count < 2 or (not single and not (auto_probe and auto_data)):
            connection, source = listener.accept()
            # A physical bypass from the client namespace is never accepted as proxy evidence.
            require(source[0] in (GF_DEST, GF_PEER, lab.ENDPOINT, "127.0.0.1"), "gfVPN marker arrived from the client")
            with connection, connection.makefile("rb") as stream:
                connection.settimeout(8)
                request = read_gf_marker_request(stream)
                mixed_count, auto_probe, auto_data = respond_gf_marker(
                    connection, request, mixed_count, auto_probe, auto_data)


def gf_single_marker_peer():
    gf_marker_peer(single=True)


def create_gf_fixture_identity(user):
    # This file is created only in the root-owned private lab, never in the Debian package.
    # Both the app and the corresponding local peer receive this session's identity.
    fixture_uuid = str(uuid.uuid4())
    path = LAB / "gfvpn-fixture-id"
    descriptor = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW, 0o600)
    with os.fdopen(descriptor, "w", encoding="ascii") as identity:
        os.fchown(identity.fileno(), user.pw_uid, user.pw_gid)
        identity.write(fixture_uuid)
    return fixture_uuid


def start_gf_xray_peer(stack, namespace, user, *, fixture_uuid, allow_https=False, vmess_tls=None, trojan_tls=None):
    directory = LAB / "gfvpn"
    directory.mkdir(mode=0o700)
    binary = directory / "xray"
    matching = []
    for jar in Path("/opt/ozero/lib/app").glob("*.jar"):
        with zipfile.ZipFile(jar) as archive:
            if XRAY_RESOURCE in archive.namelist():
                matching.append(jar)
    require(len(matching) == 1, "Installed gfVPN Xray binary is missing or ambiguous")
    with zipfile.ZipFile(matching[0]) as archive, archive.open(XRAY_RESOURCE) as source, binary.open("wb") as target:
        shutil.copyfileobj(source, target)
    binary.chmod(0o700)
    config = directory / "peer.json"
    config.write_text(json.dumps({
        "log": {"loglevel": "none"},
        "inbounds": [{"listen": GF_PEER, "port": GF_PORT, "protocol": "vless",
                      "settings": {"clients": [{"id": fixture_uuid}], "decryption": "none"}},
                     *([{"listen": GF_PEER, "port": 1084, "protocol": "vmess",
                         "settings": {"clients": [{"id": fixture_uuid, "alterId": 0}]},
                         "streamSettings": {"network": "ws", "security": "tls",
                             "wsSettings": {"path": "/vmess-fixture", "host": "ws.fixture.test"},
                             "tlsSettings": {"rejectUnknownSni": True, "certificates": [{
                                 "certificateFile": str(vmess_tls / "leaf.pem"),
                                 "keyFile": str(vmess_tls / "leaf-key.pem")}]}}}] if vmess_tls else []),
                     *([{"listen": GF_PEER, "port": 1085, "protocol": "trojan",
                         "settings": {"clients": [{"password": "fixture-password"}]},
                         "streamSettings": {"network": "tcp", "security": "tls",
                             "tlsSettings": {"rejectUnknownSni": True, "certificates": [{
                                 "certificateFile": str(trojan_tls / "leaf.pem"),
                                 "keyFile": str(trojan_tls / "leaf-key.pem")}]}}}] if trojan_tls else [])],
        "outbounds": [{"protocol": "freedom", **({"sendThrough": GF_DEST} if allow_https else {}),
                       "settings": {"finalRules": [
            {"action": "allow", "network": "tcp", "ip": [GF_DEST + "/32"], "port": 18080},
            *([{"action": "allow", "network": "tcp", "ip": [GF_DEST + "/32"], "port": 443}]
              if allow_https else []),
            {"action": "block"},
        ]}}],
    }), encoding="utf-8")
    config.chmod(0o600)
    for path in (directory, binary, config):
        os.chown(path, user.pw_uid, user.pw_gid)
    process = subprocess.Popen(
        [*lab.netns(namespace), "/usr/sbin/runuser", "-u", user.pw_name, "--",
         str(binary), "run", "-c", str(config)],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    stack.callback(lab.stop_process, process)
    deadline = time.monotonic() + 8
    while time.monotonic() < deadline:
        require(process.poll() is None, "The packaged gfVPN peer exited before readiness")
        ready = subprocess.run(
            [*lab.netns(namespace), *RUN, "-c",
             f'import socket; socket.create_connection(("{GF_PEER}", {GF_PORT}), .5).close()'],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=2,
        )
        if ready.returncode == 0:
            return process
        time.sleep(.1)
    raise RuntimeError("The packaged gfVPN peer did not become ready")


def start_gf_hysteria_peer(stack, namespace, user, tls):
    """Run the installed Hysteria binary as a fixture server with no external route."""
    directory = LAB / "gfvpn-hysteria"
    directory.mkdir(mode=0o700)
    binary = directory / "hysteria"
    resource = "native/gfvpn/linux-x86_64/hysteria"
    matching = []
    for jar in Path("/opt/ozero/lib/app").glob("*.jar"):
        with zipfile.ZipFile(jar) as archive:
            if resource in archive.namelist():
                matching.append(jar)
    require(len(matching) == 1, "Installed gfVPN Hysteria binary is missing or ambiguous")
    with zipfile.ZipFile(matching[0]) as archive, archive.open(resource) as source, binary.open("wb") as target:
        shutil.copyfileobj(source, target)
    binary.chmod(0o700)
    config = directory / "peer.json"
    config.write_text(json.dumps({
        "listen": GF_PEER + ":1086",
        "tls": {"cert": str(tls / "leaf.pem"), "key": str(tls / "leaf-key.pem")},
        "auth": {"type": "password", "password": "fixture-password"},
    }), encoding="utf-8")
    config.chmod(0o600)
    for path in (directory, binary, config):
        os.chown(path, user.pw_uid, user.pw_gid)
    process = subprocess.Popen(
        [*lab.netns(namespace), "/usr/sbin/runuser", "-u", user.pw_name, "--", "/usr/bin/env",
         "HYSTERIA_DISABLE_UPDATE_CHECK=1", str(binary), "server", "-c", str(config), "--disable-update-check"],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    stack.callback(lab.stop_process, process)
    deadline = time.monotonic() + 8
    while time.monotonic() < deadline:
        require(process.poll() is None, "The packaged Hysteria fixture exited before readiness")
        sockets = lab.command(*lab.netns(namespace), "/usr/bin/ss", "-H", "-l", "-u", "-n")
        if any(GF_PEER + ":1086" in line.split() for line in sockets.splitlines()):
            return process
        time.sleep(.1)
    raise RuntimeError("The packaged Hysteria fixture did not bind its UDP socket")


def direct_dns_answer(data):
    require(len(data) >= 17 and data[4:6] == b"\x00\x01", "Invalid direct DNS question")
    question = b"\x06direct\x05ozero\x04test\x00\x00\x01\x00\x01"
    require(data[12:12 + len(question)] == question, "Unexpected direct DNS query")
    return (data[:2] + bytes.fromhex("81800001000100000000") + question
            + bytes.fromhex("c00c00010001000000000004") + socket.inet_aton(DIRECT_IP))


def direct_http(http):
    with http.accept()[0] as client, client.makefile("rb") as stream:
        client.settimeout(8)
        require(client.getpeername()[0] == "192.0.2.1", "Unexpected direct HTTP source")
        require(stream.readline(256) == b"GET /ozero-vpn-smoke HTTP/1.1\r\n",
                "Missing direct HTTP marker")
        headers = []
        for _ in range(32):
            line = stream.readline(2048)
            if line == b"\r\n":
                break
            headers.append(line)
        else:
            raise RuntimeError("Malformed direct HTTP headers")
        require(b"Host: direct.ozero.test\r\n" in headers, "Unexpected direct HTTP host")
        body = b"policy-direct"
        client.sendall(b"HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: %d\r\n\r\n%s"
                       % (len(body), body))
        print("http", flush=True)


def direct(uid):
    # Both sockets are bound before dropping privileges. Only the private peer is reachable.
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as dns, socket.socket() as http:
        dns.bind((DIRECT_DNS, 53))
        http.bind((DIRECT_IP, 18080))
        http.listen()
        os.setgroups([])
        os.setgid(pwd.getpwuid(uid).pw_gid)
        os.setuid(uid)
        print("ready", flush=True)
        while True:
            readable, _, _ = select.select([dns, http], [], [])
            for listener in readable:
                if listener is dns:
                    data, source = dns.recvfrom(4096)
                    require(source[0] == "192.0.2.1", "Unexpected direct DNS source")
                    dns.sendto(direct_dns_answer(data), source)
                    print("dns", flush=True)
                else:
                    direct_http(http)


def stub(uid):
    # Bind the privileged port before giving up privileges. No packets are read as root.
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as listener:
        listener.bind(("127.0.0.53", 53))
        os.setgroups([])
        os.setgid(pwd.getpwuid(uid).pw_gid)
        os.setuid(uid)
        print("ready", flush=True)
        while True:
            data, source = listener.recvfrom(4096)
            state = LAB / "simulated-dns-state.json"
            if not state.exists() or json.loads(state.read_text()) != [TUN, DNS]:
                continue
            if not data[12:].startswith(b"\x05ozero\x04test\0"):
                continue
            # This socket can only reach the configured resolver through policy TUN.
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as upstream:
                upstream.settimeout(4)
                upstream.connect((DNS, 53))
                upstream.send(data)
                answer = upstream.recv(4096)
                require(answer[:2] == data[:2], "DNS transaction ID mismatch")
                listener.sendto(answer, source)
                print("forwarded", flush=True)


def install_private_resolver(*, static=False):
    calls, _, _, _, _, state, shim = lab.deb.write_resolvectl_shim(LAB)
    lab.prepare_resolver(Path("/run"), Path("/etc"))
    target = Path("/etc/resolv.conf").resolve()
    require(target in (Path("/run/systemd/resolve/stub-resolv.conf"),
                       Path("/run/systemd/resolve/resolv.conf")), "Unexpected resolver target")
    lab.command("/usr/bin/mount", "--bind", str(shim), "/usr/bin/resolvectl")
    private = LAB / "resolv.conf"
    private.write_text(("nameserver 192.0.2.2\n" if static else "nameserver 127.0.0.53\n")
                       + "options timeout:4 attempts:1\n")
    lab.command("/usr/bin/mount", "--bind", str(private), str(target))
    return calls, state


def start_service(stack, namespace, user, action, uid):
    prefix = [*lab.netns(namespace)]
    if action in ("peer", "group_peer", "gf_primary_peer", "gf_marker_peer", "gf_single_marker_peer"):
        prefix += ["/usr/sbin/runuser", "-u", user, "--"]
    process = subprocess.Popen(
        [*prefix, *RUN, "-c", 'import runpy,sys; runpy.run_path(sys.argv[1])[sys.argv[2]](*map(int,sys.argv[3:]))',
         str(Path(__file__).resolve()), action, *([str(uid)] if action in ("stub", "direct") else [])],
        stdout=subprocess.PIPE, text=True,
    )
    stack.callback(process.stdout.close)
    stack.callback(lab.stop_process, process)
    require(select.select([process.stdout], [], [], 10)[0] and process.stdout.readline() == "ready\n",
            "The isolated " + action + " did not start")
    return process


def verify_cleanup(client, calls, state, cycles=1, *, guarded=False, static=False):
    journal = lab.deb.read_dns_calls(calls)
    expected = [["dns", TUN, DNS], ["domain", TUN, "~."], ["default-route", TUN, "yes"]]
    if guarded:
        # Handoff reads the exact installed settings before removing its packet gate.
        # Keep the entire ordered transaction, including readbacks, rather than
        # suppressing resolver calls or admitting an additional mutation.
        expected.extend([["dns", TUN], ["domain", TUN], ["default-route", TUN]])
    expected.append(["revert", TUN])
    operations = [op for op in journal if len(op) >= 2 and op[1] == TUN]
    require(operations == ([] if static else expected * cycles) and not state.exists() and not state.with_suffix(".metadata").exists(),
            "Policy DNS settings were not installed and reverted")
    lab.deb.assert_interface_absent(client, TUN)
    lab.deb.assert_network_state(client, clean=True)
    require(not list(lab.deb.STATE_DIRECTORY.glob("*.json")), "A helper lease survived policy disconnect")


def configure_direct_peer(client, server):
    # The only gateway is the isolated peer, which has no external interface or default route.
    lab.deb.run_ip(client, "route", "add", "default", "via", lab.ENDPOINT, "dev", "lab0")
    for address in (DIRECT_DNS, DIRECT_IP):
        lab.deb.run_ip(server, "address", "add", address + "/32", "dev", "lab1")
        lab.deb.run_ip(client, "route", "add", address + "/32", "via", lab.ENDPOINT, "dev", "lab0")


def wait_ipv6_ready(client):
    deadline = time.monotonic() + 10
    while lab.deb.run_ip(client, "-6", "addr", "show", "tentative"):
        require(time.monotonic() < deadline, "IPv6 address did not settle")
        time.sleep(0.1)


def isolated_native_workspace_environment(user, scenario="policy-ordinary"):
    # The enclosing lab has a private /run mount and no external network. Do not remount host /tmp.
    java_temp = LAB / "java-noexec"
    cache_home = LAB / "native-cache"
    java_temp.mkdir()
    cache_home.mkdir(mode=0o700)
    os.chown(cache_home, user.pw_uid, user.pw_gid)
    lab.command("/usr/bin/mount", "-n", "-t", "tmpfs", "-o",
                f"mode=0700,uid={user.pw_uid},gid={user.pw_gid},nosuid,nodev,noexec,size=512M",
                "tmpfs", str(java_temp))
    require(os.statvfs(java_temp).f_flag & os.ST_NOEXEC, "Java temporary mount is not noexec")
    require(not os.statvfs(cache_home).f_flag & os.ST_NOEXEC, "Native cache mount is not executable")
    test_binary = java_temp / "exec-refused"
    shutil.copyfile("/bin/true", test_binary)
    test_binary.chmod(0o755)
    try:
        subprocess.run([str(test_binary)], check=True)
    except PermissionError:
        pass
    else:
        raise RuntimeError("Temporary mount unexpectedly allowed a native executable")
    finally:
        test_binary.unlink()
    print("OZERO_INSTALLED_JAVA_NOEXEC_CONFIRMED", flush=True)
    java_options = "-Djava.io.tmpdir=" + str(java_temp)
    coverage = coverage_java_environment(user, scenario, java_options) if scenario is not None else [
        "JAVA_TOOL_OPTIONS=" + java_options
    ]
    return [*coverage,
            "XDG_CACHE_HOME=" + str(cache_home)]


def verify_native_workspaces_retired():
    runtime = LAB / "native-cache/ozero/runtime"
    require(runtime.is_dir() and not list(runtime.iterdir()), "A native executable workspace survived cleanup")
    print("OZERO_INSTALLED_NATIVE_NOEXEC_TRAFFIC_AND_CLEANUP_OK", flush=True)


def require_policy_markers(lines, groups, gfvpn):
    require("OZERO_INSTALLED_LINUX_POLICY_TUN_OK" in lines, "Missing application marker")
    if groups:
        for marker in ("OZERO_INSTALLED_LINUX_POLICY_GROUPS_OK",
                       "OZERO_POLICY_PROCESS_NAME_PATH_BLOCK_OK", "OZERO_POLICY_PROCESS_NAME_PATH_AUTO_OK",
                       "OZERO_POLICY_TUN_BIDIRECTIONAL_BYTES_OK"):
            require(marker in lines, "Missing policy group/process marker: " + marker)
        require(lines.count("OZERO_POLICY_TUN_BIDIRECTIONAL_BYTES_OK") == 2,
                "Both rule-order cycles must carry traffic in both TUN directions")
        require(lines.count("OZERO_POLICY_UNMARKED_DIRECT_DNS_OK") == 2,
                "Both rule-order cycles must check unmarked DNS to the direct resolver")
    elif gfvpn:
        for marker in ("OZERO_GFVPN_SECONDARY_TRAFFIC_OK", "OZERO_GFVPN_SECONDARY_CLEANUP_OK",
                       "OZERO_SINGBOX_AUTOMATIC_EGRESS_OK", "OZERO_POLICY_PROCESS_ENGINE_PRECEDENCE_OK"):
            require(marker in lines, "Missing gfVPN policy marker: " + marker)
    else:
        for marker in (
            "OZERO_INSTALLED_URNETWORK_TUN_FAILED_PREPARATION_CLEANUP_OK",
            "OZERO_INSTALLED_URNETWORK_TUN_PREPARATION_RECONNECT_OK",
            "OZERO_INSTALLED_JVM_GUARDED_POLICY_TRAFFIC_CLEANUP_OK",
            "OZERO_POLICY_DNS_UDP_AND_SYSTEM_OK", "OZERO_POLICY_UPSTREAM_LOSS_CONFIRMED",
        ):
            require(marker in lines, "Missing policy assertion marker: " + marker)


def verify_policy_peers(groups, gfvpn, direct_peer, gf_marker, gf_xray, resolver):
    if groups:
        require(direct_peer.poll() is None, "Direct peer failed")
        lab.stop_process(direct_peer)
        require(direct_peer.stdout.read().splitlines() == ["dns", "http"] * 2,
                "Direct DNS and HTTP did not use the controlled peer exactly once per cycle")
    elif gfvpn:
        require(gf_marker.wait(timeout=5) == 0, "The controlled VLESS peer did not finish")
        markers = gf_marker.stdout.read().splitlines()
        require(markers[:2] == ["marker", "marker"] and markers.count("marker") == 2
                and "auto-probe" in markers and "auto-data" in markers,
                "The peer did not observe readiness, policy traffic, and native Auto probe and data")
        require(gf_xray.poll() is None, "The isolated Xray peer exited unexpectedly")
    else:
        require(resolver.poll() is None and select.select([resolver.stdout], [], [], 5)[0]
                and resolver.stdout.readline() == "forwarded\n", "System DNS did not use the test stub")


def verify_policy_guards(client, helper, static, groups, gfvpn):
    if static:
        table = subprocess.run([*lab.netns(client), "/usr/sbin/nft", "list", "table", "inet",
                                helper.NFT_DNS_TABLE], capture_output=True, text=True, timeout=10)
        require(table.returncode == 1 and not table.stdout.strip() and "No such file or directory" in table.stderr,
                "The nft DNS guard survived cleanup")
    if not groups and not gfvpn:
        guard = subprocess.run([*lab.netns(client), "/usr/sbin/nft", "-j", "list", "table", "inet",
                                "ozero_startup_guard"], capture_output=True, text=True, timeout=10)
        require(guard.returncode == 1 and not guard.stdout.strip() and "No such file or directory" in guard.stderr,
                "The JVM startup packet guard survived completed controller Stop")


def start_policy_peers(stack, uid, client, server, user, groups, gfvpn, prepare_https, fixture_uuid):
    require(prepare_https is None or not (groups or gfvpn), "HTTPS fixture requires the ordinary policy scenario")
    https_fixture = prepare_https(uid, client, server, stack) if prepare_https is not None else None
    peer_action = "gf_primary_peer" if gfvpn else "group_peer" if groups else "peer"
    upstream = https_fixture.start_peer() if https_fixture is not None else \
        start_service(stack, server, user.pw_name, peer_action, uid)
    direct_peer = start_service(stack, server, user.pw_name, "direct", uid) if groups else None
    gf_marker = start_service(stack, server, user.pw_name, "gf_marker_peer", uid) if gfvpn else None
    gf_xray = start_gf_xray_peer(stack, server, user, fixture_uuid=fixture_uuid) if gfvpn else None
    resolver = start_service(stack, client, user.pw_name, "stub", uid)
    wait_ipv6_ready(client)
    return https_fixture, upstream, direct_peer, gf_marker, gf_xray, resolver


def run_policy_application(client, user, runtime_environment, static, groups, gfvpn, https_fixture, launcher):
    command = [*lab.netns(client), "/usr/sbin/runuser", "-u", user.pw_name, "--", "/usr/bin/env",
               "HOME=" + user.pw_dir, *runtime_environment, "OZERO_INSTALLED_POLICY_LAB=1",
               "OZERO_INSTALLED_POLICY_DIRECT_NFT=" + ("1" if static else "0"),
               "OZERO_INSTALLED_POLICY_GROUPS=" + ("1" if groups else "0"),
               "OZERO_INSTALLED_POLICY_GFVPN_SECONDARY=" + ("1" if gfvpn else "0")]
    if https_fixture is not None:
        command.append("OZERO_INSTALLED_SINGBOX_HTTPS_LAB=1")
    command.extend(["/usr/bin/xvfb-run", "-a", launcher, "--linux-installed-vpn-smoke"])
    if https_fixture is None:
        result = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                text=True, timeout=280 if groups else 220)
    else:
        result = https_fixture.run_app(command)
    return result


def exercise(uid, launcher, groups=False, gfvpn=False, prepare_https=None, coverage_scenario=None, static=False):
    user = pwd.getpwuid(uid)
    client, server = lab.create_pair()
    LAB.mkdir()
    fixture_uuid = create_gf_fixture_identity(user) if gfvpn else None
    namespace = lab.command(*lab.netns(client), "/usr/bin/readlink", "/proc/self/ns/net")
    (LAB / "client-netns").write_text(namespace)
    scenario = "policy-direct-nft" if static else (coverage_scenario or ("policy-groups" if groups else "policy-gfvpn" if gfvpn else "policy-ordinary"))
    runtime_environment = isolated_native_workspace_environment(user, scenario)
    calls, state = install_private_resolver(static=static)
    helper = SimpleNamespace(**runpy.run_path(lab.deb.HELPER))
    require(helper.warp_dns_backend() == ("nftables" if static else "resolved"),
            "Unexpected isolated DNS backend")
    if groups or gfvpn:
        configure_direct_peer(client, server)
    if gfvpn:
        lab.deb.run_ip(server, "address", "add", GF_DEST + "/32", "dev", "lab1")
        lab.deb.run_ip(server, "address", "add", GF_PEER + "/32", "dev", "lab1")
    with ExitStack() as stack:
        https_fixture, upstream, direct_peer, gf_marker, gf_xray, resolver = start_policy_peers(
            stack, uid, client, server, user, groups, gfvpn, prepare_https, fixture_uuid)
        result = run_policy_application(client, user, runtime_environment, static, groups, gfvpn,
                                        https_fixture, launcher)
        print(result.stdout, flush=True)
        result.check_returncode()
        require_policy_markers(result.stdout.splitlines(), groups, gfvpn)
        require(upstream.wait(timeout=5) == 0, "The policy peer did not serve all markers")
        verify_policy_peers(groups, gfvpn, direct_peer, gf_marker, gf_xray, resolver)
        verify_cleanup(client, calls, state, cycles=2 if groups else 1, guarded=not groups and not gfvpn, static=static)
        verify_policy_guards(client, helper, static, groups, gfvpn)
        if gfvpn:
            verify_native_workspaces_retired()
        if https_fixture is not None:
            https_fixture.finish(upstream)
    print("OZERO_INSTALLED_DIRECT_UDP_NFT_OK" if static else "OZERO_INSTALLED_LINUX_POLICY_LAB_OK", flush=True)


def isolated(uid, launcher, descriptors, groups=False, gfvpn=False, scenario=None, static=False):
    require(os.getpid() == 1 and len(descriptors) == len(lab.NS_TYPES), "Missing private PID namespace")
    for kind, fd in zip(lab.NS_TYPES, descriptors):
        require(os.fstat(fd).st_ino != os.stat("/proc/self/ns/" + kind).st_ino, "Missing private " + kind)
        os.close(fd)
    lab.reset_child_signals()
    require(socket.if_nameindex() == [(1, "lo")], "Unexpected external network interface")
    for line in Path("/proc/self/mountinfo").read_text().splitlines():
        tags = line.split(" - ", 1)[0].split()[6:]
        require(not any(tag.startswith("shared:") for tag in tags), "Mount propagation is not private")
    # Keep namespace handles, helper state and resolver fixtures off the host.
    lab.command("/usr/bin/mount", "-n", "-t", "tmpfs", "-o", "mode=0755,nosuid,nodev", "tmpfs", "/run")
    installed_coverage.mount_offline_instrumentation(uid)
    if scenario is None:
        exercise(uid, launcher, groups, gfvpn, static=static)
    else:
        scenario(uid, launcher)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--owner-uid", type=int, required=True)
    parser.add_argument("--launcher", required=True)
    args = parser.parse_args()
    require(os.geteuid() == 0 and args.owner_uid > 0, "Requires root with an unprivileged caller")
    require(Path(args.launcher).is_absolute() and Path(args.launcher).name == "Ozero", "Expected installed Ozero")
    with ExitStack() as stack:
        descriptors = []
        for kind in lab.NS_TYPES:
            fd = os.open("/proc/self/ns/" + kind, os.O_RDONLY)
            stack.callback(os.close, fd)
            descriptors.append(fd)
        for mode in (0, 1, 2, 3):
            subprocess.run(
                ["/usr/bin/unshare", "--mount", "--net", "--pid", "--fork", "--kill-child", "--mount-proc",
                 "--propagation", "private", "--", *RUN, "-c",
                 'import runpy,sys; runpy.run_path(sys.argv[1])["isolated"]('
                 'int(sys.argv[2]),sys.argv[3],list(map(int,sys.argv[5:])),sys.argv[4] in ("1","3"),sys.argv[4]=="2",static=sys.argv[4]=="3")',
                 str(Path(__file__).resolve()), str(args.owner_uid), args.launcher, str(mode), *map(str, descriptors)],
                check=True, pass_fds=descriptors, timeout=350,
                env={"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "LC_ALL": "C.UTF-8", "HOME": "/",
                     **coverage_child_environment()},
            )


if __name__ == "__main__":
    main()
