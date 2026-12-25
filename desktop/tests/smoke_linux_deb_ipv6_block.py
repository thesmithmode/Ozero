#!/usr/bin/python3
"""Prove IPv6-off blocks a working physical IPv6 path in private Linux namespaces."""

import argparse
from contextlib import ExitStack
import os
from pathlib import Path
import pwd
import runpy
import select
import socket
import subprocess
from types import SimpleNamespace


policy = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_policy.py"))))
lab = policy.lab
require = lab.require
RUN = ("/usr/bin/python3", "-I", "-B")
IPV6 = "2001:db8::7"
CLIENT6 = "2001:db8:1::1"
PEER6 = "2001:db8:1::2"


def send_marker(client, body):
    client.sendall(b"HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: %d\r\n\r\n%s"
                   % (len(body), body))


def read_http(stream):
    require(stream.readline(256) == b"GET /ozero-vpn-smoke HTTP/1.1\r\n", "Unexpected HTTP request")
    for _ in range(32):
        line = stream.readline(2048)
        require(line, "Incomplete HTTP request")
        if line == b"\r\n":
            return
    raise RuntimeError("Too many HTTP headers")


def serve_socks(client):
    with client.makefile("rb") as stream:
        try:
            version, count = policy.read_exact(stream, 2)
        except EOFError:
            return  # A readiness probe may connect and immediately close.
        require(version == 5 and 0 in policy.read_exact(stream, count), "Unexpected SOCKS greeting")
        client.sendall(b"\x05\x00")
        require(policy.read_destination(stream) == "203.0.113.7", "Unexpected SOCKS destination")
        client.sendall(bytes.fromhex("05000001c00002020439"))
        read_http(stream)
        send_marker(client, b"policy-ipv4")


def peer():
    require(os.geteuid() != 0, "The witness must run unprivileged")
    with ExitStack() as stack:
        ipv6 = stack.enter_context(socket.socket(socket.AF_INET6, socket.SOCK_STREAM))
        ipv6.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 1)
        udp = stack.enter_context(socket.socket(socket.AF_INET6, socket.SOCK_DGRAM))
        udp.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 1)
        udp.bind((IPV6, 18082))
        witness = stack.enter_context(socket.socket())
        socks = stack.enter_context(socket.socket())
        for listener, address in ((ipv6, (IPV6, 18080)), (witness, (lab.ENDPOINT, 18081)),
                                  (socks, (lab.ENDPOINT, 1081))):
            listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            listener.bind(address)
            listener.listen()
        print("ready", flush=True)
        accepted = 0
        while True:
            readable, _, _ = select.select([ipv6, udp, witness, socks], [], [], 180)
            require(readable, "IPv6 witness deadline exceeded")
            for listener in readable:
                if listener is udp:
                    data, source = udp.recvfrom(128)
                    require(source[0] == CLIENT6 and data == b"ipv6-udp-witness", "Unexpected IPv6 UDP probe")
                    accepted += 1
                    udp.sendto(data, source)
                    continue
                client, source = listener.accept()
                with client:
                    client.settimeout(8)
                    if listener is socks:
                        serve_socks(client)
                        continue
                    if listener is ipv6:
                        accepted += 1
                        require(source[0] == CLIENT6, "IPv6 arrived over an unexpected path")
                    with client.makefile("rb") as stream:
                        read_http(stream)
                        body = b"physical-ipv6" if listener is ipv6 else str(accepted).encode("ascii")
                        send_marker(client, body)


def start_peer(stack, namespace, user):
    process = subprocess.Popen(
        [*lab.netns(namespace), "/usr/sbin/runuser", "-u", user, "--", *RUN, "-c",
         'import runpy,sys; runpy.run_path(sys.argv[1])["peer"]()', str(Path(__file__).resolve())],
        stdout=subprocess.PIPE, text=True,
    )
    stack.callback(process.stdout.close)
    stack.callback(lab.stop_process, process)
    require(select.select([process.stdout], [], [], 10)[0] and process.stdout.readline() == "ready\n",
            "IPv6 witness did not start")
    return process


def wait_lab_ipv6_ready(client, server):
    for namespace, device in ((client, "lab0"), (server, "lab1")):
        policy.wait_ipv6_ready(namespace)
        failed = lab.deb.run_ip(namespace, "-6", "addr", "show", "dadfailed")
        require(not failed, "IPv6 address duplicate detection failed")
        link_local = lab.deb.run_ip(namespace, "-6", "-o", "addr", "show", "dev", device, "scope", "link")
        require(link_local, "IPv6 link-local address is missing")


def exercise(uid, launcher):
    user = pwd.getpwuid(uid)
    client, server = lab.create_pair()
    for namespace, address, device in ((client, CLIENT6, "lab0"), (server, PEER6, "lab1")):
        lab.deb.run_ip(namespace, "-6", "address", "add", address + "/64", "dev", device, "nodad")
    lab.deb.run_ip(server, "-6", "address", "add", IPV6 + "/128", "dev", "lo", "nodad")
    lab.deb.run_ip(client, "-6", "route", "add", IPV6 + "/128", "via", PEER6, "dev", "lab0")
    wait_lab_ipv6_ready(client, server)
    policy.LAB.mkdir()
    namespace = lab.command(*lab.netns(client), "/usr/bin/readlink", "/proc/self/ns/net")
    (policy.LAB / "client-netns").write_text(namespace)
    calls, state = policy.install_private_resolver()
    with ExitStack() as stack:
        witness = start_peer(stack, server, user.pw_name)
        policy.start_service(stack, client, user.pw_name, "stub", uid)
        result = subprocess.run(
            [*lab.netns(client), "/usr/sbin/runuser", "-u", user.pw_name, "--", "/usr/bin/env",
             "HOME=" + user.pw_dir, *policy.coverage_java_environment(user, "ipv6-block"),
             "OZERO_INSTALLED_IPV6_BLOCK_LAB=1", "/usr/bin/xvfb-run", "-a",
             launcher, "--linux-installed-vpn-smoke"],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=300,
        )
        print(result.stdout, flush=True)
        result.check_returncode()
        require("OZERO_INSTALLED_LINUX_IPV6_BLOCK_OK" in result.stdout.splitlines(),
                "Missing application IPv6 blocking marker")
        require(witness.poll() is None, "IPv6 witness stopped before cleanup")
        policy.verify_cleanup(client, calls, state, cycles=2)
    print("OZERO_INSTALLED_LINUX_IPV6_BLOCK_LAB_OK", flush=True)


def isolated(uid, launcher, descriptors):
    require(os.getpid() == 1 and len(descriptors) == len(lab.NS_TYPES), "Missing private PID namespace")
    for kind, fd in zip(lab.NS_TYPES, descriptors):
        require(os.fstat(fd).st_ino != os.stat("/proc/self/ns/" + kind).st_ino, "Missing private " + kind)
        os.close(fd)
    lab.reset_child_signals()
    require(socket.if_nameindex() == [(1, "lo")], "Unexpected external network interface")
    for line in Path("/proc/self/mountinfo").read_text().splitlines():
        tags = line.split(" - ", 1)[0].split()[6:]
        require(not any(tag.startswith("shared:") for tag in tags), "Mount propagation is not private")
    lab.command("/usr/bin/mount", "-n", "-t", "tmpfs", "-o", "mode=0755,nosuid,nodev", "tmpfs", "/run")
    policy.installed_coverage.mount_offline_instrumentation(uid)
    exercise(uid, launcher)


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
        subprocess.run(
            ["/usr/bin/unshare", "--mount", "--net", "--pid", "--fork", "--kill-child", "--mount-proc",
             "--propagation", "private", "--", *RUN, "-c",
             'import runpy,sys; runpy.run_path(sys.argv[1])["isolated"]('
             'int(sys.argv[2]),sys.argv[3],list(map(int,sys.argv[4:])))',
             str(Path(__file__).resolve()), str(args.owner_uid), args.launcher, *map(str, descriptors)],
            check=True, pass_fds=descriptors, timeout=350,
            env={"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "LC_ALL": "C.UTF-8", "HOME": "/",
                 **policy.coverage_child_environment()},
        )


if __name__ == "__main__":
    main()
