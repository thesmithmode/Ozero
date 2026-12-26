#!/usr/bin/env python3
"""Public HTTPS through installed FPTN and classifier with a pinned fixture peer.

The client and FPTN server live in the existing private lab. The fixture peer
uses one inherited channel to an unprivileged runner relay restricted to
GitHub. A kernel ingress guard rejects the physical shortcut; the client
verifies GitHub's certificate with the system trust store. The FPTN account
and upstream server are synthetic, not a production VPN provider.
"""

import argparse
from contextlib import ExitStack
import functools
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

fptn = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_fptn_policy.py"))))
https = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_warp_https.py"))))
gfvpn = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_gfvpn_https.py"))))
policy, lab, require = fptn.policy, fptn.lab, fptn.require
SCRIPT = str(Path(__file__).resolve())
TABLE = "ozero_fptn_https_lab"


def worker(action, *arguments):
    return [*policy.RUN, "-c",
            'import runpy,sys; runpy.run_path(sys.argv[1])[sys.argv[2]](*sys.argv[3:])',
            SCRIPT, action, *map(str, arguments)]


def delayed_egress(data_fd, gate_fd):
    require(os.geteuid() != 0, "Runner egress must be unprivileged")
    with https.inherited_channel(gate_fd) as gate:
        gate.settimeout(540)
        require(gate.recv(1) == b"G", "Missing FPTN HTTPS request")
    https.egress(data_fd)


def serve(descriptor, uid):
    """Bind inside the fixture peer and accept only traffic from its native FPTN TUN."""
    user = pwd.getpwuid(int(uid))
    with https.inherited_channel(descriptor) as channel, socket.socket() as listener:
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listener.bind((fptn.DESTINATION, 443))
        listener.listen(1)
        listener.settimeout(540)
        os.setgroups([])
        os.setgid(user.pw_gid)
        os.setuid(user.pw_uid)
        require(os.geteuid() != 0, "Relay privilege drop failed")
        print("ready", flush=True)
        connection, source = listener.accept()
        with connection:
            kind, _ = fptn.marker_source(source[0])
            require(kind == "fptn-tunnel", "HTTPS reached the fixture peer outside FPTN")
            channel.settimeout(15)
            address = b""
            while len(address) < 4:
                part = channel.recv(4 - len(address))
                require(part, "Missing runner egress address")
                address += part
            https.public_ipv4(socket.inet_ntoa(address))
            connection.settimeout(10)
            channel.sendall(b"H")
            https.bridge(connection, channel)
        print("relayed", flush=True)


def rules():
    return f'''table inet {TABLE} {{
 counter physical {{ }}
 counter tunnel {{ }}
 counter unexpected {{ }}
 chain input {{
  type filter hook input priority -9; policy accept;
  iifname "fptn0" ip saddr {fptn.SERVER_TUN_ADDRESS.network} ip daddr {fptn.DESTINATION} tcp dport 443 counter name tunnel accept
  iifname "lab1" ip daddr {fptn.DESTINATION} tcp dport 443 counter name physical drop
  ip daddr {fptn.DESTINATION} tcp dport 443 counter name unexpected drop
 }}
}}
'''


def counters(peer):
    document = json.loads(lab.command(*lab.netns(peer), "/usr/sbin/nft", "-j", "list", "table", "inet", TABLE))
    result = {}
    for item in document["nftables"]:
        if "counter" not in item:
            continue
        counter = item["counter"]
        name, packets = counter["name"], counter["packets"]
        require(counter["family"] == "inet" and counter["table"] == TABLE and
                name in {"physical", "tunnel", "unexpected"} and name not in result and
                type(packets) is int and packets >= 0, "Invalid FPTN HTTPS counter")
        result[name] = packets
    require(set(result) == {"physical", "tunnel", "unexpected"}, "Missing FPTN HTTPS counters")
    return result


def assert_direct_blocked(client, peer, user):
    before = counters(peer)
    subprocess.run(gfvpn.client_command(client, user, "direct_blocked", fptn.DESTINATION), check=True, timeout=8,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    after = counters(peer)
    require(after["physical"] > before["physical"], "Direct control did not hit physical drop rule")
    require(after["unexpected"] == 0, "Unexpected FPTN HTTPS ingress")


class HttpsProbe:
    def __init__(self, uid, client, peer, stack, channel, gate):
        self.client, self.peer = client, peer
        self.user = pwd.getpwuid(uid)
        self.gate = gate
        self.control = policy.LAB / "fptn-https-control"
        self.control.mkdir(mode=0o700)
        os.chown(self.control, self.user.pw_uid, self.user.pw_gid)
        lab.command(*lab.netns(peer), "/usr/sbin/nft", "-f", "-", data=rules())
        self.relay = subprocess.Popen(
            [*lab.netns(peer), *worker("serve", channel.fileno(), uid)], pass_fds=(channel.fileno(),),
            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
        )
        stack.callback(self.relay.stdout.close)
        stack.callback(lab.stop_process, self.relay)
        channel.close()
        require(select.select([self.relay.stdout], [], [], 10)[0] and self.relay.stdout.readline() == "ready\n",
                "FPTN HTTPS relay did not start")
        assert_direct_blocked(client, peer, self.user.pw_name)

    def __call__(self):
        deadline = time.monotonic() + 10
        ready = self.control / "ready"
        while not ready.exists():
            require(time.monotonic() < deadline, "FPTN HTTPS control was not ready")
            time.sleep(.1)
        require(ready.read_text(encoding="ascii") == "ready", "Invalid FPTN HTTPS control")
        route = json.loads(lab.deb.run_ip(self.client, "-j", "route", "get", fptn.DESTINATION,
                                          "uid", str(self.user.pw_uid)))
        require(len(route) == 1 and route[0]["dev"] == policy.TUN, "HTTPS route bypassed classifier TUN")
        before = counters(self.peer)
        self.gate.sendall(b"G")
        self.gate.close()
        subprocess.run(gfvpn.client_command(self.client, self.user.pw_name, "client_https", fptn.DESTINATION), check=True, timeout=30,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        require(self.relay.wait(timeout=10) == 0 and self.relay.stdout.readline() == "relayed\n",
                "FPTN HTTPS relay did not complete")
        after = counters(self.peer)
        require(after["tunnel"] > before["tunnel"] and after["unexpected"] == 0,
                "HTTPS did not enter through the native FPTN TUN")
        pending = self.control / "result.pending"
        pending.write_text("ok", encoding="ascii")
        pending.replace(self.control / "result")
        print("OZERO_INSTALLED_FPTN_NATIVE_TUN_FIXTURE_HTTPS_OK", flush=True)

    def finish(self):
        assert_direct_blocked(self.client, self.peer, self.user.pw_name)
        lab.command(*lab.netns(self.peer), "/usr/sbin/nft", "delete", "table", "inet", TABLE)


def isolated(uid, launcher, server, passwd, descriptors):
    require(len(descriptors) == len(lab.NS_TYPES) + 2, "Missing isolated HTTPS channels")
    with https.inherited_channel(descriptors[-2]) as channel, https.inherited_channel(descriptors[-1]) as gate:
        def prepare(owner, client, peer, stack):
            return HttpsProbe(owner, client, peer, stack, channel, gate)
        scenario = functools.partial(fptn.exercise, server=server, passwd=passwd, prepare_https=prepare)
        policy.isolated(uid, launcher, descriptors[:-2], scenario=scenario)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--owner-uid", type=int, required=True)
    parser.add_argument("--launcher", required=True)
    parser.add_argument("--server", required=True)
    parser.add_argument("--passwd", required=True)
    args = parser.parse_args()
    require(os.geteuid() == 0 and args.owner_uid > 0, "Requires root with an unprivileged caller")
    launcher, server, passwd = (Path(value).resolve(strict=True) for value in
                                 (args.launcher, args.server, args.passwd))
    require(launcher.name == "Ozero" and server.name == "fptn-server" and passwd.name == "fptn-passwd",
            "Expected installed application and pinned upstream fixture")
    user = pwd.getpwuid(args.owner_uid)
    with ExitStack() as stack:
        data_left, data_right = socket.socketpair()
        gate_left, gate_right = socket.socketpair()
        for channel in (data_left, data_right, gate_left, gate_right):
            stack.enter_context(channel)
        egress = subprocess.Popen(worker("delayed_egress", data_left.fileno(), gate_left.fileno()),
                                  pass_fds=(data_left.fileno(), gate_left.fileno()), user=user.pw_uid,
                                  group=user.pw_gid, extra_groups=[], stdin=subprocess.DEVNULL,
                                  env={"PATH": "/usr/bin:/bin", "LC_ALL": "C", "HOME": "/"})
        stack.callback(lab.stop_process, egress)
        data_left.close()
        gate_left.close()
        descriptors = []
        for kind in lab.NS_TYPES:
            descriptor = os.open("/proc/self/ns/" + kind, os.O_RDONLY)
            stack.callback(os.close, descriptor)
            descriptors.append(descriptor)
        child_fds = [*descriptors, data_right.fileno(), gate_right.fileno()]
        subprocess.run(
            ["/usr/bin/unshare", "--mount", "--net", "--pid", "--fork", "--kill-child", "--mount-proc",
             "--propagation", "private", "--", *policy.RUN, "-c",
             'import runpy,sys; runpy.run_path(sys.argv[1])["isolated"]('
             'int(sys.argv[2]),sys.argv[3],sys.argv[4],sys.argv[5],list(map(int,sys.argv[6:])))',
             SCRIPT, str(args.owner_uid), str(launcher), str(server), str(passwd), *map(str, child_fds)],
            check=True, pass_fds=child_fds, timeout=540,
            env={"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "LC_ALL": "C.UTF-8", "HOME": "/"},
        )
        data_right.close()
        gate_right.close()
        require(egress.wait(timeout=10) == 0, "Runner HTTPS egress failed")


if __name__ == "__main__":
    main()
