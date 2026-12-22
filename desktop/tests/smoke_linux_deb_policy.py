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
import socket
import subprocess
import sys
import time
from types import SimpleNamespace


# Reuse the Debian lab's veth topology, namespace commands and resolver journal.
lab = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_warp.py"))))
require = lab.require
LAB = Path("/run/ozero-policy-lab")
DNS = "1.1.1.1"
TUN = "ozero-sbox"
EXPECTED = {"203.0.113.7": b"policy-ipv4", "2001:db8::7": b"policy-ipv6", "ozero.test": b"policy-domain"}
GROUP_EXPECTED = {
    "203.0.113.7": b"policy-ipv4",
    "2001:db8::7": b"policy-ipv6",
    "allowed.ozero.test": b"policy-allowed",
    "203.0.113.8": b"policy-ipv4-retry",
    "2001:db8::8": b"policy-ipv6-retry",
    "overlap.ozero.test": b"policy-overlap",
}
DIRECT_DNS = "77.88.8.8"
DIRECT_IP = "203.0.113.9"
RUN = ("/usr/bin/python3", "-I", "-B")


def read_exact(stream, size):
    data = stream.read(size)
    if len(data) != size:
        raise EOFError("Unfinished SOCKS negotiation")
    return data


def read_destination(stream):
    version, command, reserved, kind = read_exact(stream, 4)
    require((version, command, reserved) == (5, 1, 0), "Expected SOCKS5 CONNECT")
    if kind == 3:
        name = read_exact(stream, read_exact(stream, 1)[0]).decode("ascii").lower().rstrip(".")
    elif kind in (1, 4):
        family, size = (socket.AF_INET, 4) if kind == 1 else (socket.AF_INET6, 16)
        name = socket.inet_ntop(family, read_exact(stream, size))
    else:
        raise RuntimeError("Unexpected SOCKS address family")
    require(int.from_bytes(read_exact(stream, 2), "big") == 18080, "Unexpected destination port")
    return name


def serve_marker(listener, client, remaining, ordered=False):
    client.settimeout(10)
    with client.makefile("rb") as stream:
        version, count = read_exact(stream, 2)
        require(version == 5 and 0 in read_exact(stream, count), "Expected SOCKS5 without authentication")
        client.sendall(b"\x05\x00")
        destination = read_destination(stream)
        require(destination in remaining, "Unexpected or repeated policy destination")
        if ordered:
            require(destination == next(iter(remaining)), "Policy group order was not respected")
        client.sendall(bytes.fromhex("05000001c00002020439"))
        require(stream.readline(256) == b"GET /ozero-vpn-smoke HTTP/1.1\r\n", "Missing HTTP marker request")
        for _ in range(32):
            if stream.readline(2048) == b"\r\n":
                break
        else:
            raise RuntimeError("Malformed HTTP headers")
        body = remaining.pop(destination)
        if not remaining:
            listener.close()  # Subsequent requests must fail while the TUN remains in place.
        client.sendall(b"HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: %d\r\n\r\n%s" % (len(body), body))


def peer(groups=False):
    require(os.geteuid() != 0, "The SOCKS peer must run as the unprivileged user")
    remaining = (GROUP_EXPECTED if groups else EXPECTED).copy()
    with socket.socket() as listener:
        listener.bind((lab.ENDPOINT, 1081))
        listener.listen()
        listener.settimeout(160)
        print("ready", flush=True)
        while remaining:
            with listener.accept()[0] as client:
                try:
                    serve_marker(listener, client, remaining, ordered=groups)
                except EOFError:
                    # sing-box may close a speculative connection before sending CONNECT.
                    continue


def group_peer():
    peer(groups=True)


def direct_dns_answer(data):
    require(len(data) >= 17 and data[4:6] == b"\x00\x01", "Invalid direct DNS question")
    question = b"\x06direct\x05ozero\x04test\x00\x00\x01\x00\x01"
    require(data[12:12 + len(question)] == question, "Unexpected direct DNS query")
    return (data[:2] + bytes.fromhex("81800001000100000000") + question
            + bytes.fromhex("c00c00010001000000000004") + socket.inet_aton(DIRECT_IP))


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


def install_private_resolver():
    calls, _, _, _, _, state, shim = lab.deb.write_resolvectl_shim(LAB)
    lab.prepare_resolver(Path("/run"), Path("/etc"))
    target = Path("/etc/resolv.conf").resolve()
    require(target in (Path("/run/systemd/resolve/stub-resolv.conf"),
                       Path("/run/systemd/resolve/resolv.conf")), "Unexpected resolver target")
    lab.command("/usr/bin/mount", "--bind", str(shim), "/usr/bin/resolvectl")
    private = LAB / "resolv.conf"
    private.write_text("nameserver 127.0.0.53\noptions timeout:4 attempts:1\n")
    lab.command("/usr/bin/mount", "--bind", str(private), str(target))
    return calls, state


def start_service(stack, namespace, user, action, uid):
    prefix = [*lab.netns(namespace)]
    if action in ("peer", "group_peer"):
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


def verify_cleanup(client, calls, state, cycles=1):
    journal = lab.deb.read_dns_calls(calls)
    expected = [["dns", TUN, DNS], ["domain", TUN, "~."], ["default-route", TUN, "yes"], ["revert", TUN]]
    operations = [op for op in journal if len(op) >= 2 and op[1] == TUN]
    require(operations == expected * cycles and not state.exists(), "Policy DNS settings were not installed and reverted")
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


def exercise(uid, launcher, groups=False):
    user = pwd.getpwuid(uid)
    client, server = lab.create_pair()
    LAB.mkdir()
    namespace = lab.command(*lab.netns(client), "/usr/bin/readlink", "/proc/self/ns/net")
    (LAB / "client-netns").write_text(namespace)
    calls, state = install_private_resolver()
    helper = SimpleNamespace(**runpy.run_path(lab.deb.HELPER))
    require(helper.warp_dns_backend() == "resolved", "Isolated resolver fixture is not active")
    if groups:
        configure_direct_peer(client, server)
    with ExitStack() as stack:
        upstream = start_service(stack, server, user.pw_name, "group_peer" if groups else "peer", uid)
        direct_peer = start_service(stack, server, user.pw_name, "direct", uid) if groups else None
        resolver = start_service(stack, client, user.pw_name, "stub", uid)
        wait_ipv6_ready(client)
        result = subprocess.run(
            [*lab.netns(client), "/usr/sbin/runuser", "-u", user.pw_name, "--", "/usr/bin/env",
             "HOME=" + user.pw_dir, "OZERO_INSTALLED_POLICY_LAB=1",
             "OZERO_INSTALLED_POLICY_GROUPS=" + ("1" if groups else "0"), "/usr/bin/xvfb-run", "-a",
             launcher, "--linux-installed-vpn-smoke"],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=280 if groups else 220,
        )
        print(result.stdout, flush=True)
        result.check_returncode()
        require("OZERO_INSTALLED_LINUX_POLICY_TUN_OK" in result.stdout.splitlines(), "Missing application marker")
        require(upstream.wait(timeout=5) == 0, "The policy peer did not serve all markers")
        if groups:
            require(direct_peer.poll() is None, "Direct peer failed")
            lab.stop_process(direct_peer)
            require(direct_peer.stdout.read().splitlines() == ["dns", "http"] * 2,
                    "Direct DNS and HTTP did not use the controlled peer exactly once per cycle")
        else:
            require(resolver.poll() is None and select.select([resolver.stdout], [], [], 5)[0]
                    and resolver.stdout.readline() == "forwarded\n", "System DNS did not use the test stub")
        verify_cleanup(client, calls, state, cycles=2 if groups else 1)
    print("OZERO_INSTALLED_LINUX_POLICY_LAB_OK", flush=True)


def isolated(uid, launcher, descriptors, groups=False):
    require(os.getpid() == 1 and len(descriptors) == len(lab.NS_TYPES), "Missing private PID namespace")
    for kind, fd in zip(lab.NS_TYPES, descriptors):
        require(os.fstat(fd).st_ino != os.stat("/proc/self/ns/" + kind).st_ino, "Missing private " + kind)
        os.close(fd)
    require(socket.if_nameindex() == [(1, "lo")], "Unexpected external network interface")
    for line in Path("/proc/self/mountinfo").read_text().splitlines():
        tags = line.split(" - ", 1)[0].split()[6:]
        require(not any(tag.startswith("shared:") for tag in tags), "Mount propagation is not private")
    # Keep namespace handles, helper state and resolver fixtures off the host.
    lab.command("/usr/bin/mount", "-n", "-t", "tmpfs", "-o", "mode=0755,nosuid,nodev", "tmpfs", "/run")
    exercise(uid, launcher, groups)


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
        for groups in (False, True):
            subprocess.run(
                ["/usr/bin/unshare", "--mount", "--net", "--pid", "--fork", "--kill-child", "--mount-proc",
                 "--propagation", "private", "--", *RUN, "-c",
                 'import runpy,sys; runpy.run_path(sys.argv[1])["isolated"]('
                 'int(sys.argv[2]),sys.argv[3],list(map(int,sys.argv[5:])),sys.argv[4]=="1")',
                 str(Path(__file__).resolve()), str(args.owner_uid), args.launcher, str(int(groups)), *map(str, descriptors)],
                check=True, pass_fds=descriptors, timeout=350,
                env={"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "LC_ALL": "C.UTF-8", "HOME": "/"},
            )


if __name__ == "__main__":
    main()
