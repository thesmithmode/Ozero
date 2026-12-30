import errno
import hashlib
import http.client
import ipaddress
import json
import os
import pathlib
import re
import secrets
import socket
import ssl
import struct
import subprocess
import sys

device, source, fake_range, resolver = sys.argv[1:5]
paths = {
    "ipapi.co": "/json/",
    "ifconfig.co": "/json",
    "www.cloudflare.com": "/cdn-cgi/trace",
    "api.ipify.org": "/?format=json",
}
IP_CANDIDATES = ("/usr/sbin/ip", "/sbin/ip", "/bin/ip", "/usr/bin/ip")


def find_ip_executable():
    for candidate in IP_CANDIDATES:
        if pathlib.Path(candidate).is_file() and os.access(candidate, os.X_OK):
            return candidate
    return IP_CANDIDATES[0]


IP_PATH = find_ip_executable()
static_proof = sys.argv[5] if len(sys.argv) > 5 and sys.argv[5].startswith("--static-proof=") else None
probe_hosts = sys.argv[6:] if static_proof else sys.argv[5:]


def finish(status, **fields):
    print(json.dumps(dict(status=status, **fields), ensure_ascii=True))
    sys.exit(0)


def query(*args):
    return subprocess.check_output(args, timeout=1, stderr=subprocess.DEVNULL, text=True).strip()


def identity():
    try:
        alias = pathlib.Path("/sys/class/net", device, "ifalias").read_text().strip()
        index = socket.if_nametoindex(device)
    except OSError:
        finish("route")
    if not re.fullmatch(r"Ozero sing-box [a-f0-9-]{36}", alias):
        finish("route")
    return index, alias


def route(address):
    rows = json.loads(query(IP_PATH, "-j", "-4", "route", "get", address))
    if len(rows) != 1 or rows[0].get("dev") != device or rows[0].get("prefsrc") != source:
        finish("route")


def check_dns_domains(domains, link, host):
    if not any(row.split() == link.split() + ["~."] for row in domains):
        finish("dns")
    for row in domains:
        if row.startswith(link):
            continue
        for name in row.partition(":")[2].split():
            suffix = name.lstrip("~").lower().rstrip(".")
            if not suffix or host == suffix or host.endswith("." + suffix):
                finish("unavailable")


def check_dns(index, host):
    ipaddress.IPv4Address(resolver)
    # Root-owned nft rules are not visible to this unprivileged verifier.
    # Never hand an unchecked resolver to libc. For a valid static/stub
    # configuration, prove the tunnel transport independently with bound DNS.
    lines = pathlib.Path("/etc/resolv.conf").read_text().splitlines()
    nameservers = [line.split()[1] for line in lines if line.split()[:1] == ["nameserver"] and len(line.split()) >= 2]
    if not nameservers:
        finish("unavailable")
    resolved = {"127.0.0.53", "127.0.0.54"}
    if not set(nameservers) <= resolved:
        if set(nameservers) & resolved:
            finish("unavailable")
        for server in nameservers:
            ipaddress.ip_address(server)
        return None
    link = "Link " + str(index) + " (" + device + "):"
    servers = query("/usr/bin/resolvectl", "dns", device).split()
    if servers != link.split() + [resolver]:
        finish("dns")
    domains = query("/usr/bin/resolvectl", "domain").splitlines()
    check_dns_domains(domains, link, host)
    route(resolver)
    # Preserve the exact resolver configuration and normalized link-domain view;
    # systemd may reorder link rows without changing their meaning.
    return tuple(lines), tuple(servers), tuple(sorted(row.strip() for row in domains))


def skip_dns_name(packet, offset):
    for _ in range(128):
        if offset >= len(packet):
            raise ValueError("Incomplete DNS name")
        length = packet[offset]
        offset += 1
        if length == 0:
            return offset
        if length & 0xc0 == 0xc0:
            if offset >= len(packet) or ((length & 0x3f) << 8 | packet[offset]) >= len(packet):
                raise ValueError("Invalid DNS compression pointer")
            return offset + 1
        if length > 63 or offset + length > len(packet):
            raise ValueError("Invalid DNS label")
        offset += length
    raise ValueError("DNS name is too long")


def parse_scoped_dns_a(packet, transaction, question):
    if len(packet) < 12:
        return []
    response_id, flags, questions, answers, _, _ = struct.unpack_from("!6H", packet)
    if (response_id != transaction or not flags & 0x8000 or flags & 0x7a0f
            or questions != 1 or answers > 32 or packet[12:12 + len(question)] != question):
        return []
    offset = 12 + len(question)
    addresses = []
    for _ in range(answers):
        offset = skip_dns_name(packet, offset)
        if offset + 10 > len(packet):
            return []
        kind, cls, _, size = struct.unpack_from("!HHIH", packet, offset)
        offset += 10
        if offset + size > len(packet):
            return []
        if kind == 1 and cls == 1 and size == 4:
            addresses.append(str(ipaddress.IPv4Address(packet[offset:offset + 4])))
        offset += size
    return addresses


def scoped_dns_a(host, target=None):
    route(resolver)
    transaction = secrets.randbits(16)
    question = b"".join(bytes((len(label),)) + label.encode("ascii") for label in host.split(".")) + b"\0\0\1\0\1"
    packet = struct.pack("!6H", transaction, 0x0100, 1, 0, 0, 0) + question
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as raw:
        raw.settimeout(2)
        raw.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, device.encode() + b"\0")
        raw.bind((source, 0))
        raw.connect((target or resolver, 53))
        raw.send(packet)
        response = raw.recv(4097)
    if len(response) > 4096:
        return []
    return parse_scoped_dns_a(response, transaction, question)


def static_servers(lines):
    servers = []
    for line in lines:
        fields = line.partition("#")[0].partition(";")[0].split()
        if fields and fields[0] == "nameserver":
            if len(fields) != 2:
                return None
            address = ipaddress.ip_address(fields[1])
            if (address.version != 4 or address.is_loopback or address.is_link_local or address.is_unspecified
                    or address.is_multicast or address.is_reserved):
                return None
            servers.append(str(address))
    if not servers or len(servers) > 3 or len(set(servers)) != len(servers):
        return None
    return servers


def static_snapshot(owner):
    if not static_proof:
        return None
    value = static_proof.removeprefix("--static-proof=").split(":")
    if (len(value) != 3 or value[0] != owner[1].removeprefix("Ozero sing-box ") or
            not value[1].isdigit() or int(value[1]) != owner[0] or not re.fullmatch(r"[a-f0-9]{64}", value[2])):
        return None
    files = [pathlib.Path(path).read_text(encoding="ascii", errors="replace").splitlines()
             for path in ("/etc/resolv.conf", "/etc/nsswitch.conf", "/etc/hosts")]
    encoded = json.dumps(files, separators=(",", ":"), sort_keys=True).encode("utf-8")
    if hashlib.sha256(encoded).hexdigest() != value[2]:
        return None
    return static_servers(files[0])


def trace(payload):
    fields = dict(line.partition("=")[::2] for line in payload.decode("ascii").splitlines() if "=" in line)
    return {"ip": fields["ip"], "country_code": fields.get("loc", "")}


def metadata(payload, host):
    info = trace(payload) if paths[host] == "/cdn-cgi/trace" else json.loads(payload)
    if not isinstance(info["ip"], str):
        return None
    address = ipaddress.ip_address(info["ip"])
    if not address.is_global or address.is_multicast:
        return None

    def text(value):
        if isinstance(value, str) and value.isprintable() and len(value) <= 64:
            return value.strip()
        return ""

    code = text(info.get("country_code")).upper()
    return dict(ip=str(address), country=text(info.get("country_name") or info.get("country")),
                countryCode=code if re.fullmatch("[A-Z]{2}", code) else "", city=text(info.get("city")))


def request(host, address, context):
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as raw:
        raw.settimeout(3)
        raw.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, device.encode() + b"\0")
        raw.bind((source, 0))
        raw.connect((address, 443))
        with context.wrap_socket(raw, server_hostname=host) as stream:
            request_line = "GET " + paths[host] + " HTTP/1.1\r\nHost: " + host
            headers = "\r\nAccept: application/json\r\nUser-Agent: Ozero-Desktop-IpInfo/1"
            headers += "\r\nConnection: close\r\n\r\n"
            stream.sendall((request_line + headers).encode("ascii"))
            with http.client.HTTPResponse(stream) as response:
                response.begin()
                if response.status != 200:
                    return None
                body = response.read(16385)
                return metadata(body, host) if len(body) <= 16384 else None


def all_fake_answers(answers, network):
    return all(answer and all(ipaddress.ip_address(ip) in network for ip in answer) for answer in answers)


def resolve_host(host, owner, system_dns_verified):
    static_verified = False
    servers = None
    if system_dns_verified:
        results = socket.getaddrinfo(host + ".", 443, socket.AF_INET, socket.SOCK_STREAM)
        addresses = [entry[4][0] for entry in results]
    else:
        try:
            servers = static_snapshot(owner)
            if servers:
                answers = [scoped_dns_a(host, server) for server in servers]
                network = ipaddress.ip_network(fake_range)
                static_verified = all_fake_answers(answers, network)
        except (OSError, ValueError):
            static_verified = False
        addresses = answers[0] if static_verified else scoped_dns_a(host)
    return addresses, static_verified, servers


def request_result(host, address, context):
    try:
        info = request(host, address, context)
    except PermissionError:
        finish("unavailable", reason="checker")
    except ssl.SSLError:
        return None, False, "tls"
    except (ConnectionError, TimeoutError) as failure:
        return None, True, "timeout" if isinstance(failure, TimeoutError) else "network"
    except OSError as failure:
        if failure.errno in (errno.ENETUNREACH, errno.EHOSTUNREACH, errno.ECONNRESET, errno.ECONNREFUSED):
            return None, True, "network"
        return None, False, "checker"
    except (http.client.HTTPException, ValueError, TypeError, KeyError):
        return None, False, "http"
    return info, False, None


def finish_verified(info, address, host, owner, system_dns_verified, static_verified, servers):
    route(address)
    if identity() != owner:
        finish("route")
    if system_dns_verified:
        if check_dns(owner[0], host) == system_dns_verified and identity() == owner:
            finish("ok", **info)
        finish("egress")
    if static_verified:
        try:
            if static_snapshot(owner) == servers:
                finish("nft-ok", **info)
        except (OSError, ValueError):
            pass
    finish("egress")  # protected traffic proven; system resolver still unverified


def probe_host(host, owner, context):
    system_dns_verified = check_dns(owner[0], host)
    try:
        addresses, static_verified, servers = resolve_host(host, owner, system_dns_verified)
    except PermissionError:
        finish("unavailable", reason="checker")
    except (OSError, ValueError):
        return 0, False, "dns"
    network = ipaddress.ip_network(fake_range)
    if not addresses or any(ipaddress.ip_address(ip) not in network for ip in addresses):
        return 0, False, "dns"
    route(addresses[0])
    if identity() != owner:
        finish("route")
    info, network_failed, reason = request_result(host, addresses[0], context)
    if reason:
        return 1, network_failed, reason
    if info:
        finish_verified(info, addresses[0], host, owner, system_dns_verified, static_verified, servers)
    return 1, False, "http"


def probe():
    # Reject the entire request before any DNS or HTTPS if Kotlin and this
    # independently maintained endpoint allowlist ever disagree.
    if not probe_hosts or any(host not in paths for host in probe_hosts):
        finish("unavailable", reason="checker")
    owner = identity()
    try:
        context = ssl.create_default_context()
        if not context.cert_store_stats()["x509_ca"]:
            finish("unavailable", reason="checker_ca")
    except OSError:
        finish("unavailable", reason="checker_ca")
    request_attempts = 0
    network_failures = 0
    reasons = set()
    for host in probe_hosts:
        attempts, network_failed, reason = probe_host(host, owner, context)
        request_attempts += attempts
        network_failures += network_failed
        reasons.add(reason)
    # DNS skips, TLS/HTTP errors, and duplicate names are inconclusive: do not
    # turn them into evidence that every independent HTTPS endpoint is unreachable.
    if (network_failures >= 2 and request_attempts == network_failures == len(probe_hosts)
            and len(set(probe_hosts)) == len(probe_hosts)):
        finish("endpoints", reason=next(iter(reasons)) if len(reasons) == 1 else "mixed")
    finish("unavailable", reason=next(iter(reasons)) if len(reasons) == 1 else "mixed" if reasons else "checker")


try:
    probe()
except (OSError, subprocess.SubprocessError, ValueError, TypeError, KeyError, IndexError, AttributeError):
    finish("unavailable", reason="checker")
