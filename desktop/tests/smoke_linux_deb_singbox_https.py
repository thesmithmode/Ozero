#!/usr/bin/env python3
"""Public HTTPS through installed sing-box policy TUN and a fixture SOCKS peer.

The isolated peer admits only the fixed synthetic destination and one inherited
channel to the unprivileged github.com:443 runner relay. The client verifies
GitHub TLS using the system trust store. The SOCKS peer is a fixture, not an
external proxy service; the app's sing-box engine and policy TUN are real.
"""

import argparse
import functools
import json
import os
from pathlib import Path
import pwd
import runpy
import select
import subprocess
import tempfile
import threading
from types import SimpleNamespace

policy = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_policy.py"))))
https = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_warp_https.py"))))
gfvpn = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_gfvpn_https.py"))))
proxy_https = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_proxy_https.py"))))
lab, require = policy.lab, policy.require
SCRIPT = str(Path(__file__).resolve())


def worker(action, *arguments):
    return [*policy.RUN, "-c",
            'import runpy,sys; runpy.run_path(sys.argv[1])[sys.argv[2]](*sys.argv[3:])',
            SCRIPT, action, *map(str, arguments)]


def serve_peer(descriptor, uid):
    user = pwd.getpwuid(int(uid))
    with https.inherited_channel(descriptor) as channel:
        os.setgroups([])
        os.setgid(user.pw_gid)
        os.setuid(user.pw_uid)
        require(os.geteuid() != 0, "SOCKS fixture must be unprivileged")
        lock = threading.Lock()
        used = False

        def relay(connection):
            nonlocal used
            with lock:
                require(not used, "A second HTTPS relay was attempted")
                used = True
            channel.settimeout(15)
            proxy_https.read_egress_address(channel)
            channel.sendall(b"H")
            https.bridge(connection, channel)
            print("https-relayed", flush=True)

        policy.peer(https_relay=relay)


def assert_direct_blocked(client, user):
    result = subprocess.run([*lab.netns(client), lab.deb.IP, "-4", "route", "get", policy.GF_DEST],
                            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=10)
    require(result.returncode != 0, "Unexpected direct route to HTTPS fixture destination")
    subprocess.run(gfvpn.client_command(client, user, "direct_blocked", policy.GF_DEST),
                   check=True, timeout=8, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


class HttpsFixture:
    def __init__(self, uid, client, peer, stack, channel, gate, handover_fixture=False):
        self.client, self.peer, self.stack = client, peer, stack
        self.user = pwd.getpwuid(uid)
        self.channel, self.gate = channel, gate
        self.handover = None
        if handover_fixture:
            fixture = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_fixture_handover.py"))))
            self.handover = fixture.Fixture(stack, client, peer, uid, "singbox")
        self.control = policy.LAB / "singbox-https-control"
        self.control.mkdir(mode=0o700)
        os.chown(self.control, self.user.pw_uid, self.user.pw_gid)
        assert_direct_blocked(client, self.user.pw_name)

    def start_peer(self):
        fd = self.channel.fileno()
        self.upstream = subprocess.Popen([*lab.netns(self.peer), *worker("serve_peer", fd, self.user.pw_uid)],
                                         pass_fds=(fd,), stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                         stderr=subprocess.DEVNULL, text=True)
        self.stack.callback(self.upstream.stdout.close)
        self.stack.callback(lab.stop_process, self.upstream)
        self.channel.close()
        require(select.select([self.upstream.stdout], [], [], 10)[0] and self.upstream.stdout.readline() == "ready\n",
                "sing-box HTTPS SOCKS fixture did not start")
        return self.upstream

    def run_app(self, command):
        if self.handover:
            index = command.index("/usr/bin/xvfb-run")
            command[index:index] = self.handover.environment
        with tempfile.TemporaryFile(mode="w+t", encoding="utf-8") as output:
            process = subprocess.Popen(command, stdout=output, stderr=subprocess.STDOUT, text=True)
            try:
                gfvpn.wait_ready(self.control / "ready", process)
                route = json.loads(lab.deb.run_ip(self.client, "-j", "route", "get", policy.GF_DEST,
                                                  "uid", str(self.user.pw_uid)))
                require(len(route) == 1 and route[0]["dev"] == policy.TUN, "HTTPS bypassed sing-box policy TUN")
                tunnel_before = proxy_https.tunnel_counters(lab, self.client, policy.TUN)
                self.gate.sendall(b"G")
                self.gate.close()
                subprocess.run(gfvpn.client_command(self.client, self.user.pw_name, "client_https", policy.GF_DEST),
                               check=True, timeout=30, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                require(select.select([self.upstream.stdout], [], [], 10)[0] and
                        self.upstream.stdout.readline() == "https-relayed\n", "HTTPS did not pass through SOCKS peer")
                tunnel_after = proxy_https.tunnel_counters(lab, self.client, policy.TUN)
                require(all(after > before for before, after in zip(tunnel_before, tunnel_after)),
                        "HTTPS did not transfer bytes in both directions through the policy TUN")
                pending = self.control / "result.pending"
                pending.write_text("ok", encoding="ascii")
                pending.replace(self.control / "result")
                require(process.wait(timeout=220) == 0, "Installed sing-box policy smoke failed")
                output.seek(0)
                text = output.read()
                if self.handover:
                    self.handover.verify(text, echo=False)
                return subprocess.CompletedProcess(command, process.returncode, text)
            finally:
                lab.stop_process(process)

    def finish(self, upstream):
        require(not upstream.stdout.read().splitlines(), "Unexpected sing-box fixture relay event")
        assert_direct_blocked(self.client, self.user.pw_name)
        print("OZERO_INSTALLED_SINGBOX_POLICY_TUN_FIXTURE_HTTPS_OK", flush=True)


def isolated(uid, launcher, handover_fixture, descriptors):
    require(len(descriptors) == len(lab.NS_TYPES) + 2, "Missing isolated HTTPS channels")
    with https.inherited_channel(descriptors[-2]) as channel, https.inherited_channel(descriptors[-1]) as gate:
        def prepare(owner, client, peer, stack):
            return HttpsFixture(owner, client, peer, stack, channel, gate, handover_fixture == "1")
        coverage_scenario = "singbox-handover" if handover_fixture == "1" else "singbox-fixture"
        scenario = functools.partial(policy.exercise, prepare_https=prepare, coverage_scenario=coverage_scenario)
        policy.isolated(uid, launcher, descriptors[:-2], scenario=scenario)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--owner-uid", type=int, required=True)
    parser.add_argument("--launcher", required=True)
    parser.add_argument("--handover-fixture", action="store_true")
    args = parser.parse_args()
    launcher = Path(args.launcher).resolve(strict=True)
    require(launcher.name == "Ozero", "Expected installed Ozero launcher")
    proxy_https.launch_delayed(args.owner_uid, SCRIPT, launcher, "1" if args.handover_fixture else "0")


if __name__ == "__main__":
    main()
