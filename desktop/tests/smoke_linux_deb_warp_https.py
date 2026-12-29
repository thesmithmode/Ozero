#!/usr/bin/env python3
"""Check end-to-end HTTPS via installed WARP and a one-destination TCP relay."""

from contextlib import ExitStack
import errno
import http.client
import ipaddress
import json
import os
from pathlib import Path
import pwd
import runpy
import select
import socket
import ssl
import subprocess
import sys
import time
from types import SimpleNamespace
import uuid


warp = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_warp.py"))))
deb = warp.deb
require = warp.require
HOST = "github.com"
ATTEMPTS = 2
SCRIPT = str(Path(__file__).resolve())


def public_ipv4(value):
    address = ipaddress.IPv4Address(value)
    require(address.is_global and not address.is_multicast, "Expected a public IPv4 destination")
    return str(address)


def is_tls(stream):
    return isinstance(stream, ssl.SSLSocket) or getattr(stream, "is_tls", False) is True


def half_close(destination):
    try:
        destination.shutdown(socket.SHUT_WR)
    except OSError as failure:
        if failure.errno not in (errno.ENOTCONN, errno.ECONNRESET, errno.EPIPE):
            raise


def bridge(left, right):
    deadline = time.monotonic() + 25
    remaining = 256 * 1024
    readers = [left, right]
    has_tls = any(is_tls(stream) for stream in readers)
    while readers:
        # TLS may already hold decrypted bytes although its socket is no longer readable.
        ready = [stream for stream in readers if isinstance(stream, ssl.SSLSocket) and stream.pending()]
        if not ready:
            ready = select.select(readers, [], [], max(0, deadline - time.monotonic()))[0]
        require(ready and time.monotonic() < deadline, "HTTPS relay timed out")
        for source in ready:
            try:
                data = source.recv(16384)
            except ConnectionResetError:
                return
            if not data:
                if has_tls:
                    return
                readers.remove(source)
                destination = right if source is left else left
                half_close(destination)
                continue
            remaining -= len(data)
            require(remaining >= 0, "HTTPS relay exceeded the transfer limit")
            destination = right if source is left else left
            try:
                destination.sendall(data)
            except (BrokenPipeError, ConnectionResetError):
                return


def egress(*descriptors, observe=None):
    require(os.geteuid() != 0, "Runner egress must run unprivileged")
    results = socket.getaddrinfo(HOST, 443, socket.AF_INET, socket.SOCK_STREAM)
    target = public_ipv4(results[0][4][0])
    for index, descriptor in enumerate(descriptors):
        with socket.socket(fileno=int(descriptor)) as channel:
            channel.settimeout(150)
            if index == 0:
                channel.sendall(socket.inet_aton(target))
            require(channel.recv(1) == b"H", "Missing peer connection")
            channel.settimeout(10)
            with socket.create_connection((target, 443), timeout=10) as remote:
                if observe is None:
                    bridge(channel, remote)
                else:
                    bridge(observe(channel, "channel"), observe(remote, "remote"))


def inherited_channel(descriptor):
    channel = socket.socket(fileno=int(descriptor))
    try:
        require(channel.family == socket.AF_UNIX and channel.type == socket.SOCK_STREAM,
                "Invalid inherited HTTPS channel")
        channel.getpeername()
        return channel
    except (OSError, RuntimeError):
        channel.close()
        raise


def serve(target, descriptor):
    with inherited_channel(descriptor) as channel, socket.socket() as listener:
        channel.settimeout(10)
        listener.settimeout(10)
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, warp.PEER.encode() + b"\0")
        listener.bind((target, 443))
        listener.listen(1)
        print("ready", flush=True)
        connection, source = listener.accept()
        with connection:
            require(source[0] == warp.CLIENT_IP, "HTTPS bypassed the tunnel")
            connection.settimeout(10)
            channel.sendall(b"H")
            bridge(connection, channel)
            try:
                channel.shutdown(socket.SHUT_WR)
            except OSError as failure:
                if failure.errno not in (errno.ENOTCONN, errno.ECONNRESET):
                    raise


def check_offline(target):
    with socket.socket() as sock:
        sock.settimeout(3)
        require(sock.connect_ex((target, 443)) == errno.ENETUNREACH, "Unexpected direct HTTPS route")


def check_https(target, progress=lambda _: None):
    progress("connect")
    with socket.create_connection((target, 443), timeout=10) as connection:
        progress("tls")
        with ssl.create_default_context().wrap_socket(connection, server_hostname=HOST) as stream:
            progress("http")
            stream.sendall(b"HEAD / HTTP/1.1\r\nHost: github.com\r\n"
                           b"User-Agent: Ozero-Desktop-Smoke/1.0\r\nConnection: close\r\n\r\n")
            progress("http_sent")
            response = http.client.HTTPResponse(stream)
            try:
                response.begin()
                progress("http_response")
                require(response.status == 200, "Unexpected HTTP status from GitHub")
            finally:
                response.close()


def worker(operation, *arguments):
    return [sys.executable, "-I", "-B", "-c",
            'import runpy, sys; runpy.run_path(sys.argv[1])[sys.argv[2]](*sys.argv[3:])',
            SCRIPT, operation, *map(str, arguments)]


def probe(client, peer, target, channel):
    route = json.loads(deb.run_ip(client, "-j", "route", "get", target))
    require(route[0]["dev"] == warp.CLIENT, "HTTPS destination bypasses WARP")
    fd = channel.fileno()
    server = subprocess.Popen([*warp.netns(peer), *worker("serve", target, fd)],
                              pass_fds=(fd,), stdin=subprocess.DEVNULL, stdout=subprocess.PIPE)
    channel.close()
    try:
        require(select.select([server.stdout], [], [], 5)[0] and server.stdout.readline() == b"ready\n",
                "HTTPS peer did not start")
        subprocess.run([*warp.netns(client), *worker("check_https", target)], check=True, timeout=30)
        require(server.wait(timeout=10) == 0, "HTTPS relay failed")
    finally:
        warp.stop_process(server)
        server.stdout.close()


def exercise(uid, helper, channels):
    client, peer = warp.create_pair()
    baseline = deb.network_policy_state(client)
    channels[0].settimeout(15)
    with channels[0].makefile("rb") as reader:
        target = public_ipv4(socket.inet_ntoa(reader.read(4)))
    deb.run_ip(peer, "address", "add", target + "/32", "dev", "lo")
    private, public = warp.keypair(helper.AWG_PATH)
    peer_private, peer_public = warp.keypair(helper.AWG_PATH)
    directory = Path("/run/warp-https")
    directory.mkdir()
    _, _, _, release, _, dns_state, shim = deb.write_resolvectl_shim(directory, expire_removed_links=True)
    with ExitStack() as stack:
        warp.start_peer(stack, peer, helper, peer_private, public)
        broker = deb.start_broker(client, uid, shim)
        deb.register_broker_cleanup(stack, broker, release)
        warp.command(*warp.netns(client), *worker("check_offline", target))
        for channel in channels:
            lease = str(uuid.uuid4())
            result = broker.request("start", lease, warp.request(helper, private, peer_public), timeout=100)
            warp.require_ready(result)
            require(warp.handshake(client, helper.AWG_PATH, warp.CLIENT, peer_public) > 0, "Missing WARP handshake")
            probe(client, peer, target, channel)
            deb.stop_lease_twice(broker, lease)
            warp.assert_clean(client, lease, helper, baseline, shim, dns_state)
            warp.command(*warp.netns(client), *worker("check_offline", target))
    print("Verified GitHub HTTPS over WARP twice with no direct route before or after", flush=True)


def isolated(uid, descriptors):
    require(len(descriptors) == len(warp.NS_TYPES) + ATTEMPTS, "Missing HTTPS channels")
    with ExitStack() as stack:
        channels = [stack.enter_context(inherited_channel(fd)) for fd in descriptors[-ATTEMPTS:]]
        warp.isolated(uid, descriptors[:-ATTEMPTS], lambda owner, helper: exercise(owner, helper, channels))


def main():
    uid = warp.owner_uid()
    with ExitStack() as stack:
        pairs = [(stack.enter_context(left), stack.enter_context(right))
                 for left, right in (socket.socketpair() for _ in range(ATTEMPTS))]
        inputs = [left.fileno() for left, _ in pairs]
        process = subprocess.Popen(worker("egress", *inputs), pass_fds=inputs, user=uid, group=pwd.getpwuid(uid).pw_gid,
                                   extra_groups=[], env={"PATH": "/usr/bin:/bin", "LC_ALL": "C", "HOME": "/"},
                                   stdin=subprocess.DEVNULL)
        stack.callback(warp.stop_process, process)
        for left, _ in pairs:
            left.close()
        warp.launch_isolated(uid, SCRIPT, [right.fileno() for _, right in pairs])
        require(process.wait(timeout=10) == 0, "Runner HTTPS egress failed")


if __name__ == "__main__":
    main()
