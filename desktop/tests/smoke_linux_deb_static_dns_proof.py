#!/usr/bin/env python3
"""Installed policy DNS DNAT proof in a private, non-resolved namespace."""

import argparse
from contextlib import ExitStack
import ipaddress
import os
from pathlib import Path
import pwd
import runpy
import socket
import struct
import subprocess
import sys
from types import SimpleNamespace

policy = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name('smoke_linux_deb_policy.py'))))
https = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name('smoke_linux_deb_gfvpn_https.py'))))
lab, require = policy.lab, policy.require
SCRIPT = str(Path(__file__).resolve())
NAME_SERVER = '192.0.2.2'
QUESTION = b'\x05ozero\x04test\x00\x00\x01\x00\x01'
stage = 'setup'


def worker(action):
    return [*policy.RUN, '-c', 'import runpy,sys; runpy.run_path(sys.argv[1])[sys.argv[2]]()', SCRIPT, action]


def query(bound=False):
    require(os.geteuid() != 0, 'DNS probe must be unprivileged')
    packet = struct.pack('!6H', 0x3412, 0x0100, 1, 0, 0, 0) + QUESTION
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as stream:
        stream.settimeout(3)
        if bound:
            stream.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, b'ozero-sbox\0')
            stream.bind(('10.89.0.1', 0))
        stream.connect((NAME_SERVER, 53))
        stream.send(packet)
        answer = stream.recv(4096)
    require(len(answer) >= 12 + len(QUESTION) + 16, 'DNS response was incomplete')
    transaction, flags, questions, answers, _, _ = struct.unpack_from('!6H', answer)
    require(transaction == 0x3412 and flags & 0x8000 and not flags & 0x000f and
            questions == 1 and answers == 1 and answer[12:12 + len(QUESTION)] == QUESTION,
            'Unexpected DNS response')
    offset = 12 + len(QUESTION)
    require(answer[offset:offset + 2] == b'\xc0\x0c', 'Unexpected DNS answer name')
    kind, cls, _, size = struct.unpack_from('!HHIH', answer, offset + 2)
    require((kind, cls, size) == (1, 1, 4), 'Unexpected DNS answer type')
    address = ipaddress.ip_address(answer[offset + 12:offset + 16])
    require(address in ipaddress.ip_network('198.18.0.0/15'), 'DNS did not return the policy FakeIP')


def direct_blocked():
    try:
        query()
    except (OSError, RuntimeError):
        return
    raise RuntimeError('DNS unexpectedly succeeded without the installed guard')


def unbound_query():
    query()


def bound_query():
    query(bound=True)


def run_client(namespace, user, action):
    subprocess.run([*lab.netns(namespace), '/usr/sbin/runuser', '-u', user, '--', *worker(action)],
                   check=True, timeout=8, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def exercise(uid, launcher):
    global stage
    stage = 'topology'
    user = pwd.getpwuid(uid)
    client, peer = lab.create_pair()
    policy.LAB.mkdir()
    namespace = lab.command(*lab.netns(client), '/usr/bin/readlink', '/proc/self/ns/net')
    (policy.LAB / 'client-netns').write_text(namespace)
    environment = policy.isolated_native_workspace_environment(user, 'static-dns-proof')
    _, state = policy.install_private_resolver()
    targets = ((Path('/etc/resolv.conf').resolve(), 'nameserver 192.0.2.2\n'),
               (Path('/etc/nsswitch.conf'), 'passwd: files\ngroup: files\nshadow: files\nhosts: files dns\n'),
               (Path('/etc/hosts'), '127.0.0.1 localhost\n'))
    for index, (target, content) in enumerate(targets):
        fixture = policy.LAB / ('static-config-' + str(index))
        fixture.write_text(content, encoding='ascii')
        lab.command('/usr/bin/mount', '--bind', str(fixture), str(target))
    helper = SimpleNamespace(**runpy.run_path(lab.deb.HELPER))
    require(helper.warp_dns_backend() == 'nftables', 'Expected the nft DNS backend')
    control = policy.LAB / 'static-dns-control'
    control.mkdir(mode=0o700)
    os.chown(control, user.pw_uid, user.pw_gid)
    run_client(client, user.pw_name, 'direct_blocked')
    with ExitStack() as stack:
        stage = 'peer'
        policy.start_service(stack, peer, user.pw_name, 'gf_primary_peer', uid)
        policy.wait_ipv6_ready(client)
        command = [*lab.netns(client), '/usr/sbin/runuser', '-u', user.pw_name, '--', '/usr/bin/env',
                   'HOME=' + user.pw_dir, *environment, 'OZERO_INSTALLED_POLICY_LAB=1',
                   'OZERO_INSTALLED_STATIC_DNS_PROOF_LAB=1', '/usr/bin/xvfb-run', '-a', launcher,
                   '--linux-installed-vpn-smoke']
        with (policy.LAB / 'static-dns-application.log').open('w+', encoding='utf-8') as log:
            stage = 'app-and-owner'
            app = subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT)
            stack.callback(lab.stop_process, app)
            https.wait_ready(control / 'ready', app)
            stage = 'ordinary-dns'
            run_client(client, user.pw_name, 'unbound_query')
            stage = 'bound-dns'
            run_client(client, user.pw_name, 'bound_query')
            pending = control / 'result.pending'
            pending.write_text('ok', encoding='ascii')
            pending.replace(control / 'result')
            stage = 'app-cleanup'
            require(app.wait(timeout=120) == 0, 'Installed static DNS proof failed')
            log.seek(0)
            lines = log.read().splitlines()
            require('OZERO_INSTALLED_STATIC_DNS_PROOF_CLEANUP_OK' in lines and
                    'OZERO_INSTALLED_LINUX_POLICY_TUN_OK' in lines, 'Missing static DNS cleanup assertion')
        stage = 'lease-cleanup'
        lab.deb.assert_interface_absent(client, policy.TUN)
        lab.deb.assert_network_state(client, clean=True)
        require(not state.exists() and not list(lab.deb.STATE_DIRECTORY.glob('*.json')),
                'DNS proof left a resolver or helper lease')
        table = subprocess.run([*lab.netns(client), '/usr/sbin/nft', 'list', 'table', 'inet', helper.NFT_DNS_TABLE],
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=10)
        require(table.returncode == 1 and not table.stdout.strip() and
                'No such file or directory' in table.stderr, 'The DNS guard survived cleanup')
        policy.verify_native_workspaces_retired()
        stage = 'direct-after'
        run_client(client, user.pw_name, 'direct_blocked')
    print('OZERO_INSTALLED_STATIC_DNS_DNAT_PROOF_OK', flush=True)


def isolated(uid, launcher, descriptors):
    try:
        policy.isolated(uid, launcher, descriptors, scenario=exercise)
    except Exception:
        print('OZERO_INSTALLED_STATIC_DNS_DNAT_PROOF_FAILED stage=' + stage, flush=True)
        sys.exit(1)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--owner-uid', type=int, required=True)
    parser.add_argument('--launcher', required=True)
    args = parser.parse_args()
    launcher = Path(args.launcher).resolve(strict=True)
    require(launcher.name == 'Ozero', 'Expected installed Ozero launcher')
    require(os.geteuid() == 0 and args.owner_uid > 0, 'Expected root and an unprivileged owner')
    with ExitStack() as stack:
        descriptors = [os.open('/proc/self/ns/' + kind, os.O_RDONLY) for kind in lab.NS_TYPES]
        for descriptor in descriptors:
            stack.callback(os.close, descriptor)
        subprocess.run(['/usr/bin/unshare', '--mount', '--net', '--pid', '--fork', '--kill-child', '--mount-proc',
                        '--propagation', 'private', '--', *policy.RUN, '-c',
                        'import runpy,sys; runpy.run_path(sys.argv[1])["isolated"]('
                        'int(sys.argv[2]),sys.argv[3],list(map(int,sys.argv[4:])))',
                        SCRIPT, str(args.owner_uid), str(launcher), *map(str, descriptors)],
                       pass_fds=descriptors, check=True, timeout=350,
                       env={'PATH': '/usr/sbin:/usr/bin:/sbin:/bin', 'LC_ALL': 'C.UTF-8', 'HOME': '/',
                            **policy.coverage_child_environment()})


if __name__ == '__main__':
    main()
