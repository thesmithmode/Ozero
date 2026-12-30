#!/usr/bin/env python3
"""Installed WARP policy TUN and a private AWG peer carrying verified public HTTPS.

The AWG peer and its keys are synthetic; the only external channel is the
existing one-destination unprivileged GitHub relay.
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
from types import SimpleNamespace

policy = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name('smoke_linux_deb_policy.py'))))
warp = policy.lab
https = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name('smoke_linux_deb_warp_https.py'))))
proxy = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name('smoke_linux_deb_proxy_https.py'))))
gfvpn = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name('smoke_linux_deb_gfvpn_https.py'))))
singbox = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name('smoke_linux_deb_singbox_https.py'))))
require = policy.require
SCRIPT = str(Path(__file__).resolve())
DESTINATION = policy.GF_DEST
stage = 'setup'


def worker(action, *arguments):
    return [*policy.RUN, '-c', 'import runpy,sys; runpy.run_path(sys.argv[1])[sys.argv[2]](*sys.argv[3:])',
            SCRIPT, action, *map(str, arguments)]


def serve(descriptor, uid):
    user = pwd.getpwuid(int(uid))
    with https.inherited_channel(descriptor) as channel, socket.socket() as listener:
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, warp.PEER.encode() + b'\0')
        listener.bind((DESTINATION, 443))
        listener.listen(1)
        listener.settimeout(540)
        os.setgroups([])
        os.setgid(user.pw_gid)
        os.setuid(user.pw_uid)
        print('ready', flush=True)
        connection, source = listener.accept()
        with connection:
            require(source[0] == warp.CLIENT_IP, 'HTTPS bypassed the fixture WARP tunnel')
            proxy.read_egress_address(channel)
            channel.sendall(b'H')
            connection.settimeout(15)
            channel.settimeout(15)
            https.bridge(connection, channel)
        print('relayed', flush=True)


def owned_warp(uid, client, expected_public):
    helper = runpy.run_path(warp.deb.HELPER)
    states = [helper['read_state'](lease) for lease in helper['lease_files']()]
    parents = [state for state in states if state and state.get('mode') == 'warp'
               and state.get('phase') == 'active' and state.get('uid') == uid]
    classifiers = [state for state in states if state and state.get('mode') == 'singbox-tun'
                   and state.get('phase') == 'active' and state.get('uid') == uid]
    require(len(parents) == len(classifiers) == 1, 'Expected one active WARP and policy TUN lease')
    parent, classifier = parents[0], classifiers[0]
    require(helper['policy_parent_ids'](classifier) == [parent['uuid']], 'Policy TUN lost its WARP parent')
    interface = parent['interfaceName']
    links = json.loads(warp.deb.run_ip(client, '-j', 'link', 'show', 'dev', interface))
    require(len(links) == 1 and links[0]['ifindex'] == parent['linkIndex'], 'WARP interface identity changed')
    require(warp.handshake(client, helper['AWG_PATH'], interface, expected_public) > 0,
            'Fixture WARP peer handshake was not confirmed')
    return parent['uuid'], parent['linkIndex'], classifier['uuid'], interface


def write_peer_profile(user):
    helper = SimpleNamespace(**runpy.run_path(warp.deb.HELPER))
    private, public = warp.keypair(helper.AWG_PATH)
    peer_private, peer_public = warp.keypair(helper.AWG_PATH)
    config = warp.request(helper, private, peer_public)['profile']
    original_endpoint = 'Endpoint = ' + warp.ENDPOINT + ':2408'
    require(config.count(original_endpoint) == 1, 'Unexpected synthetic WARP endpoint')
    config = config.replace(original_endpoint, 'Endpoint = ' + warp.BRIDGE_ENDPOINT + ':2408')
    profile = policy.LAB / 'warp-fixture.conf'
    profile.write_text(config, encoding='ascii')
    os.chown(profile, 0, user.pw_gid)
    profile.chmod(0o640)
    return helper, public, peer_private, peer_public


def install_fallback_route(client):
    warp.deb.run_ip(client, 'route', 'add', '192.0.2.10/32', 'via', warp.BRIDGE_ENDPOINT, 'dev', 'lab0')
    fallback_route = json.loads(warp.deb.run_ip(client, '-j', 'route', 'get', '192.0.2.10'))
    require(len(fallback_route) == 1 and fallback_route[0]['dev'] == 'lab0'
            and fallback_route[0].get('gateway') == warp.BRIDGE_ENDPOINT, 'Fixture first peer route is invalid')
    fallback_entry = json.loads(warp.deb.run_ip(client, '-j', 'route', 'show', 'exact', '192.0.2.10/32'))
    require(len(fallback_entry) == 1, 'Fixture first peer route is ambiguous')
    rules = ('add table inet ozero_warp_fallback_fixture\n'
             'add chain inet ozero_warp_fallback_fixture output '
             '{ type filter hook output priority -10; policy accept; }\n'
             'add rule inet ozero_warp_fallback_fixture output ip daddr 192.0.2.10 udp dport 2408 counter drop\n')
    warp.command(*warp.netns(client), '/usr/sbin/nft', '-f', '-', data=rules)
    return fallback_entry


def wait_application_ready(control, app, log):
    try:
        gfvpn.wait_ready(control / 'ready', app)
    except Exception:
        log.flush()
        log.seek(0)
        prefix = 'OZERO_WARP_POLICY_FIXTURE_APP_STAGE='
        allowed = {'profile', 'egress_start', 'egress_failed', 'egress_active', 'policy_start',
                   'policy_failed', 'policy_started', 'route_check', 'await_https'}
        observed = [line.strip()[len(prefix):] for line in log if line.strip().startswith(prefix)]
        safe_stage = observed[-1] if observed and observed[-1] in allowed else 'not_entered'
        print(prefix + safe_stage, flush=True)
        raise


def assert_fallback_peer(client, helper, interface, peer_public):
    endpoint = warp.command(*warp.netns(client), helper.AWG_PATH, 'show', interface, 'endpoints').split()
    require(endpoint == [peer_public, warp.BRIDGE_ENDPOINT + ':2408'], 'WARP did not select the second fixture IP')
    document = json.loads(warp.command(*warp.netns(client), '/usr/sbin/nft', '-j', 'list', 'chain',
                                       'inet', 'ozero_warp_fallback_fixture', 'output'))
    counters = [expr['counter']['packets'] for item in document['nftables'] if 'rule' in item
                for expr in item['rule']['expr'] if isinstance(expr.get('counter'), dict)]
    require(len(counters) == 1 and counters[0] > 0, 'First fixture endpoint was not attempted')


def verify_policy_https(client, user, uid, identity, peer_public, relay, gate):
    global stage
    route = json.loads(warp.deb.run_ip(client, '-j', 'route', 'get', DESTINATION, 'uid', str(uid)))
    require(len(route) == 1 and route[0]['dev'] == policy.TUN, 'HTTPS bypassed policy TUN')
    classifier_before = proxy.tunnel_counters(warp, client, policy.TUN)
    warp_before = json.loads(warp.deb.run_ip(client, '-j', '-s', 'link', 'show', 'dev', identity[3]))
    gate.sendall(b'G')
    gate.close()
    stage = 'https'
    subprocess.run(gfvpn.client_command(client, user.pw_name, 'client_https', DESTINATION),
                   check=True, timeout=30, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    require(relay.wait(timeout=10) == 0 and relay.stdout.readline() == 'relayed\n',
            'HTTPS did not pass the AWG peer')
    classifier_after = proxy.tunnel_counters(warp, client, policy.TUN)
    require(all(end > start for start, end in zip(classifier_before, classifier_after)),
            'Policy TUN did not transfer HTTPS in both directions')
    warp_after = json.loads(warp.deb.run_ip(client, '-j', '-s', 'link', 'show', 'dev', identity[3]))
    for direction in ('rx', 'tx'):
        before = warp_before[0].get('stats64', warp_before[0].get('stats', {}))[direction]['bytes']
        after = warp_after[0].get('stats64', warp_after[0].get('stats', {}))[direction]['bytes']
        require(after > before, 'WARP TUN did not transfer HTTPS in both directions')
    require(owned_warp(uid, client, peer_public) == identity, 'WARP lease changed during HTTPS')


def finish_policy_application(control, app, log, handover, dns_fallback):
    global stage
    pending = control / 'result.pending'
    pending.write_text('ok', encoding='ascii')
    pending.replace(control / 'result')
    stage = 'application_cleanup'
    exit_code = app.wait(timeout=120)
    log.flush()
    log.seek(0)
    lines = log.read().splitlines()
    if exit_code != 0:
        prefix = 'OZERO_INSTALLED_LINUX_VPN_STAGE='
        allowed = {'network-mismatch-links', 'network-mismatch-ipv4-routes',
                   'network-mismatch-ipv6-routes', 'network-mismatch-ipv4-rules',
                   'network-mismatch-ipv6-rules'}
        for line in lines:
            if line.startswith(prefix) and line[len(prefix):] in allowed:
                print(line, flush=True)
    require(exit_code == 0, 'Installed WARP policy smoke failed')
    stage = 'cleanup_markers'
    if handover:
        handover.verify('\n'.join(lines))
    if dns_fallback:
        require('OZERO_INSTALLED_WARP_DNS_FALLBACK_FIXTURE_OK' in lines, 'Missing fallback assertion')
    require('OZERO_INSTALLED_WARP_POLICY_FIXTURE_CLEANUP_OK' in lines
            and 'OZERO_INSTALLED_LINUX_POLICY_TUN_OK' in lines, 'Missing installed WARP cleanup')


def remove_fallback_route(client, fallback_entry):
    after_route = json.loads(warp.deb.run_ip(client, '-j', 'route', 'show', 'exact', '192.0.2.10/32'))
    require(after_route == fallback_entry, 'Fixture first peer route changed during cleanup')
    warp.command(*warp.netns(client), '/usr/sbin/nft', 'delete', 'table', 'inet',
                 'ozero_warp_fallback_fixture')
    warp.deb.run_ip(client, 'route', 'del', '192.0.2.10/32', 'via', warp.BRIDGE_ENDPOINT, 'dev', 'lab0')
    require(not json.loads(warp.deb.run_ip(client, '-j', 'route', 'show', 'exact', '192.0.2.10/32')),
            'Fixture first peer route survived cleanup')


def exercise(uid, launcher, channel, gate, handover_fixture=False, dns_fallback=False):
    global stage
    user = pwd.getpwuid(uid)
    stage = 'setup-network'
    client, peer = warp.create_bridge_pair()
    policy.LAB.mkdir()
    namespace = warp.command(*warp.netns(client), '/usr/bin/readlink', '/proc/self/ns/net')
    (policy.LAB / 'client-netns').write_text(namespace)
    stage = 'setup-workspace'
    scenario = None if dns_fallback else 'warp-handover' if handover_fixture else 'warp-fixture'
    environment = policy.isolated_native_workspace_environment(user, scenario)
    stage = 'setup-resolver'
    calls, state = policy.install_private_resolver()
    stage = 'setup-peer-keys'
    helper, public, peer_private, peer_public = write_peer_profile(user)
    warp.deb.run_ip(peer, 'address', 'add', DESTINATION + '/32', 'dev', 'lo')
    control = policy.LAB / 'warp-https-control'
    control.mkdir(mode=0o700)
    os.chown(control, uid, user.pw_gid)
    stage = 'setup-direct-block'
    singbox.assert_direct_blocked(client, user.pw_name)
    if dns_fallback:
        fallback_entry = install_fallback_route(client)
    with ExitStack() as stack:
        stage = 'peer'
        warp.start_peer(stack, peer, helper, peer_private, public)
        handover = None
        if handover_fixture:
            fixture = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name('smoke_linux_fixture_handover.py'))))
            handover = fixture.Fixture(stack, client, peer, uid, 'warp')
        policy.start_service(stack, client, user.pw_name, 'stub', uid)
        relay = subprocess.Popen([*warp.netns(peer), *worker('serve', channel.fileno(), uid)],
                                 pass_fds=(channel.fileno(),), stdin=subprocess.DEVNULL,
                                 stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
        stack.callback(relay.stdout.close)
        stack.callback(warp.stop_process, relay)
        channel.close()
        require(select.select([relay.stdout], [], [], 10)[0] and relay.stdout.readline() == 'ready\n',
                'WARP HTTPS relay did not start')
        stage = 'ipv6_ready'
        policy.wait_ipv6_ready(client)
        stage = 'application'
        command = [*warp.netns(client), '/usr/sbin/runuser', '-u', user.pw_name, '--', '/usr/bin/env',
                   'HOME=' + user.pw_dir, *environment, 'OZERO_INSTALLED_POLICY_LAB=1',
                   'OZERO_INSTALLED_WARP_FIXTURE_HTTPS=1',
                   'OZERO_INSTALLED_WARP_DNS_FALLBACK_FIXTURE=' + ('1' if dns_fallback else '0'),
                   *(handover.environment if handover else []),
                   '/usr/bin/xvfb-run', '-a', launcher, '--linux-installed-vpn-smoke']
        with (policy.LAB / 'warp-application.log').open('w+', encoding='utf-8') as log:
            app = subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT)
            stack.callback(warp.stop_process, app)
            wait_application_ready(control, app, log)
            stage = 'owner'
            identity = owned_warp(uid, client, peer_public)
            if dns_fallback:
                assert_fallback_peer(client, helper, identity[3], peer_public)
            verify_policy_https(client, user, uid, identity, peer_public, relay, gate)
            finish_policy_application(control, app, log, handover, dns_fallback)
        if dns_fallback:
            stage = 'fallback_route_cleanup'
            remove_fallback_route(client, fallback_entry)
        stage = 'dns_and_policy_cleanup'
        policy.verify_cleanup(client, calls, state)
        stage = 'workspace_cleanup'
        policy.verify_native_workspaces_retired()
        stage = 'warp_interface_cleanup'
        warp.deb.assert_interface_absent(client, identity[3])
        stage = 'direct_control_after'
        singbox.assert_direct_blocked(client, user.pw_name)
    print('OZERO_INSTALLED_WARP_POLICY_TUN_FIXTURE_HTTPS_OK', flush=True)
    if dns_fallback:
        print('OZERO_INSTALLED_WARP_DNS_SECOND_IP_FIXTURE_HTTPS_OK', flush=True)


def isolated(uid, launcher, handover_fixture, dns_fallback, descriptors):
    require(len(descriptors) == len(warp.NS_TYPES) + 2, 'Missing isolated HTTPS channels')
    with https.inherited_channel(descriptors[-2]) as channel, https.inherited_channel(descriptors[-1]) as gate:
        try:
            policy.isolated(uid, launcher, descriptors[:-2],
                            scenario=lambda owner, app: exercise(owner, app, channel, gate, handover_fixture == '1', dns_fallback == '1'))
        except Exception:
            print('OZERO_WARP_POLICY_FIXTURE_FAILED stage=' + stage, flush=True)
            sys.exit(1)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--owner-uid', type=int, required=True)
    parser.add_argument('--launcher', required=True)
    parser.add_argument('--handover-fixture', action='store_true')
    parser.add_argument('--dns-fallback-fixture', action='store_true')
    args = parser.parse_args()
    launcher = Path(args.launcher).resolve(strict=True)
    require(launcher.name == 'Ozero', 'Expected installed Ozero launcher')
    proxy.launch_delayed(args.owner_uid, SCRIPT, launcher, '1' if args.handover_fixture else '0',
                         '1' if args.dns_fallback_fixture else '0')


if __name__ == '__main__':
    main()
