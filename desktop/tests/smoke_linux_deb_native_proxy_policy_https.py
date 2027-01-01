#!/usr/bin/env python3
"""Installed native proxy and policy TUN to GitHub through an isolated fixture peer.

Only the peer has an inherited, one-destination runner relay. The synthetic
Opera API and CONNECT proxy do not establish any claim about Opera's service.
The MASQUE CONNECT-IP peer is also a fixture, not Cloudflare.
"""

import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import pwd
import runpy
import socket
import subprocess
import sys
from types import SimpleNamespace

policy = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_policy.py"))))
https = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_warp_https.py"))))
opera = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_opera.py"))))
proxy = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_proxy_https.py"))))
singbox = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_singbox_https.py"))))
masque = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_masque.py"))))
gfvpn = singbox.gfvpn
lab, require = policy.lab, policy.require
SCRIPT = str(Path(__file__).resolve())
stage = "setup"


def worker(action, *args):
    return [*policy.RUN, "-c", 'import runpy,sys; runpy.run_path(sys.argv[1])[sys.argv[2]](*sys.argv[3:])',
            SCRIPT, action, *map(str, args)]


class HttpsProxy(opera.ProxyHandler):
    def handle(self):
        self.authorize()
        require(self.server.claim(), "Duplicate fixture HTTPS request")
        self.wfile.write(b"HTTP/1.1 200 Connection Established\r\n\r\n")
        self.wfile.flush()
        channel = self.server.channel
        channel.settimeout(15)
        proxy.read_egress_address(channel)
        channel.sendall(b"H")
        https.bridge(self.connection, channel)
        self.server.record("https-relayed")
        print("https-relayed", flush=True)


def serve_peer(descriptor, uid, directory, automatic):
    user = pwd.getpwuid(int(uid))
    with https.inherited_channel(descriptor) as channel, ExitStack() as stack:
        os.setgroups([])
        os.setgid(user.pw_gid)
        os.setuid(user.pw_uid)
        require(os.geteuid() != 0, "Opera fixture must be unprivileged")
        directory = Path(directory)
        ca, tls = opera.certificates(directory)
        api = stack.enter_context(opera.serving(opera.ApiHandler, tls, 443, lab.ENDPOINT))
        server = stack.enter_context(opera.serving(HttpsProxy, tls, 0, lab.ENDPOINT))
        server.target = policy.GF_DEST + ":443"
        server.channel = channel
        claimed = []

        def claim():
            with server.lock:
                if claimed:
                    return False
                claimed.append(True)
                return True

        server.claim = claim
        require(ca == directory / "ca.pem", "Unexpected fixture CA path")
        (directory / "port").write_text(str(server.server_address[1]), encoding="ascii")
        if automatic == "1":
            dead = stack.enter_context(socket.socket())
            dead.bind((lab.ENDPOINT, 0))
            (directory / "dead-port").write_text(str(dead.getsockname()[1]), encoding="ascii")
        print("ready", flush=True)
        require(sys.stdin.readline() == "stop\n", "Missing fixture stop")
        registrations = ["subscriber", "device"] * (2 if automatic == "1" else 1)
        require(api.events == registrations and server.events == ["connect", "https-relayed"],
                "Opera fixture did not observe the complete connection")
        require(not api.errors and not server.errors, "Opera fixture protocol failed")
        print("complete", flush=True)


def exec_masque(descriptor, uid, directory, executable, transport):
    user = pwd.getpwuid(int(uid))
    os.setgroups([])
    os.setgid(user.pw_gid)
    os.setuid(user.pw_uid)
    require(os.geteuid() != 0, "MASQUE fixture must be unprivileged")
    os.set_inheritable(int(descriptor), True)
    os.execve(executable, [executable, directory, transport], {
        "PATH": "/usr/bin:/bin", "HOME": user.pw_dir, "LANG": "C",
        "OZERO_MASQUE_HTTPS_FD": descriptor, "OZERO_MASQUE_POLICY_FIXTURE": "1",
    })


def start_native_fixture(stack, channel, peer, uid, fixture, engine, peer_path, transport, automatic, user):
    global stage
    stage = "fixture-start"
    fd = channel.fileno()
    events_path = fixture / "events.log"
    events = stack.enter_context(events_path.open("w", encoding="ascii"))
    if engine == "opera":
        peer_command = [*lab.netns(peer), *worker("serve_peer", fd, uid, fixture, "1" if automatic else "0")]
    else:
        require(transport in ("h2", "h3") and peer_path, "Invalid MASQUE fixture arguments")
        peer_command = [*lab.netns(peer), *worker("exec_masque", fd, uid, fixture, peer_path, transport)]
    peer_process = subprocess.Popen(peer_command, pass_fds=(fd,), stdin=subprocess.PIPE,
                                    stdout=events, stderr=subprocess.DEVNULL, text=True)
    stack.callback(peer_process.stdin.close)
    stack.callback(lab.stop_process, peer_process)
    channel.close()
    masque.wait_for(lambda: any(line == "ready" or line.startswith("READY ")
                                for line in masque.contents(events_path).splitlines()),
                    20, "fixture startup", [peer_process])
    if engine == "masque":
        lines = masque.contents(events_path).splitlines()
        port = int(next(line.split()[1] for line in lines if line.startswith("READY ")))
        require(0 < port < 65536, "Invalid MASQUE fixture port")
        (fixture / "port").write_text(str(port), encoding="ascii")
        (fixture / "transport").write_text(transport.upper(), encoding="ascii")
        os.chown(fixture / "port", user.pw_uid, user.pw_gid)
        os.chown(fixture / "transport", user.pw_uid, user.pw_gid)
    return peer_process, events_path


def run_native_application(stack, command, control, client, uid, gate, user, engine, transport, automatic,
                           handover, events_path, peer_process):
    global stage
    with (policy.LAB / "application.log").open("w+", encoding="utf-8") as output:
        app = subprocess.Popen(command, stdout=output, stderr=subprocess.STDOUT)
        stack.callback(lab.stop_process, app)
        gfvpn.wait_ready(control / "ready", app)
        stage = "route"
        route = json.loads(lab.deb.run_ip(client, "-j", "route", "get", policy.GF_DEST, "uid", str(uid)))
        require(len(route) == 1 and route[0]["dev"] == policy.TUN, "HTTPS bypassed native proxy policy TUN")
        before = proxy.tunnel_counters(lab, client, policy.TUN)
        gate.sendall(b"G")
        gate.close()
        stage = "https"
        subprocess.run(gfvpn.client_command(client, user.pw_name, "client_https", policy.GF_DEST),
                       check=True, timeout=30, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        relay_event = "https-relayed" if engine == "opera" else "HTTPS_RELAYED"
        masque.wait_for(lambda: relay_event in masque.contents(events_path).splitlines(),
                        10, "fixture HTTPS relay", [peer_process, app])
        after = proxy.tunnel_counters(lab, client, policy.TUN)
        require(all(right > left for left, right in zip(before, after)), "Policy TUN did not carry HTTPS")
        pending = control / "result.pending"
        pending.write_text("ok", encoding="ascii")
        pending.replace(control / "result")
        stage = "app-cleanup"
        require(app.wait(timeout=120) == 0, "Installed native proxy policy smoke failed")
        output.seek(0)
        lines = output.read().splitlines()
        if handover:
            handover.verify("\n".join(lines))
        label = ("OPERA_AUTO" if automatic else "OPERA") if engine == "opera" else "MASQUE_" + transport.upper()
        if automatic:
            require("OZERO_INSTALLED_OPERA_AUTO_RETRY_WINNER_OK" in lines,
                    "Missing native Opera retry and selected endpoint evidence")
        require("OZERO_INSTALLED_" + label + "_POLICY_TUN_CLEANUP_OK" in lines and
                "OZERO_INSTALLED_LINUX_POLICY_TUN_OK" in lines, "Missing installed native cleanup markers")
    return label


def exercise(uid, launcher, channel, gate, engine, peer_path, transport, handover_fixture=False, automatic=False):
    global stage
    stage = "topology"
    user = pwd.getpwuid(uid)
    client, peer = lab.create_pair()
    policy.LAB.mkdir()
    namespace = lab.command(*lab.netns(client), "/usr/bin/readlink", "/proc/self/ns/net")
    (policy.LAB / "client-netns").write_text(namespace)
    scenario = policy.installed_coverage.native_proxy_coverage_scenario(engine, transport, handover_fixture, automatic)
    environment = policy.isolated_native_workspace_environment(user, scenario)
    calls, state = policy.install_private_resolver()
    lab.command(*lab.netns(peer), "/usr/sbin/sysctl", "-q", "-w", "net.ipv4.ip_unprivileged_port_start=0")
    fixture = policy.LAB / "native-proxy"
    control = policy.LAB / "native-https-control"
    for directory in (fixture, control):
        directory.mkdir(mode=0o700)
        os.chown(directory, user.pw_uid, user.pw_gid)
    singbox.assert_direct_blocked(client, user.pw_name)
    with ExitStack() as stack:
        handover = None
        if handover_fixture:
            fixture_module = SimpleNamespace(**runpy.run_path(
                str(Path(__file__).with_name("smoke_linux_fixture_handover.py"))))
            handover = fixture_module.Fixture(stack, client, peer, uid, engine)
        peer_process, events_path = start_native_fixture(
            stack, channel, peer, uid, fixture, engine, peer_path, transport, automatic, user)
        policy.start_service(stack, client, user.pw_name, "stub", uid)
        policy.wait_ipv6_ready(client)
        stage = "app-start"
        command = [*lab.netns(client), "/usr/sbin/runuser", "-u", user.pw_name, "--", "/usr/bin/env",
                   "HOME=" + user.pw_dir, *environment, "OZERO_INSTALLED_POLICY_LAB=1",
                   "OZERO_INSTALLED_POLICY_NATIVE_HTTPS=1", "OZERO_INSTALLED_POLICY_NATIVE_ENGINE=" + engine,
                   "OZERO_INSTALLED_OPERA_AUTO_FIXTURE=" + ("1" if automatic else "0"),
                   *(handover.environment if handover else []),
                   "/usr/bin/xvfb-run", "-a", launcher,
                   "--linux-installed-vpn-smoke"]
        label = run_native_application(stack, command, control, client, uid, gate, user, engine, transport,
                                       automatic, handover, events_path, peer_process)
        peer_process.stdin.write("stop\n" if engine == "opera" else "quit\n")
        peer_process.stdin.flush()
        require(peer_process.wait(timeout=15) == 0, "Fixture did not retire cleanly")
        lines = masque.contents(events_path).splitlines()
        if engine == "opera":
            require(lines == ["ready", "https-relayed", "complete"], "Unexpected Opera fixture events")
        else:
            require(lines.count("CONNECT") == 1 and lines.count("HTTPS_RELAYED") == 1 and
                    not any(line.startswith("ERROR ") for line in lines), "Unexpected MASQUE fixture events")
        stage = "cleanup"
        policy.verify_cleanup(client, calls, state)
        policy.verify_native_workspaces_retired()
        stage = "direct-after"
        singbox.assert_direct_blocked(client, user.pw_name)
    if scenario in policy.installed_coverage.MASQUE_RECEIPT_TRANSPORTS:
        # The peer ran only the requested protocol and its CONNECT/HTTPS relay
        # and all installed policy cleanup assertions succeeded above.
        print(policy.installed_coverage.MASQUE_TRANSPORT_MARKER + transport.upper(), flush=True)
    print("OZERO_INSTALLED_" + label + "_POLICY_TUN_FIXTURE_HTTPS_OK", flush=True)


def isolated(uid, launcher, engine, peer_path, transport, handover_fixture, automatic, descriptors):
    require(len(descriptors) == len(lab.NS_TYPES) + 2, "Missing isolated HTTPS channels")
    with https.inherited_channel(descriptors[-2]) as channel, https.inherited_channel(descriptors[-1]) as gate:
        try:
            policy.isolated(uid, launcher, descriptors[:-2],
                            scenario=lambda owner, app: exercise(owner, app, channel, gate, engine, peer_path, transport,
                                                                handover_fixture == "1", automatic == "1"))
        except Exception:
            print("OZERO_NATIVE_PROXY_POLICY_FIXTURE_FAILED stage=" + stage, flush=True)
            sys.exit(1)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--owner-uid", type=int, required=True)
    parser.add_argument("--launcher", required=True)
    parser.add_argument("--engine", choices=("opera", "masque"), required=True)
    parser.add_argument("--peer", default="")
    parser.add_argument("--transport", choices=("h2", "h3"))
    parser.add_argument("--handover-fixture", action="store_true")
    parser.add_argument("--opera-auto", action="store_true")
    args = parser.parse_args()
    launcher = Path(args.launcher).resolve(strict=True)
    require(launcher.name == "Ozero", "Expected installed Ozero launcher")
    require((args.engine == "opera" and not args.peer and args.transport is None) or
            (args.engine == "masque" and args.peer and args.transport), "Invalid native fixture selection")
    require(not args.opera_auto or args.engine == "opera", "Automatic selection requires Opera")
    peer_path = str(Path(args.peer).resolve(strict=True)) if args.peer else ""
    proxy.launch_delayed(args.owner_uid, SCRIPT, launcher, args.engine, peer_path, args.transport or "",
                         "1" if args.handover_fixture else "0", "1" if args.opera_auto else "0")


if __name__ == "__main__":
    main()
