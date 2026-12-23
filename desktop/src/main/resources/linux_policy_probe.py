import http.client
import ipaddress
import json
import pathlib
import re
import socket
import ssl
import subprocess
import sys

device, source, fake_range, resolver = sys.argv[1:5]
paths = {
    "ipapi.co": "/json/",
    "ifconfig.co": "/json",
    "www.cloudflare.com": "/cdn-cgi/trace",
    "api.ipify.org": "/?format=json",
}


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
    rows = json.loads(query("/usr/sbin/ip", "-j", "-4", "route", "get", address))
    if len(rows) != 1 or rows[0].get("dev") != device or rows[0].get("prefsrc") != source:
        finish("route")


def check_dns(index, host):
    ipaddress.IPv4Address(resolver)
    # The helper deliberately uses nftables for static DNS, even when resolvectl is installed.
    # Root-owned nft rules are not visible to this unprivileged verifier. Missing resolved link
    # settings must not tear down a healthy fallback tunnel, or be presented as a verified one.
    lines = pathlib.Path("/etc/resolv.conf").read_text().splitlines()
    nameservers = [line.split()[1] for line in lines if line.split()[:1] == ["nameserver"] and len(line.split()) >= 2]
    if not nameservers or not set(nameservers) <= {"127.0.0.53", "127.0.0.54"}:
        finish("unavailable")
    link = "Link " + str(index) + " (" + device + "):"
    servers = query("/usr/bin/resolvectl", "dns", device).split()
    if servers != link.split() + [resolver]:
        finish("dns")
    domains = query("/usr/bin/resolvectl", "domain").splitlines()
    if not any(row.split() == link.split() + ["~."] for row in domains):
        finish("dns")
    for row in domains:
        if row.startswith(link):
            continue
        for name in row.partition(":")[2].split():
            suffix = name.lstrip("~").lower().rstrip(".")
            if not suffix or host == suffix or host.endswith("." + suffix):
                finish("unavailable")
    route(resolver)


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


def probe():
    owner = identity()
    context = ssl.create_default_context()
    if not context.cert_store_stats()["x509_ca"]:
        finish("unavailable")
    for host in sys.argv[5:]:
        if host not in paths:
            finish("unavailable")
        check_dns(owner[0], host)
        try:
            results = socket.getaddrinfo(host + ".", 443, socket.AF_INET, socket.SOCK_STREAM)
        except socket.gaierror:
            continue
        addresses = [entry[4][0] for entry in results]
        network = ipaddress.ip_network(fake_range)
        if not addresses or any(ipaddress.ip_address(ip) not in network for ip in addresses):
            continue
        route(addresses[0])
        if identity() != owner:
            finish("route")
        try:
            info = request(host, addresses[0], context)
        except PermissionError:
            finish("unavailable")
        except (OSError, http.client.HTTPException, ValueError, TypeError, KeyError):
            continue
        if info:
            route(addresses[0])
            if identity() != owner:
                finish("route")
            finish("ok", **info)
    finish("unavailable")


try:
    probe()
except (OSError, subprocess.SubprocessError, ValueError, TypeError, KeyError, IndexError, AttributeError):
    finish("unavailable")
