#!/usr/bin/env python3
"""Shared one-destination HTTPS channel for isolated native SOCKS fixtures."""

from contextlib import ExitStack
import errno
import http.client
import json
import os
from pathlib import Path
import pwd
import runpy
import socket
import ssl
import subprocess
import sys
from types import SimpleNamespace

opera = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_opera.py"))))
https = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_warp_https.py"))))
require = opera.require


def direct_blocked(target):
    with socket.socket() as stream:
        stream.settimeout(3)
        require(stream.connect_ex((target, 443)) == errno.ENETUNREACH, "Unexpected direct HTTPS route")


def socks_https(port, target):
    with socket.create_connection(("127.0.0.1", port), timeout=10) as stream:
        stream.settimeout(10)
        stream.sendall(b"\x05\x01\x00")
        require(opera.receive_exact(stream, 2) == b"\x05\x00", "SOCKS greeting failed")
        stream.sendall(b"\x05\x01\x00\x01" + socket.inet_aton(target) + (443).to_bytes(2, "big"))
        reply = opera.receive_exact(stream, 4)
        require(reply[:3] == b"\x05\x00\x00" and reply[3] in (1, 3, 4), "SOCKS CONNECT failed")
        length = {1: 4, 4: 16}.get(reply[3])
        if length is None:
            length = opera.receive_exact(stream, 1)[0]
        opera.receive_exact(stream, length + 2)
        # This is the platform trust store, not the private CA used by the fixture proxy.
        with ssl.create_default_context().wrap_socket(stream, server_hostname=https.HOST) as tls:
            tls.sendall(b"HEAD / HTTP/1.1\r\nHost: github.com\r\n"
                        b"User-Agent: Ozero-Desktop-Smoke/1.0\r\nConnection: close\r\n\r\n")
            response = http.client.HTTPResponse(tls)
            try:
                response.begin()
                require(response.status == 200, "Unexpected HTTP status from GitHub")
            finally:
                response.close()


def read_egress_address(channel):
    data = b""
    while len(data) < 4:
        part = channel.recv(4 - len(data))
        require(part, "Missing runner egress address")
        data += part
    return https.public_ipv4(socket.inet_ntoa(data))


def tunnel_counters(lab, namespace, interface):
    require(interface == "ozero-sbox", "Unexpected policy tunnel")
    links = json.loads(lab.deb.run_ip(namespace, "-j", "-s", "link", "show", "dev", interface))
    require(len(links) == 1 and links[0].get("ifname") == interface, "Policy tunnel counters unavailable")
    statistics = links[0].get("stats64", links[0].get("stats", {}))
    values = tuple(statistics.get(direction, {}).get("bytes") for direction in ("rx", "tx"))
    require(all(type(value) is int and value >= 0 for value in values), "Invalid policy tunnel counters")
    return values


def isolated(uid, parent_net, descriptor, scenario, *arguments):
    require(os.geteuid() == 0, "Expected isolated root setup")
    require(os.fstat(int(parent_net)).st_ino != os.stat("/proc/self/ns/net").st_ino,
            "Network namespace did not change")
    os.close(int(parent_net))
    https.warp.reset_child_signals()
    require({name for _, name in socket.if_nameindex()} == {"lo"}, "Unexpected interfaces")
    subprocess.run(["/usr/sbin/ip", "link", "set", "lo", "up"], check=True, timeout=10)
    subprocess.run(["/usr/sbin/sysctl", "-q", "-w", "net.ipv4.ip_unprivileged_port_start=0"],
                   check=True, timeout=10)
    user = pwd.getpwuid(int(uid))
    os.setgroups([])
    os.setgid(user.pw_gid)
    os.setuid(user.pw_uid)
    scenario(descriptor, *arguments)


def launch(uid, script, *arguments):
    require(os.geteuid() == 0 and uid > 0, "Expected root and a non-root owner")
    user = pwd.getpwuid(uid)
    with ExitStack() as stack:
        left, right = socket.socketpair()
        stack.enter_context(left)
        stack.enter_context(right)
        egress = subprocess.Popen(https.worker("egress", left.fileno()), pass_fds=(left.fileno(),),
                                  user=user.pw_uid, group=user.pw_gid, extra_groups=[],
                                  env={"PATH": "/usr/bin:/bin", "LC_ALL": "C", "HOME": "/"},
                                  stdin=subprocess.DEVNULL)
        stack.callback(https.warp.stop_process, egress)
        left.close()
        namespace = os.open("/proc/self/ns/net", os.O_RDONLY)
        stack.callback(os.close, namespace)
        fds = (namespace, right.fileno())
        subprocess.run(["/usr/bin/unshare", "--net", "--pid", "--fork", "--kill-child", "--", sys.executable, "-I", "-B", "-c",
                        'import runpy,sys; runpy.run_path(sys.argv[1])["isolated"](*sys.argv[2:])',
                        script, str(uid), *map(str, fds), *map(str, arguments)],
                       check=True, pass_fds=fds, timeout=120,
                       env={"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "LC_ALL": "C", "HOME": "/"})
        right.close()
        require(egress.wait(timeout=10) == 0, "Runner HTTPS egress failed")


def delayed_egress(data_fd, gate_fd, observe=None):
    require(os.geteuid() != 0, "Runner egress must be unprivileged")
    with https.inherited_channel(gate_fd) as gate:
        gate.settimeout(540)
        require(gate.recv(1) == b"G", "Missing isolated HTTPS request")
    if observe is None:
        https.egress(data_fd)
    else:
        https.egress(data_fd, observe=observe)


def launch_delayed(uid, script, *arguments, egress_script=None):
    """Start an unprivileged, one-destination relay only when the private lab is ready."""
    require(os.geteuid() == 0 and uid > 0, "Expected root and a non-root owner")
    user = pwd.getpwuid(uid)
    with ExitStack() as stack:
        data_left, data_right = socket.socketpair()
        gate_left, gate_right = socket.socketpair()
        for channel in (data_left, data_right, gate_left, gate_right):
            stack.enter_context(channel)
        egress = subprocess.Popen(
            [sys.executable, "-I", "-B", "-c",
             'import runpy,sys; runpy.run_path(sys.argv[1])["delayed_egress"](*sys.argv[2:])',
             str(Path(egress_script or __file__).resolve()), str(data_left.fileno()), str(gate_left.fileno())],
            pass_fds=(data_left.fileno(), gate_left.fileno()), user=user.pw_uid,
            group=user.pw_gid, extra_groups=[], stdin=subprocess.DEVNULL,
            env={"PATH": "/usr/bin:/bin", "LC_ALL": "C", "HOME": "/"},
        )
        stack.callback(https.warp.stop_process, egress)
        data_left.close()
        gate_left.close()
        descriptors = []
        for kind in https.warp.NS_TYPES:
            descriptor = os.open("/proc/self/ns/" + kind, os.O_RDONLY)
            stack.callback(os.close, descriptor)
            descriptors.append(descriptor)
        child_fds = [*descriptors, data_right.fileno(), gate_right.fileno()]
        subprocess.run(
            ["/usr/bin/unshare", "--mount", "--net", "--pid", "--fork", "--kill-child", "--mount-proc",
             "--propagation", "private", "--", sys.executable, "-I", "-B", "-c",
             'import runpy,sys; n=int(sys.argv[3]); runpy.run_path(sys.argv[1])["isolated"]('
             'int(sys.argv[2]),*sys.argv[4:4+n],list(map(int,sys.argv[4+n:])))',
             script, str(uid), str(len(arguments)), *map(str, arguments), *map(str, child_fds)],
            check=True, pass_fds=child_fds, timeout=540,
            env={"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "LC_ALL": "C.UTF-8", "HOME": "/",
                 **({"OZERO_CI_INSTALLED_COVERAGE_ROOT": os.environ["OZERO_CI_INSTALLED_COVERAGE_ROOT"]}
                    if os.environ.get("OZERO_CI_INSTALLED_COVERAGE_ROOT") else {})},
        )
        data_right.close()
        gate_right.close()
        require(egress.wait(timeout=10) == 0, "Runner HTTPS egress failed")
