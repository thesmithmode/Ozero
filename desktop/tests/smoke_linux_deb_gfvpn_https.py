#!/usr/bin/env python3
"""Verify external HTTPS through the installed gfVPN policy TUN and VLESS peer.

The client has no route to the Internet. A one-destination unprivileged runner
relay is connected to the isolated peer by an inherited Unix socket. The public
certificate is verified by the client; no user profile or credential is used.
"""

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
from typing import NamedTuple

policy = SimpleNamespace(**runpy.run_path(
    str(Path(__file__).with_name('smoke_linux_deb_policy.py'))))
https = SimpleNamespace(**runpy.run_path(
    str(Path(__file__).with_name('smoke_linux_deb_warp_https.py'))))
proxy_https = SimpleNamespace(**runpy.run_path(
    str(Path(__file__).with_name('smoke_linux_deb_proxy_https.py'))))
lab = policy.lab
require = policy.require
SCRIPT = str(Path(__file__).resolve())
RUN = ('/usr/bin/python3', '-I', '-B')
stage = 'setup'


def worker(action, *args):
    return [*RUN, '-c',
            'import runpy,sys; runpy.run_path(sys.argv[1])[sys.argv[2]](*sys.argv[3:])',
            SCRIPT, action, *map(str, args)]


def serve(descriptor, uid):
    """Only a local Xray connection can reach this peer-side listener."""
    user = pwd.getpwuid(int(uid))
    with https.inherited_channel(descriptor) as channel, socket.socket() as listener:
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, b'lo\0')
        listener.bind((policy.GF_DEST, 443))
        listener.listen(1)
        listener.settimeout(160)
        os.setgroups([])
        os.setgid(user.pw_gid)
        os.setuid(user.pw_uid)
        require(os.geteuid() != 0, 'Relay privilege drop failed')
        print('ready', flush=True)
        connection, source = listener.accept()
        channel.settimeout(10)
        with connection:
            require(source[0] in ('127.0.0.1', policy.GF_DEST), 'Unexpected relay source')
            print('accepted', flush=True)
            connection.settimeout(10)
            channel.sendall(b'H')
            https.bridge(connection, channel)
        print('relayed', flush=True)


def direct_blocked(address=policy.GF_DEST):
    # nftables on the peer drops direct lab0 -> lab1 traffic independently
    # of the relay's response. This assertion also covers accidental bypass.
    with socket.socket() as connection:
        connection.settimeout(2)
        require(connection.connect_ex((address, 443)) != 0, 'Direct HTTPS was reachable')


def client_https(address=policy.GF_DEST):
    https.check_https(address, progress=lambda current: print(current, flush=True))


def dropped_packets(peer):
    output = lab.command(*lab.netns(peer), '/usr/sbin/nft', '-j', 'list', 'chain',
                         'inet', 'ozero_https_lab', 'input')
    document = json.loads(output)
    counters = [expression['counter']['packets']
                for item in document['nftables'] if 'rule' in item
                for expression in item['rule']['expr'] if isinstance(expression.get('counter'), dict)]
    require(len(counters) == 1, 'Missing direct-bypass drop counter')
    return counters[0]


def fixture_peer_packets(peer):
    output = lab.command(*lab.netns(peer), '/usr/sbin/nft', '-j', 'list', 'chain',
                         'inet', 'ozero_vmess_fixture', 'input')
    entries = json.loads(output)['nftables']
    counters = [expr['counter']['packets'] for item in entries if 'rule' in item
                for expr in item['rule']['expr'] if isinstance(expr.get('counter'), dict)]
    require(len(counters) == 1 and type(counters[0]) is int, 'Missing fixture transport counter')
    return counters[0]


def assert_direct_blocked(client, peer, user):
    before = dropped_packets(peer)
    subprocess.run(client_command(client, user, 'direct_blocked'), check=True,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=6)
    require(dropped_packets(peer) > before, 'Direct path did not hit the bypass drop rule')


def client_command(client, user, action, *arguments):
    return [*lab.netns(client), '/usr/sbin/runuser', '-u', user, '--', *worker(action, *arguments)]


def wait_ready(path, process):
    deadline = time.monotonic() + 120
    while True:
        if path.exists() and path.read_text(encoding='ascii') == 'ready':
            return
        require(process.poll() is None, 'Installed policy smoke exited before HTTPS')
        require(time.monotonic() < deadline, 'Installed policy smoke did not become ready')
        time.sleep(.1)


def prepare_vmess_tls(user):
    """Create an ephemeral peer CA inside the private mount namespace only."""
    directory = policy.LAB / 'vmess-fixture'
    directory.mkdir(mode=0o755)

    def openssl(*args):
        subprocess.run(['/usr/bin/openssl', *args], cwd=directory, check=True, timeout=20,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    openssl('req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:prime256v1', '-nodes',
            '-keyout', 'ca-key.pem', '-out', 'ca.pem', '-days', '2', '-subj', '/CN=Fixture CA',
            '-addext', 'basicConstraints=critical,CA:TRUE', '-addext', 'keyUsage=critical,keyCertSign,cRLSign')
    openssl('req', '-new', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:prime256v1', '-nodes',
            '-keyout', 'leaf-key.pem', '-out', 'leaf.csr', '-subj', '/CN=tls.fixture.test')
    (directory / 'leaf.ext').write_text('subjectAltName=DNS:tls.fixture.test\nextendedKeyUsage=serverAuth\n')
    openssl('x509', '-req', '-in', 'leaf.csr', '-CA', 'ca.pem', '-CAkey', 'ca-key.pem', '-CAcreateserial',
            '-out', 'leaf.pem', '-days', '2', '-extfile', 'leaf.ext')
    os.chown(directory / 'leaf-key.pem', user.pw_uid, user.pw_gid)
    (directory / 'leaf-key.pem').chmod(0o600)
    (directory / 'ca.pem').chmod(0o644)
    (directory / 'leaf.pem').chmod(0o644)
    return directory


class FixtureMode(NamedTuple):
    vmess: bool
    handover: bool
    single_vmess: bool
    single_trojan: bool
    single_hysteria: bool

    @property
    def single(self):
        return self.single_vmess or self.single_trojan or self.single_hysteria

    @property
    def tls(self):
        return self.vmess or self.single_trojan or self.single_hysteria


def install_https_peer_rules(peer, mode):
    # The only physical path from the client to the peer cannot reach HTTPS.
    # The VLESS peer's loopback outbound remains allowed.
    rules = ('add table inet ozero_https_lab\n'
             'add chain inet ozero_https_lab input { type filter hook input priority 0; policy accept; }\n'
             f'add rule inet ozero_https_lab input iifname "lab1" ip daddr {policy.GF_DEST} tcp dport 443 counter drop\n')
    subprocess.run([*lab.netns(peer), '/usr/sbin/nft', '-f', '-'], input=rules, text=True,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True, timeout=10)
    if mode.tls:
        fixture_port = 1086 if mode.single_hysteria else 1085 if mode.single_trojan else 1084
        fixture_protocol = "udp" if mode.single_hysteria else "tcp"
        fixture_rules = ('add table inet ozero_vmess_fixture\n'
                         'add chain inet ozero_vmess_fixture input { type filter hook input priority 1; }\n'
                         f'add rule inet ozero_vmess_fixture input iifname "lab1" '
                         f'ip daddr {policy.GF_PEER} {fixture_protocol} dport {fixture_port} counter\n')
        subprocess.run([*lab.netns(peer), '/usr/sbin/nft', '-f', '-'], input=fixture_rules, text=True,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True, timeout=10)


def start_policy_peers(stack, client, peer, uid, user, mode, fixture_uuid):
    upstream = None if mode.single else policy.start_service(stack, peer, user.pw_name, 'gf_primary_peer', uid)
    marker_action = 'gf_single_marker_peer' if mode.single else 'gf_marker_peer'
    marker = policy.start_service(stack, peer, user.pw_name, marker_action, uid)
    handover = None
    if mode.handover:
        fixture = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name('smoke_linux_fixture_handover.py'))))
        handover = fixture.Fixture(stack, client, peer, uid, 'gfvpn')
    tls_dir = prepare_vmess_tls(user) if mode.tls else None
    if mode.single_hysteria:
        engine_peer = policy.start_gf_hysteria_peer(stack, peer, user, tls_dir)
    else:
        engine_peer = policy.start_gf_xray_peer(
            stack, peer, user, fixture_uuid=fixture_uuid, allow_https=True,
            vmess_tls=tls_dir if mode.vmess else None, trojan_tls=tls_dir if mode.single_trojan else None,
        )
    policy.start_service(stack, client, user.pw_name, 'stub', uid)
    policy.wait_ipv6_ready(client)
    return upstream, marker, engine_peer, handover


def start_https_relay(stack, peer, uid, channel):
    # The first four bytes carry the public address to the WARP lab. Here
    # the namespace uses a fixed virtual destination, but the runner still
    # connects only to this checked github.com address.
    channel.settimeout(15)
    data = b''
    while len(data) < 4:
        part = channel.recv(4 - len(data))
        require(part, 'Missing runner egress address')
        data += part
    https.public_ipv4(socket.inet_ntoa(data))
    relay = subprocess.Popen([*lab.netns(peer), *worker('serve', channel.fileno(), uid)],
                             pass_fds=(channel.fileno(),), stdin=subprocess.DEVNULL,
                             stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
    stack.callback(relay.stdout.close)
    stack.callback(lab.stop_process, relay)
    channel.close()
    require(select.select([relay.stdout], [], [], 10)[0] and relay.stdout.readline() == 'ready\n',
            'HTTPS relay not ready')
    return relay


def request_https(client, user, relay):
    global stage
    result = subprocess.run(client_command(client, user, 'client_https'), check=False,
                            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=30)
    progress = result.stdout.splitlines()
    if progress and progress[-1] in ('connect', 'tls', 'http'):
        stage = 'https-' + progress[-1]
    if result.returncode != 0:
        relay_state = 'accepted' if select.select([relay.stdout], [], [], 0)[0] and (
            relay.stdout.readline() == 'accepted\n') else 'not-accepted'
        print('OZERO_GFVPN_HTTPS_RELAY=' + relay_state, flush=True)
    require(result.returncode == 0, 'HTTPS client failed')


def verify_https_transfer(client, peer, uid, user, relay, tls_fixture):
    global stage
    stage = 'route'
    route = json.loads(lab.deb.run_ip(client, '-j', 'route', 'get', policy.GF_DEST, 'uid', str(uid)))
    require(len(route) == 1 and route[0]['dev'] == policy.TUN, 'HTTPS route bypassed policy TUN')
    stage = 'https-connect'
    counters_before = proxy_https.tunnel_counters(lab, client, policy.TUN)
    fixture_before = fixture_peer_packets(peer) if tls_fixture else None
    request_https(client, user, relay)
    stage = 'https-tun-counters'
    counters_after = proxy_https.tunnel_counters(lab, client, policy.TUN)
    require(all(after > before for before, after in zip(counters_before, counters_after)),
            'HTTPS did not transfer both ways through the policy TUN')
    if tls_fixture:
        require(fixture_peer_packets(peer) > fixture_before, 'Fixture transport did not carry HTTPS traffic')
    stage = 'https-relay'
    require(relay.wait(timeout=10) == 0 and relay.stdout.read().splitlines() == ['accepted', 'relayed'],
            'HTTPS relay did not complete')


def verify_policy_log(lines, mode, handover):
    if handover:
        handover.verify('\n'.join(lines))
    if mode.single:
        transport = 'HYSTERIA2' if mode.single_hysteria else 'TROJAN' if mode.single_trojan else 'VMESS'
        expected = ('OZERO_INSTALLED_LINUX_POLICY_TUN_OK',
                    'OZERO_GFVPN_SINGLE_' + transport + '_FIXTURE_TRAFFIC_OK',
                    'OZERO_GFVPN_SINGLE_' + transport + '_FIXTURE_CLEANUP_OK')
    else:
        if mode.vmess:
            require('OZERO_GFVPN_VMESS_WS_TLS_FIXTURE_OK' in lines, 'Missing VMess fixture assertion')
        expected = ('OZERO_INSTALLED_LINUX_POLICY_TUN_OK', 'OZERO_GFVPN_SECONDARY_TRAFFIC_OK',
                    'OZERO_GFVPN_SECONDARY_CLEANUP_OK', 'OZERO_SINGBOX_AUTOMATIC_EGRESS_OK',
                    'OZERO_POLICY_PROCESS_ENGINE_PRECEDENCE_OK')
    for item in expected:
        require(item in lines, 'Missing installed policy assertion')


def verify_policy_application(stack, client, peer, uid, user, relay, launcher, mode, handover, runtime_environment):
    global stage
    stage = 'start'
    control = policy.LAB / 'https-control'
    output = policy.LAB / 'application.log'
    with output.open('w+', encoding='utf-8') as log:
        command = [*lab.netns(client), '/usr/sbin/runuser', '-u', user, '--', '/usr/bin/env',
                   'HOME=' + str(policy.LAB / 'home'), *runtime_environment, 'OZERO_INSTALLED_POLICY_LAB=1',
                   'OZERO_INSTALLED_POLICY_GFVPN_SECONDARY=1', 'OZERO_INSTALLED_GFVPN_HTTPS_LAB=1',
                   'OZERO_INSTALLED_GFVPN_VMESS_FIXTURE=' + ('1' if mode.vmess else '0'),
                   'OZERO_INSTALLED_GFVPN_SINGLE=' + ('1' if mode.single else '0'),
                   'OZERO_INSTALLED_GFVPN_TROJAN_FIXTURE=' + ('1' if mode.single_trojan else '0'),
                   'OZERO_INSTALLED_GFVPN_HYSTERIA_FIXTURE=' + ('1' if mode.single_hysteria else '0'),
                   *(handover.environment if handover else []),
                   '/usr/bin/xvfb-run', '-a', launcher, '--linux-installed-vpn-smoke']
        app = subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT)
        stack.callback(lab.stop_process, app)
        wait_ready(control / 'ready', app)
        verify_https_transfer(client, peer, uid, user, relay, mode.tls)
        pending = control / 'result.pending'
        pending.write_text('ok', encoding='ascii')
        pending.replace(control / 'result')
        stage = 'app-cleanup'
        require(app.wait(timeout=120) == 0, 'Installed policy smoke failed')
        log.seek(0)
        verify_policy_log(log.read().splitlines(), mode, handover)


def verify_policy_peers(upstream, marker, engine_peer, single):
    require(marker.wait(timeout=5) == 0, 'gfVPN marker peer did not complete')
    if upstream is not None:
        require(upstream.wait(timeout=5) == 0, 'Primary policy peer did not complete')
    markers = marker.stdout.read().splitlines()
    if single:
        require(markers == ['marker', 'marker'], 'The single transport peer missed readiness or policy traffic')
    else:
        require(markers[:2] == ['marker', 'marker'] and markers.count('marker') == 2
                and 'auto-probe' in markers and 'auto-data' in markers,
                'The VLESS peer did not observe the existing policy and Auto probes')
    require(engine_peer.poll() is None, 'Fixture transport peer exited unexpectedly')


def exercise(uid, launcher, channel, vmess_fixture=False, handover_fixture=False, single_vmess=False,
             single_trojan=False, single_hysteria=False):
    global stage
    user = pwd.getpwuid(uid)
    mode = FixtureMode(vmess_fixture, handover_fixture, single_vmess, single_trojan, single_hysteria)
    stage = 'topology'
    client, peer = lab.create_pair()
    policy.LAB.mkdir()
    fixture_uuid = policy.create_gf_fixture_identity(user)
    namespace = lab.command(*lab.netns(client), '/usr/bin/readlink', '/proc/self/ns/net')
    (policy.LAB / 'client-netns').write_text(namespace)
    scenario = policy.installed_coverage.gfvpn_coverage_scenario(
        mode.vmess, mode.handover, mode.single_vmess, mode.single_trojan, mode.single_hysteria)
    runtime_environment = policy.isolated_native_workspace_environment(user, scenario)
    calls, state = policy.install_private_resolver()
    policy.configure_direct_peer(client, peer)
    lab.deb.run_ip(peer, 'address', 'add', policy.GF_DEST + '/32', 'dev', 'lo')
    lab.deb.run_ip(peer, 'address', 'add', policy.GF_PEER + '/32', 'dev', 'lab1')
    install_https_peer_rules(peer, mode)
    for directory in (policy.LAB / 'https-control', policy.LAB / 'home'):
        directory.mkdir(mode=0o700)
        os.chown(directory, user.pw_uid, user.pw_gid)
    with ExitStack() as stack:
        stage = 'peer'
        upstream, marker, engine_peer, handover = start_policy_peers(
            stack, client, peer, uid, user, mode, fixture_uuid)
        relay = start_https_relay(stack, peer, uid, channel)
        stage = 'direct-before'
        assert_direct_blocked(client, peer, user.pw_name)
        verify_policy_application(
            stack, client, peer, uid, user.pw_name, relay, launcher, mode, handover, runtime_environment,
        )
        verify_policy_peers(upstream, marker, engine_peer, mode.single)
        stage = 'cleanup'
        policy.verify_cleanup(client, calls, state)
        policy.verify_native_workspaces_retired()
        stage = 'direct-after'
        assert_direct_blocked(client, peer, user.pw_name)
    print('OZERO_GFVPN_SINGLE_HYSTERIA2_HTTPS_FIXTURE_OK' if single_hysteria else
          'OZERO_GFVPN_SINGLE_TROJAN_HTTPS_FIXTURE_OK' if single_trojan else
          'OZERO_GFVPN_SINGLE_VMESS_HTTPS_FIXTURE_OK' if single_vmess else
          'OZERO_GFVPN_HTTPS_TUN_VMESS_WS_TLS_FIXTURE_OK' if vmess_fixture else
          'OZERO_GFVPN_HTTPS_TUN_VLESS_OK', flush=True)


def isolated(uid, descriptors, launcher, vmess_fixture=False, handover_fixture=False, single_vmess=False,
             single_trojan=False, single_hysteria=False):
    global stage
    require(len(descriptors) == len(lab.NS_TYPES) + 1, 'Missing isolated HTTPS channel')
    channel = https.inherited_channel(descriptors[-1])
    try:
        policy.isolated(
            uid, launcher, descriptors[:-1],
            scenario=lambda owner, app: exercise(owner, app, channel, vmess_fixture, handover_fixture,
                                                 single_vmess, single_trojan, single_hysteria),
        )
    except Exception:
        print('OZERO_GFVPN_HTTPS_FAILED stage=' + stage, flush=True)
        sys.exit(1)
    finally:
        channel.close()


def main():
    global stage
    parser = argparse.ArgumentParser()
    parser.add_argument('--owner-uid', type=int, required=True)
    parser.add_argument('--launcher', required=True)
    parser.add_argument('--vmess-fixture', action='store_true')
    parser.add_argument('--handover-fixture', action='store_true')
    parser.add_argument('--single-vmess', action='store_true')
    parser.add_argument('--single-trojan', action='store_true')
    parser.add_argument('--single-hysteria', action='store_true')
    args = parser.parse_args()
    require(sum((args.single_trojan, args.single_hysteria, args.single_vmess)) <= 1,
            'Conflicting fixture transports')
    require(not args.vmess_fixture or not (args.single_trojan or args.single_hysteria),
            'Conflicting fixture transports')
    require(os.geteuid() == 0 and args.owner_uid > 0, 'Expected root and a non-root owner')
    require(Path(args.launcher).is_absolute() and Path(args.launcher).name == 'Ozero', 'Invalid launcher')
    user = pwd.getpwuid(args.owner_uid)
    with ExitStack() as stack:
        left, right = socket.socketpair()
        stack.enter_context(left)
        stack.enter_context(right)
        stage = 'egress'
        egress = subprocess.Popen(https.worker('egress', left.fileno()), pass_fds=(left.fileno(),),
                                  user=user.pw_uid, group=user.pw_gid, extra_groups=[],
                                  env={'PATH': '/usr/bin:/bin', 'LC_ALL': 'C', 'HOME': '/'},
                                  stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        stack.callback(lab.stop_process, egress)
        left.close()
        fds = []
        for kind in lab.NS_TYPES:
            fd = os.open('/proc/self/ns/' + kind, os.O_RDONLY)
            stack.callback(os.close, fd)
            fds.append(fd)
        child_fds = [*fds, right.fileno()]
        stage = 'isolation'
        subprocess.run(['/usr/bin/unshare', '--mount', '--net', '--pid', '--fork', '--kill-child',
                        '--mount-proc', '--propagation', 'private', '--', *RUN, '-c',
                        'import runpy,sys; runpy.run_path(sys.argv[1])["isolated"]('
                        'int(sys.argv[2]),list(map(int,sys.argv[9:])),sys.argv[3],sys.argv[4]=="1",'
                        'sys.argv[5]=="1",sys.argv[6]=="1",sys.argv[7]=="1",sys.argv[8]=="1")',
                        SCRIPT, str(args.owner_uid), args.launcher, '1' if args.vmess_fixture or args.single_vmess else '0',
                        '1' if args.handover_fixture else '0', '1' if args.single_vmess else '0',
                        '1' if args.single_trojan else '0', '1' if args.single_hysteria else '0',
                        *map(str, child_fds)],
                       pass_fds=child_fds, check=True, timeout=260, stderr=subprocess.DEVNULL,
                       env={'PATH': '/usr/sbin:/usr/bin:/sbin:/bin', 'LC_ALL': 'C.UTF-8', 'HOME': '/',
                            **policy.coverage_child_environment()})
        right.close()
        stage = 'egress-cleanup'
        require(egress.wait(timeout=10) == 0, 'Runner HTTPS egress failed')


if __name__ == '__main__':
    try:
        main()
    except Exception:
        print('OZERO_GFVPN_HTTPS_FAILED stage=' + stage, file=sys.stderr, flush=True)
        sys.exit(1)
