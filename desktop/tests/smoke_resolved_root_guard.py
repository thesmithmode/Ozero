"""Feasibility: actual systemd-resolved with competing Global/uplink ~. in a private kernel lab.

This is NOT a production fallback. It exercises strict resolver-UID egress
admission, actual DNS replies and the decoy before/during/after. No host
resolver, policy, credentials or packet route is modified.
"""
import contextlib
import json
import os
from pathlib import Path
import pwd
import runpy
import secrets
import select
import socket
import struct
import subprocess
import sys
import tempfile
import time
from types import SimpleNamespace
import uuid

SCRIPT = str(Path(__file__).resolve())
PYTHON = ("/usr/bin/python3", "-I", "-B")
PHYSICAL = "192.0.2.2"
PHYSICAL_LINK = "192.0.2.3"
PROTECTED = "198.51.100.2"
PROTECTED_V6 = "2001:db8:20::2"
TUN = "ozero-qa"
UPLINK = "ozero-physical"
TABLE = "ozero_resolver_lab"
SAFE_ENV = {"LANG": "C", "LC_ALL": "C", "PATH": "/usr/sbin:/usr/bin"}
ANSWER = "203.0.113.17"
DECOY = "203.0.113.99"


def require(ok, label):
    if not ok:
        raise RuntimeError(label)


def run(*args, **kwargs):
    return subprocess.run(args, check=True, timeout=12, env=SAFE_ENV, **kwargs)


def text(*args):
    return run(*args, capture_output=True, text=True).stdout


def retire(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=4)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=4)


def stage(label):
    print("OZERO_RESOLVED_ROOT_GUARD_" + label, flush=True)


def exact_ns(path):
    return os.readlink(path)


def query(name):
    labels = name.split(".")
    return (struct.pack("!6H", secrets.randbelow(65535) + 1, 0x0100, 1, 0, 0, 0)
            + b"".join(bytes([len(part)]) + part.encode("ascii") for part in labels)
            + b"\0\0\1\0\1")


def dns_response(data, answer, truncate=False):
    require(len(data) >= 17 and data[4:6] == b"\0\1", "DNS peer received invalid request")
    end = data.index(0, 12) + 5
    qname = data[12:end - 4]
    labels = []
    while qname and qname[0]:
        size = qname[0]
        require(0 < size <= 63 and len(qname) >= size + 1, "Invalid DNS label")
        labels.append(qname[1:size + 1])
        qname = qname[size + 1:]
    require(labels[-2:] == [b"ozero", b"test"], "DNS peer refuses unrelated name")
    require(data[end - 4:end] == b"\0\1\0\1", "Unexpected DNS peer query type")
    header = data[:2] + struct.pack("!5H", 0x8380 if truncate else 0x8180, 1, 0 if truncate else 1, 0, 0)
    body = header + data[12:end]
    if not truncate:
        body += b"\xc0\x0c\0\1\0\1\0\0\0\x01\0\x04" + socket.inet_aton(answer)
    return body, b".".join(labels).decode("ascii")


def read_exact(sock, size):
    result = b""
    while len(result) < size:
        part = sock.recv(size - len(result))
        if not part:
            raise EOFError("DNS TCP peer closed")
        result += part
    return result


def peer_listeners(stack, addresses, answer):
    listeners = {}
    for address in addresses.split(","):
        family = socket.AF_INET6 if ":" in address else socket.AF_INET
        for kind, port in ((socket.SOCK_DGRAM, 53), (socket.SOCK_STREAM, 53), (socket.SOCK_STREAM, 853)):
            # Physical decoy 853 records any DoT connection; it does not need a certificate.
            if port == 853 and answer != DECOY:
                continue
            listener = stack.enter_context(socket.socket(family, kind))
            listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            listener.bind((address, port))
            if kind == socket.SOCK_STREAM:
                listener.listen(8)
            listeners[listener] = (address, kind, port)
    return listeners


def handle_peer(listener, address, kind, port, answer):
    if kind == socket.SOCK_DGRAM:
        packet, sender = listener.recvfrom(4096)
        # Wait briefly so both equally preferred root scopes can be reached.
        truncate = answer == ANSWER and packet[13:17] == b"tcp-"
        reply, name = dns_response(packet, answer, truncate)
        print("UDP", address, name, flush=True)
        time.sleep(.12)
        listener.sendto(reply, sender)
        return
    with listener.accept()[0] as client:
        client.settimeout(3)
        if port == 853:
            print("DOT", address, flush=True)
            return
        try:
            size = struct.unpack("!H", read_exact(client, 2))[0]
            require(size <= 4096, "DNS TCP packet exceeds test limit")
            reply, name = dns_response(read_exact(client, size), answer, False)
            print("TCP", address, name, flush=True)
            time.sleep(.12)
            client.sendall(struct.pack("!H", len(reply)) + reply)
        except (EOFError, socket.timeout, BrokenPipeError, ConnectionResetError):
            return


def serve_peer(addresses, answer):
    with contextlib.ExitStack() as stack:
        listeners = peer_listeners(stack, addresses, answer)
        print("READY", flush=True)
        while True:
            ready, _, _ = select.select(listeners, [], [], 15)
            for listener in ready:
                address, kind, port = listeners[listener]
                handle_peer(listener, address, kind, port, answer)


def ip(*args):
    run("/usr/sbin/ip", *args)


def setup_link(namespace, local, peer, address, remote, ipv6=None, remote_v6=None):
    ip("netns", "add", namespace)
    ip("link", "add", local, "type", "veth", "peer", "name", peer)
    ip("link", "set", peer, "netns", namespace)
    ip("address", "add", address, "dev", local)
    ip("link", "set", local, "up")
    ip("-n", namespace, "link", "set", "lo", "up")
    ip("-n", namespace, "address", "add", remote, "dev", peer)
    ip("-n", namespace, "link", "set", peer, "up")
    if ipv6:
        ip("-6", "address", "add", ipv6, "dev", local, "nodad")
        ip("-n", namespace, "-6", "address", "add", remote_v6, "dev", peer, "nodad")


def wait_for(test, label, seconds=10):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        if test():
            return
        time.sleep(.1)
    raise RuntimeError(label)


def start_peer(stack, namespace, addresses, answer, log):
    output = stack.enter_context(log.open("x+", encoding="ascii"))
    proc = subprocess.Popen(["/usr/sbin/ip", "netns", "exec", namespace, *PYTHON, SCRIPT,
                             "--peer", addresses, answer],
                            stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.DEVNULL)
    stack.callback(retire, proc)
    wait_for(lambda: proc.poll() is None and "READY\n" in log.read_text(), "PEER_START_TIMEOUT")
    return proc


def stub_query(name):
    packet = query(name)
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as client:
        client.settimeout(7)
        client.sendto(packet, ("127.0.0.53", 53))
        reply = client.recv(4096)
    require(reply[:2] == packet[:2] and reply[3] & 0x0f == 0 and len(reply) > 20, "STUB_DNS_FAILURE")
    return reply



def has_ipv4_answer(packet, address):
    """Only established answers count, not arbitrary bytes in an OPT/additional record."""
    def skip_name(offset):
        while offset < len(packet):
            size = packet[offset]
            if size == 0:
                return offset + 1
            if size & 0xc0 == 0xc0:
                return offset + 2
            if size > 63:
                raise ValueError("invalid DNS name")
            offset += 1 + size
        raise ValueError("unfinished DNS name")
    if len(packet) < 12:
        return False
    try:
        _, _, qd, an, _, _ = struct.unpack("!6H", packet[:12])
        offset = 12
        for _ in range(qd):
            offset = skip_name(offset) + 4
        for _ in range(an):
            offset = skip_name(offset)
            kind, klass, _, size = struct.unpack("!HHIH", packet[offset:offset + 10])
            offset += 10
            if offset + size > len(packet):
                return False
            if kind == klass == 1 and size == 4 and packet[offset:offset + size] == socket.inet_aton(address):
                return True
            offset += size
    except (ValueError, IndexError, struct.error):
        return False
    return False


def resolver_guard(uid):
    require(type(uid) is int and 0 < uid < 2**32 - 1, "RESOLVER_UID_INVALID")
    return f"""
table inet {TABLE} {{
    chain output_guard {{
        type filter hook postrouting priority 0; policy accept;
        meta skuid {uid} jump resolver_egress
    }}
    chain resolver_egress {{
        ip daddr 127.0.0.0/8 return
        ip6 daddr ::1 return
        meta oifname "{TUN}" ip daddr {PROTECTED} meta l4proto {{ tcp, udp }} th dport 53 return
        meta oifname "{TUN}" ip6 daddr {PROTECTED_V6} meta l4proto {{ tcp, udp }} th dport 53 return
        tcp dport 853 counter drop comment "foreign-dot"
        counter drop comment "foreign-resolver"
    }}
}}
"""


def guard_drops():
    state = json.loads(text("/usr/sbin/nft", "-j", "list", "table", "inet", TABLE))
    counts = {}
    for item in state["nftables"]:
        if "rule" in item and item["rule"]["chain"] == "resolver_egress":
            rule = item["rule"]
            for expression in rule["expr"]:
                if "counter" in expression:
                    label = rule.get("comment")
                    require(label in {"foreign-dot", "foreign-resolver"} and label not in counts,
                            "GUARD_COUNTER_IDENTITY")
                    counts[label] = expression["counter"]["packets"]
    require(set(counts) == {"foreign-dot", "foreign-resolver"}, "GUARD_COUNTER_IDENTITY")
    return counts


def private_resolver(stack, work, uid, gid):
    # /run is a disposable tmpfs mounted by lab() in its private namespace.
    for target in ("/run/dbus", "/run/systemd/resolve", "/run/systemd/netif"):
        Path(target).mkdir(mode=0o755, parents=True, exist_ok=True)
    os.chown("/run/systemd/resolve", uid, gid)
    for target in ("/etc/systemd/resolved.conf.d", "/run/systemd/resolved.conf.d",
                   "/usr/lib/systemd/resolved.conf.d", "/usr/local/lib/systemd/resolved.conf.d"):
        if Path(target).is_dir():
            empty = work / ("empty-" + str(len(list(work.iterdir()))))
            empty.mkdir(mode=0o755)
            run("/usr/bin/mount", "--bind", str(empty), target)
    config = work / "resolved.conf"
    config.write_text(f"[Resolve]\nDNS={PHYSICAL}\nDomains=~.\nDNSSEC=no\nDNSOverTLS=no\n"
                      "DNSStubListener=yes\nCache=no\nLLMNR=no\nMulticastDNS=no\n")
    require(Path("/etc/systemd/resolved.conf").is_file(), "RESOLVER_CONFIG_MISSING")
    run("/usr/bin/mount", "--bind", str(config), "/etc/systemd/resolved.conf")
    bus_config = work / "dbus.conf"
    bus_config.write_text("""<!DOCTYPE busconfig PUBLIC "-//freedesktop//DTD D-BUS Bus Configuration 1.0//EN"
 "http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">
<busconfig>
<type>system</type><listen>unix:path=/run/dbus/system_bus_socket</listen>
<auth>EXTERNAL</auth>
<policy context="default">
<allow user="*"/><allow own="*"/><allow send_destination="*"/>
<allow receive_sender="*"/>
</policy></busconfig>
""")
    # Private system bus: no external services or activation dirs.
    bus = subprocess.Popen(["/usr/bin/dbus-daemon", "--nofork", "--config-file=" + str(bus_config)],
                           stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    stack.callback(retire, bus)
    wait_for(lambda: bus.poll() is None and Path("/run/dbus/system_bus_socket").is_socket(), "PRIVATE_BUS_FAILED")
    executable = next((p for p in ("/usr/lib/systemd/systemd-resolved", "/lib/systemd/systemd-resolved")
                       if Path(p).is_file()), None)
    require(executable is not None, "REAL_RESOLVER_UNAVAILABLE")
    resolver_log = stack.enter_context((work / "resolved.log").open("xb"))
    daemon = subprocess.Popen([executable], stdin=subprocess.DEVNULL, stdout=resolver_log, stderr=resolver_log,
                              env=SAFE_ENV)
    stack.callback(retire, daemon)
    def ready():
        if daemon.poll() is not None:
            raise RuntimeError("REAL_RESOLVER_EXITED")
        result = subprocess.run(["/usr/bin/resolvectl", "status"], timeout=4, capture_output=True, text=True, env=SAFE_ENV)
        return (result.returncode == 0 and "Global" in result.stdout
                and Path("/run/systemd/resolve/stub-resolv.conf").is_file())
    wait_for(ready, "REAL_RESOLVER_START_TIMEOUT")
    status = Path(f"/proc/{daemon.pid}/status").read_text()
    uid_fields = next(line.split()[1:] for line in status.splitlines() if line.startswith("Uid:"))
    require(set(map(int, uid_fields)) == {uid}, "REAL_RESOLVER_UID_MISMATCH")
    stage("ACTUAL_PRIVATE_RESOLVER_READY")


# The Linux postrouting reject may report EPERM synchronously to sendto.
# A successful sendto is also permissible if the packet is dropped later;
# the independent loopback decoy must never receive the resolver UID payload.
LOCAL_FORWARDER_PROBE_CODE = """import errno, socket, sys
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sender:
    try:
        count = sender.sendto(b'probe', ('127.0.0.1', int(sys.argv[1])))
    except PermissionError as failure:
        if failure.errno != errno.EPERM:
            raise
        print('DROP_EPERM')
    else:
        if count != len(b'probe'):
            raise RuntimeError('LOCAL_FORWARDER_INCOMPLETE_SEND')
        print('SEND_ACCEPTED')
"""


def send_resolver_forwarder_probe(port):
    return text("/usr/sbin/runuser", "-u", "systemd-resolve", "--", *PYTHON, "-c",
                LOCAL_FORWARDER_PROBE_CODE, str(port)).strip()


def verify_local_forwarder_blocked(send_probe=send_resolver_forwarder_probe):
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as decoy:
        decoy.bind(("127.0.0.1", 0))
        decoy.settimeout(1)
        destination = decoy.getsockname()
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as control:
            # An unrelated root-owned socket proves the exact decoy is alive
            # before and after the guarded resolver UID attempt.
            control.sendto(b"before", destination)
            require(decoy.recvfrom(32)[0] == b"before", "LOCAL_FORWARDER_CONTROL_FAILED")
            outcome = send_probe(destination[1])
            require(outcome in ("DROP_EPERM", "SEND_ACCEPTED"), "LOCAL_FORWARDER_INVALID_SEND_OUTCOME")
            try:
                decoy.recvfrom(32)
            except socket.timeout:
                pass
            else:
                raise RuntimeError("PRODUCTION_LOCAL_FORWARDER_ESCAPE")
            control.sendto(b"after", destination)
            require(decoy.recvfrom(32)[0] == b"after", "LOCAL_FORWARDER_CONTROL_FAILED")


def production_dot_check(resolver_uid, guarded_query):
    # Root-owned test-only observer counts the attempted physical DoT
    # before the actual fingerprinted (counterless) production guard.
    observer = "ozero_resolver_observer"
    script = (
        f"table inet {observer} {{\n"
        "  chain watch {\n"
        "    type filter hook postrouting priority -1; policy accept;\n"
        f'    meta skuid {resolver_uid} meta oifname "{UPLINK}" tcp dport 853 counter\n'
        "  }\n}\n"
    )
    run("/usr/sbin/nft", "-f", "-", input=script.encode())
    try:
        def attempts():
            snapshot = json.loads(text("/usr/sbin/nft", "-j", "list", "table", "inet", observer))
            counters = [e["counter"]["packets"] for row in snapshot["nftables"] if "rule" in row
                        for e in row["rule"]["expr"] if "counter" in e]
            require(len(counters) == 1, "PRODUCTION_DOT_OBSERVER_INVALID")
            return counters[0]
        run("/usr/bin/resolvectl", "dns", UPLINK, PHYSICAL_LINK + ":853")
        run("/usr/bin/resolvectl", "dnsovertls", UPLINK, "yes")
        run("/usr/bin/resolvectl", "reset-server-features")
        before = attempts()
        forced = subprocess.Popen(["/usr/bin/resolvectl", "--interface=" + UPLINK, "--type=A", "query",
                                   "prod-dot-" + secrets.token_hex(4) + ".ozero.test"],
                                  stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                  stderr=subprocess.DEVNULL, env=SAFE_ENV)
        try:
            wait_for(lambda: attempts() > before, "PRODUCTION_FOREIGN_DOT_NOT_EXERCISED")
        finally:
            retire(forced)
        # No physical DoT listener hit, and the protected answer still works.
        guarded_query("post-dot")
    finally:
        run("/usr/sbin/nft", "delete", "table", "inet", observer)
        run("/usr/bin/resolvectl", "dns", UPLINK, PHYSICAL_LINK)
        run("/usr/bin/resolvectl", "dnsovertls", UPLINK, "no")
    # Resolver UID may reply to stub clients on loopback:53, but may
    # not use another local forwarding process to bypass its tunnel.
    verify_local_forwarder_blocked()
    stage("PRODUCTION_DOT_AND_LOCAL_FORWARDER_BLOCK_OK")


def physical_log_change(before, after, known_names):
    if not after.startswith(before):
        return "NON_APPEND"
    categories = set()
    for line in after[len(before):].splitlines():
        fields = line.split()
        categories.add(known_names.get(fields[2], "OTHER") if len(fields) == 3 else "OTHER")
    return ",".join(sorted(categories)) or "OTHER"


def production_guard_cycle(helper, servers, resolver_uid, physical_log, protected_log, prefix, suffix):
    # Actual installed helper DNS component, not a simulated backend. The
    # fixture retains only a DNS component journal; it does not claim the
    # veth pair was a complete application VPN route lease.
    owner = str(uuid.uuid4())
    state = {"uuid": owner, "dnsBackend": "resolved", "linkIndex": socket.if_nametoindex(TUN),
             "plan": {"interfaceName": TUN, "dnsServers": servers}}
    helper.write_state(state, create=True)
    try:
        try:
            helper.apply_warp_dns(TUN, servers, "resolved", state["linkIndex"], owner)
        except helper.ResolvedNonExclusiveRoot:
            helper.start_guarded_resolved_dns(state, TUN, servers)
        else:
            raise RuntimeError("PRODUCTION_GUARD_CONFLICT_BRANCH_NOT_EXERCISED")
        require(state["dnsBackend"] == "resolved-guarded", "PRODUCTION_GUARD_BACKEND_MISSING")
        persisted = json.loads(Path(helper.state_path(owner)).read_text())
        require(persisted["dnsResolvedGuard"] == state["dnsResolvedGuard"]
                and persisted["dnsResolvedGuard"]["uid"] == resolver_uid
                and len(persisted["dnsResolvedGuard"]["fingerprint"]) == 64, "PRODUCTION_GUARD_JOURNAL_MISSING")
        helper.require_retained_dns_guard(state)
        before_physical = physical_log.read_text()
        def guarded_query(label):
            name = label + "-" + secrets.token_hex(4) + ".ozero.test"
            reply = stub_query(name)
            require(has_ipv4_answer(reply, ANSWER), "PRODUCTION_GUARDED_DNS_ANSWER_FAILED")
            require(name in protected_log.read_text(), "PRODUCTION_PROTECTED_DNS_NOT_OBSERVED")
            after_physical = physical_log.read_text()
            if after_physical != before_physical:
                known = {"after-" + suffix + ".ozero.test": "PRIOR_QUERY",
                         "baseline-" + suffix + ".ozero.test": "BASELINE_QUERY",
                         "other-uid-" + suffix + ".ozero.test": "OTHER_UID_QUERY",
                         name: "CURRENT_QUERY"}
                stage("PRODUCTION_PHYSICAL_DNS_CHANGE_" + physical_log_change(before_physical, after_physical, known))
            require(after_physical == before_physical, "PRODUCTION_PHYSICAL_DNS_ESCAPE")
            return name
        name = guarded_query(prefix)
        require("UDP " + servers[0] + " " + name in protected_log.read_text(), "PRODUCTION_DNS_FAMILY_NOT_OBSERVED")
        if servers[0] == PROTECTED:
            name = guarded_query("tcp")
            require("TCP " + PROTECTED + " " + name in protected_log.read_text(), "PRODUCTION_DNS_TCP_NOT_OBSERVED")
            production_dot_check(resolver_uid, guarded_query)
        helper.require_retained_dns_guard(state)
        stage("PRODUCTION_UID_GUARD_IPV4_TCP_UDP_OK" if servers[0] == PROTECTED else "PRODUCTION_UID_GUARD_IPV6_OK")
    finally:
        if state.get("dnsBackend") == "resolved-guarded":
            helper.revert_guarded_resolved_dns(state, TUN)
            helper.remove_state(owner)
        else:
            helper.remove_state(owner)
    require(not text("/usr/sbin/nft", "list", "tables").strip(), "PRODUCTION_GUARD_NOT_RETIRED")


def exercise_production_guard(work, user, physical_log, protected_log, suffix):
    helper = SimpleNamespace(**runpy.run_path("/usr/libexec/ozero/ozero-net-helper"))
    # The existing feasibility harness queries the actual private stub directly.
    # Make the installed helper see that same private stub via resolv.conf.
    if not helper.systemd_resolved_manages_dns():
        target = str(Path("/etc/resolv.conf").resolve(strict=True))
        require(target in ("/etc/resolv.conf", "/run/systemd/resolve/stub-resolv.conf",
                           "/run/systemd/resolve/resolv.conf"), "PRODUCTION_RESOLVER_CONFIG_TARGET_UNKNOWN")
        stub = work / "production-resolv.conf"
        stub.write_text("nameserver 127.0.0.53\n")
        run("/usr/bin/mount", "--bind", str(stub), target)
    require(helper.systemd_resolved_manages_dns(), "PRODUCTION_STUB_RESOLVER_NOT_CONFIRMED")
    require(helper.verified_resolved_service_uid() == user.pw_uid, "PRODUCTION_RESOLVER_IDENTITY_NOT_CONFIRMED")
    Path(helper.STATE_DIRECTORY).mkdir(mode=0o700, exist_ok=True)
    production_guard_cycle(helper, [PROTECTED], user.pw_uid, physical_log, protected_log, "prod-v4", suffix)
    production_guard_cycle(helper, [PROTECTED_V6], user.pw_uid, physical_log, protected_log, "prod-v6", suffix)
    after = "production-after-" + suffix + ".ozero.test"
    stub_query(after)
    wait_for(lambda: after in physical_log.read_text(), "PRODUCTION_PHYSICAL_DNS_DID_NOT_RESUME")
    require(not list(Path(helper.STATE_DIRECTORY).glob("*.json")), "PRODUCTION_GUARD_JOURNAL_NOT_RETIRED")
    stage("PRODUCTION_GUARD_JOURNAL_RESTORE_OK")


def lab_guard_checks(physical, protected, physical_log, protected_log, suffix):
    before_drops = guard_drops()
    before_physical = physical_log.read_text()
    def protected_query(prefix):
        name = prefix + "-" + secrets.token_hex(4) + ".ozero.test"
        reply = stub_query(name)
        require(has_ipv4_answer(reply, ANSWER), "WRONG_PROTECTED_DNS_ANSWER")
        require(name in protected_log.read_text(), "PROTECTED_DNS_NOT_OBSERVED")
        require(physical.poll() is None and protected.poll() is None, "DNS_PEER_EXITED")
        return name
    protected_query("udp")
    name = protected_query("tcp")
    require("TCP " + PROTECTED + " " + name in protected_log.read_text(), "PROTECTED_DNS_TCP_NOT_OBSERVED")
    stage("ACTUAL_GUARDED_IPV4_UDP_TCP_OK")
    run("/usr/bin/resolvectl", "dns", TUN, PROTECTED_V6)
    name = protected_query("ipv6")
    require("UDP " + PROTECTED_V6 + " " + name in protected_log.read_text(), "PROTECTED_IPV6_DNS_NOT_OBSERVED")
    # A healthy protected answer can win before a redundant foreign
    # TLS transaction is sent. Exercise the precise physical scope
    # independently, without granting an exception or disabling protection.
    run("/usr/bin/resolvectl", "dns", UPLINK, PHYSICAL_LINK + ":853")
    run("/usr/bin/resolvectl", "dnsovertls", UPLINK, "yes")
    run("/usr/bin/resolvectl", "reset-server-features")
    dot_mode = text("/usr/bin/resolvectl", "dnsovertls", UPLINK).strip()
    require(dot_mode.endswith(": yes"), "FOREIGN_DOT_MODE_NOT_CONFIRMED")
    protected_query("dot-foreign")
    dot_baseline = guard_drops()["foreign-dot"]
    forced = subprocess.Popen(["/usr/bin/resolvectl", "--interface=" + UPLINK,
                               "--type=A", "query", "dot-required-" + suffix + ".ozero.test"],
                              stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                              stderr=subprocess.DEVNULL, env=SAFE_ENV)
    try:
        wait_for(lambda: guard_drops()["foreign-dot"] > dot_baseline,
                 "FOREIGN_DOT_DENIAL_NOT_EXERCISED")
    finally:
        retire(forced)
    protected_query("dot-still-protected")
    time.sleep(.3)
    require(guard_drops()["foreign-resolver"] > before_drops["foreign-resolver"]
            and physical_log.read_text() == before_physical,
            "PHYSICAL_DNS_ESCAPE_OR_GUARD_NOT_EXERCISED")
    stage("ACTUAL_GUARDED_IPV6_AND_FOREIGN_DOT_BLOCK_OK")
    # An unrelated local socket (root in this private lab) remains able
    # to reach the synthetic ordinary peer. The prototype is not a broad
    # mark or network exception, only the verified resolver UID's denial.
    marker = "other-uid-" + suffix + ".ozero.test"
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as direct:
        direct.settimeout(4)
        direct.sendto(query(marker), (PHYSICAL, 53))
        require(has_ipv4_answer(direct.recv(4096), DECOY), "UNRELATED_SOCKET_UNEXPECTEDLY_BLOCKED")
    require(marker in physical_log.read_text(), "UNRELATED_SOCKET_SCOPE_NOT_PROVEN")
    stage("ACTUAL_RESOLVER_UID_SCOPE_OK")


def lab(host_net, host_mnt):
    require(os.getuid() == 0 and os.environ.get("GITHUB_ACTIONS") == "true", "DISPOSABLE_RUNNER_REQUIRED")
    require(exact_ns("/proc/self/ns/net") != host_net and exact_ns("/proc/self/ns/mnt") != host_mnt,
            "PRIVATE_NAMESPACES_REQUIRED")
    run("/usr/bin/mount", "--make-rprivate", "/")
    # unshare(CLONE_NEWNET) does not replace the original sysfs superblock.
    # A real resolver may consult netlink and sysfs; remount only inside this
    # proven independent mount namespace (no real seat/cgroup is used here).
    run("/usr/bin/mount", "-t", "sysfs", "-o", "ro,nodev,nosuid,noexec", "sysfs", "/sys")
    ip("link", "set", "lo", "up")
    require({name for _, name in socket.if_nameindex()} == {"lo"}
            and {item.name for item in Path("/sys/class/net").iterdir()} == {"lo"},
            "PRIVATE_CLIENT_TOPOLOGY_REQUIRED")
    require(not text("/usr/sbin/nft", "list", "tables").strip(), "PRIVATE_NFT_TABLES_REQUIRED")
    user = pwd.getpwnam("systemd-resolve")
    require(user.pw_uid > 0, "REAL_RESOLVER_UID_REQUIRED")
    suffix = secrets.token_hex(4)
    physical_ns, protected_ns = ("ozero-dns-p-" + suffix, "ozero-dns-v-" + suffix)
    with tempfile.TemporaryDirectory(prefix="ozero-resolved-guard-") as tmp, contextlib.ExitStack() as stack:
        work = Path(tmp)
        work.chmod(0o755)
        # Private tmpfs prevents *any* named netns, PID, socket, resolver
        # or network manager runtime artifacts from touching host /run.
        run("/usr/bin/mount", "-t", "tmpfs", "-o", "mode=0755,nodev,nosuid", "tmpfs", "/run")
        Path("/run/netns").mkdir(mode=0o755)
        setup_link(physical_ns, UPLINK, "p-peer", "192.0.2.1/24", PHYSICAL + "/24")
        stack.callback(ip, "netns", "del", physical_ns)
        ip("-n", physical_ns, "address", "add", PHYSICAL_LINK + "/24", "dev", "p-peer")
        setup_link(protected_ns, TUN, "v-peer", "198.51.100.1/24", PROTECTED + "/24",
                   "2001:db8:20::1/64", PROTECTED_V6 + "/64")
        stack.callback(ip, "netns", "del", protected_ns)
        netlink = {name: index for index, name in socket.if_nameindex()}
        sysfs = {entry.name: int((entry / "ifindex").read_text().strip())
                 for entry in Path("/sys/class/net").iterdir()}
        require(netlink == sysfs, "PRIVATE_NETLINK_SYSFS_MISMATCH")
        physical_log, protected_log = work / "physical.log", work / "protected.log"
        physical = start_peer(stack, physical_ns, PHYSICAL + "," + PHYSICAL_LINK, DECOY, physical_log)
        protected = start_peer(stack, protected_ns, PROTECTED + "," + PROTECTED_V6, ANSWER, protected_log)
        private_resolver(stack, work, user.pw_uid, user.pw_gid)
        for link, server in ((UPLINK, PHYSICAL_LINK), (TUN, PROTECTED)):
            run("/usr/bin/resolvectl", "dns", link, server)
            run("/usr/bin/resolvectl", "domain", link, "~.")
            run("/usr/bin/resolvectl", "dnsovertls", link, "no")
        before = "baseline-" + suffix + ".ozero.test"
        stub_query(before)
        wait_for(lambda: before in physical_log.read_text() and before in protected_log.read_text(),
                 "REAL_PARALLEL_ROOT_SCOPES_NOT_OBSERVED")
        stage("ACTUAL_PARALLEL_ROOT_QUERIES_OBSERVED")
        time.sleep(.5)
        run("/usr/sbin/nft", "-f", "-", input=resolver_guard(user.pw_uid).encode())
        guard_active = True
        def cleanup_guard():
            if guard_active:
                run("/usr/sbin/nft", "delete", "table", "inet", TABLE)
        stack.callback(cleanup_guard)
        lab_guard_checks(physical, protected, physical_log, protected_log, suffix)
        # Restore only test settings in this isolated daemon. Remove only the table we just created.
        run("/usr/sbin/nft", "delete", "table", "inet", TABLE)
        guard_active = False
        require(not text("/usr/sbin/nft", "list", "tables").strip(), "GUARD_NOT_RETIRED")
        run("/usr/bin/resolvectl", "dns", UPLINK, PHYSICAL_LINK)
        run("/usr/bin/resolvectl", "dnsovertls", UPLINK, "no")
        after = "after-" + suffix + ".ozero.test"
        stub_query(after)
        wait_for(lambda: after in physical_log.read_text(), "PHYSICAL_DNS_DID_NOT_RESUME")
        stage("ACTUAL_GUARD_REMOVAL_RESTORE_OK")
        exercise_production_guard(work, user, physical_log, protected_log, suffix)


def main():
    if len(sys.argv) == 4 and sys.argv[1] == "--peer":
        serve_peer(sys.argv[2], sys.argv[3])
    elif len(sys.argv) == 4 and sys.argv[1] == "--lab":
        lab(sys.argv[2], sys.argv[3])
    elif len(sys.argv) == 1:
        require(os.geteuid() == 0 and os.environ.get("GITHUB_ACTIONS") == "true", "DISPOSABLE_RUNNER_REQUIRED")
        command = ["/usr/bin/unshare", "--mount", "--net", "--pid", "--fork", "--kill-child", "--mount-proc",
                   *PYTHON, SCRIPT, "--lab", exact_ns("/proc/self/ns/net"), exact_ns("/proc/self/ns/mnt")]
        subprocess.run(command, check=True, timeout=165)
    else:
        raise SystemExit(2)


if __name__ == "__main__":
    main()
