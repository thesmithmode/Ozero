#!/usr/bin/env python3
"""Public HTTPS through installed ordinary marked ByeDPI and the policy TUN.

Only a private netns can reach the local relay. Its inherited egress channel
is restricted by the existing WARP HTTPS probe to github.com:443. The client
validates GitHub TLS; direct unmarked traffic is independently dropped.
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

policy = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name('smoke_linux_deb_policy.py'))))
https = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name('smoke_linux_deb_warp_https.py'))))
proxy_https = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name('smoke_linux_deb_proxy_https.py'))))
lab, require = policy.lab, policy.require
DESTINATION = '203.0.113.20'
TABLE = 'ozero_bye_https_lab'
SCRIPT = str(Path(__file__).resolve())
RUN = policy.RUN
stage = 'setup'
diagnostic_context = {}


def worker(action, *args):
    return [*RUN, '-c', 'import runpy,sys; runpy.run_path(sys.argv[1])[sys.argv[2]](*sys.argv[3:])',
            SCRIPT, action, *map(str, args)]


def unprivileged():
    require(os.geteuid() != 0, 'Probe must be unprivileged')
    status = Path('/proc/self/status').read_text(encoding='ascii')
    capabilities = {}
    for line in status.splitlines():
        key, separator, value = line.partition(':')
        if separator and key in {'CapInh', 'CapPrm', 'CapEff', 'CapAmb'}:
            require(key not in capabilities, 'Duplicate capability field')
            capabilities[key] = int(value.strip(), 16)
    require(set(capabilities) == {'CapInh', 'CapPrm', 'CapEff', 'CapAmb'}
            and not any(capabilities.values()), 'Probe retained Linux capabilities')


def direct_blocked():
    unprivileged()
    with socket.socket() as connection:
        connection.settimeout(2)
        require(connection.connect_ex((DESTINATION, 443)) != 0, 'Direct HTTPS was reachable')


def client_https():
    unprivileged()
    https.check_https(DESTINATION, progress=lambda current: print(current, flush=True))


def serve(descriptor, uid):
    user = pwd.getpwuid(int(uid))
    with https.inherited_channel(descriptor) as channel, socket.socket() as listener:
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, b'lab1\0')
        listener.bind((DESTINATION, 443))
        listener.listen(1)
        listener.settimeout(540)
        os.setgroups([])
        os.setgid(user.pw_gid)
        os.setuid(user.pw_uid)
        unprivileged()
        print('ready', flush=True)
        connection, source = listener.accept()
        with connection:
            require(source[0] == '192.0.2.1', 'Unexpected relay source')
            print('accepted', flush=True)
            channel.settimeout(15)
            data = b''
            while len(data) < 4:
                chunk = channel.recv(4 - len(data))
                require(chunk, 'Missing runner address')
                data += chunk
            https.public_ipv4(socket.inet_ntoa(data))
            connection.settimeout(10)
            channel.sendall(b'H')
            https.bridge(connection, channel)
        print('relayed', flush=True)


def rules(mark):
    return f'''table inet {TABLE} {{
 counter marked {{ }}
 counter unmarked {{ }}
 chain output {{
  type filter hook output priority -10; policy accept;
  oifname "lab0" ip daddr {DESTINATION} tcp dport 443 meta mark {mark} counter name marked accept
  oifname "lab0" ip daddr {DESTINATION} tcp dport 443 counter name unmarked drop
 }}
}}
'''


def peer_rules():
    return f'''table inet {TABLE} {{
 counter inbound {{ }}
 chain input {{
  type filter hook input priority -10; policy accept;
  iifname "lab1" ip daddr {DESTINATION} tcp dport 443 counter name inbound
 }}
}}
'''


def peer_packets(peer):
    output = lab.command(*lab.netns(peer), '/usr/sbin/nft', '-j', 'list', 'table', 'inet', TABLE)
    entries = json.loads(output)['nftables']
    values = [item['counter']['packets'] for item in entries if 'counter' in item and
              item['counter'].get('family') == 'inet' and item['counter'].get('table') == TABLE and
              item['counter'].get('name') == 'inbound']
    require(len(values) == 1 and type(values[0]) is int and values[0] >= 0, 'Invalid peer counter')
    return values[0]


def marked_rule_matches(rule, helper, mark):
    allowed = {'priority', 'pref', 'src', 'fwmark', 'fwmask', 'table', 'lookup'}
    if not isinstance(rule, dict) or set(rule) - allowed or rule.get('src', 'all') != 'all':
        return False
    if helper['route_rule_priority'](rule) != helper['MARK_PRIORITY']:
        return False
    value = rule.get('fwmark')
    inline_mask = None
    if isinstance(value, str) and '/' in value:
        value, inline_mask = value.split('/', 1)
    mask = rule.get('fwmask', inline_mask if inline_mask is not None else '0xffffffff')
    parse = helper['parse_rule_integer']
    table = rule.get('table', rule.get('lookup'))
    return (parse(value) == mark and parse(mask) == 0xffffffff and
            (inline_mask is None or parse(inline_mask) == 0xffffffff) and
            (table == 'main' or parse(table) == 254))


def require_mark_rule(client, helper, mark):
    ruleset = json.loads(lab.deb.run_ip(client, '-N', '-j', '-4', 'rule', 'show'))
    require(sum(marked_rule_matches(rule, helper, mark) for rule in ruleset) == 1,
            'The exact full-mask marked routing rule is missing')


def diagnose_failure():
    """Only fixed labels and small kernel flags are emitted, never addresses or logs."""
    client, peer = diagnostic_context.get('client'), diagnostic_context.get('peer')
    if not client or not peer:
        return
    try:
        now = counters(client)
        before = diagnostic_context.get('counters', now)
        peer_before = diagnostic_context.get('peer_packets', 0)
        print('OZERO_BYEDPI_HTTPS_COUNTERS marked=' + str(int(now['marked'] > before['marked'])) +
              ' unmarked=' + str(int(now['unmarked'] > before['unmarked'])) +
              ' peer=' + str(int(peer_packets(peer) > peer_before)), flush=True)
    except Exception:
        print('OZERO_BYEDPI_HTTPS_COUNTERS unavailable', flush=True)
    for label, namespace, interface in (('client', client, 'lab0'), ('peer', peer, 'lab1')):
        try:
            values = lab.command(*lab.netns(namespace), '/usr/sbin/sysctl', '-n',
                                 'net.ipv4.conf.all.rp_filter', f'net.ipv4.conf.{interface}.rp_filter',
                                 'net.ipv4.conf.all.src_valid_mark',
                                 f'net.ipv4.conf.{interface}.src_valid_mark').split()
            require(len(values) == 4 and all(value in ('0', '1', '2') for value in values),
                    'Invalid reverse path settings')
            print('OZERO_BYEDPI_HTTPS_RPF ' + label + '=' + ','.join(values), flush=True)
        except Exception:
            print('OZERO_BYEDPI_HTTPS_RPF ' + label + '=unavailable', flush=True)
    try:
        steps = (policy.LAB / 'byedpi-https-progress').read_text(encoding='ascii').splitlines()
        current = steps[-1] if steps and steps[-1] in ('connect', 'tls', 'http') else 'none'
        print('OZERO_BYEDPI_HTTPS_CLIENT=' + current, flush=True)
    except OSError:
        print('OZERO_BYEDPI_HTTPS_CLIENT=unavailable', flush=True)


def counters(client):
    output = lab.command(*lab.netns(client), '/usr/sbin/nft', '-j', 'list', 'table', 'inet', TABLE)
    return parse_counters(json.loads(output))


def parse_counters(document):
    result = {}
    for item in document['nftables']:
        counter = item.get('counter')
        if counter is None:
            continue
        name, packets = counter['name'], counter['packets']
        require(counter['family'] == 'inet' and counter['table'] == TABLE and
                name in {'marked', 'unmarked'} and name not in result and
                type(packets) is int and packets >= 0, 'Invalid nft counter')
        result[name] = packets
    require(set(result) == {'marked', 'unmarked'}, 'Missing nft counters')
    return result


def client_command(client, user, action):
    return [*lab.netns(client), '/usr/sbin/runuser', '-u', user, '--', *worker(action)]


def assert_direct_blocked(client, user):
    before = counters(client)
    subprocess.run(client_command(client, user, 'direct_blocked'), check=True, timeout=8,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    after = counters(client)
    require(after['unmarked'] > before['unmarked'] and after['marked'] == before['marked'],
            'Direct control did not hit the unmarked drop')


def lease_identity(uid, client):
    helper = runpy.run_path(lab.deb.HELPER)
    states = [helper['read_state'](lease) for lease in helper['lease_files']()]
    proxy = [state for state in states if state and state['mode'] == 'byedpi' and state['phase'] == 'active']
    tun = [state for state in states if state and state['mode'] == 'singbox-tun' and state['phase'] == 'active']
    require(len(proxy) == len(tun) == 1, 'Expected one active ByeDPI and policy TUN lease')
    process = proxy[0]
    require(process['uid'] == uid and tun[0]['uid'] == uid and tun[0].get('byeDpiUuid') == process['uuid'],
            'Policy TUN is not bound to the active ByeDPI lease')
    # The helper inspects /proc/net/tcp in its own network namespace.
    # Run the identical verifier inside the client's namespace, not the lab parent.
    verified = json.loads(lab.command(
        *lab.netns(client), *RUN, '-c',
        'import json,runpy,sys; h=runpy.run_path(sys.argv[1]); '
        'print(json.dumps(h["verify_policy_bydpi_lease"](sys.argv[2],int(sys.argv[3]))))',
        lab.deb.HELPER, process['uuid'], str(uid),
    ))
    require(verified == process, 'ByeDPI listener ownership was not verified')
    require(helper['verify_bydpi_process_privileges'](
        process['pid'], process['startTicks'], uid, pwd.getpwuid(uid).pw_gid,
    ), 'ByeDPI process privileges were not verified')
    proc = Path('/proc') / str(process['pid'])
    namespace = lab.command(*lab.netns(client), '/usr/bin/readlink', '/proc/self/ns/net')
    require(proc.stat().st_uid == uid and os.readlink(proc / 'exe') == helper['BYEDPI_PATH']
            and os.readlink(proc / 'ns/net') == namespace, 'Unexpected marked process identity')
    command = (proc / 'cmdline').read_bytes().split(b'\0')
    require(b'-N' in command, 'Marked ByeDPI option is absent')
    return process['uuid'], process['pid'], process['startTicks'], tun[0]['uuid']


def peer_socket_owned(tcp_table, owned, family=socket.AF_INET):
    if family == socket.AF_INET:
        address = socket.inet_aton(DESTINATION)[::-1]
    elif family == socket.AF_INET6:
        mapped = socket.inet_pton(socket.AF_INET6, '::ffff:' + DESTINATION)
        address = b''.join(mapped[index:index + 4][::-1] for index in range(0, 16, 4))
    else:
        raise ValueError('Unsupported socket family')
    remote = address.hex().upper() + ':01BB'
    for line in tcp_table.splitlines()[1:]:
        fields = line.split()
        if len(fields) > 9 and fields[2] == remote and fields[3] == '01' and fields[9] in owned:
            return True
    return False


def require_owned_peer_socket(identity):
    """Match the active ByeDPI process fd to the established local peer TCP socket."""
    pid = identity[1]
    process = Path('/proc') / str(pid)
    helper = runpy.run_path(lab.deb.HELPER)
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline:
        require(helper['proc_start_ticks'](pid) == identity[2], 'ByeDPI process identity changed')
        owned = set()
        for descriptor in (process / 'fd').iterdir():
            try:
                target = os.readlink(descriptor)
            except FileNotFoundError:
                continue
            if target.startswith('socket:[') and target.endswith(']'):
                owned.add(target[8:-1])
        tables = ((process / 'net/tcp', socket.AF_INET), (process / 'net/tcp6', socket.AF_INET6))
        matched = any(peer_socket_owned(path.read_text(encoding='ascii'), owned, family)
                      for path, family in tables)
        require(helper['proc_start_ticks'](pid) == identity[2], 'ByeDPI process identity changed')
        if matched:
            return
        time.sleep(.05)
    raise RuntimeError('The active ByeDPI process did not own the peer connection')


def wait_ready(path, process):
    deadline = time.monotonic() + 120
    while True:
        if path.exists() and path.read_text(encoding='ascii') == 'ready':
            return
        require(process.poll() is None and time.monotonic() < deadline, 'Policy smoke was not ready')
        time.sleep(.1)


def exercise(uid, launcher, channel, gate, handover_fixture=False):
    global stage
    user = pwd.getpwuid(uid)
    stage = 'topology'
    client, peer = lab.create_pair()
    diagnostic_context.update(client=client, peer=peer)
    policy.LAB.mkdir()
    namespace = lab.command(*lab.netns(client), '/usr/bin/readlink', '/proc/self/ns/net')
    (policy.LAB / 'client-netns').write_text(namespace)
    scenario = 'byedpi-handover' if handover_fixture else 'byedpi-fixture'
    environment = policy.isolated_native_workspace_environment(user, scenario)
    calls, state = policy.install_private_resolver()
    policy.configure_direct_peer(client, peer)
    lab.deb.run_ip(peer, 'address', 'add', DESTINATION + '/32', 'dev', 'lab1')
    helper = runpy.run_path(lab.deb.HELPER)
    mark = helper['FWMARK']
    require(mark == 438, 'Unexpected installed marked egress value')
    lab.command(*lab.netns(client), '/usr/sbin/nft', '-f', '-', data=rules(mark))
    lab.command(*lab.netns(peer), '/usr/sbin/nft', '-f', '-', data=peer_rules())
    control, home = policy.LAB / 'byedpi-https-control', policy.LAB / 'home'
    for directory in (control, home):
        directory.mkdir(mode=0o700)
        os.chown(directory, user.pw_uid, user.pw_gid)
    with ExitStack() as stack:
        handover = None
        if handover_fixture:
            fixture_module = SimpleNamespace(**runpy.run_path(
                str(Path(__file__).with_name("smoke_linux_fixture_handover.py"))))
            handover = fixture_module.Fixture(stack, client, peer, uid, "byedpi")
        stage = 'peer'
        policy.start_service(stack, client, user.pw_name, 'stub', uid)
        relay = subprocess.Popen([*lab.netns(peer), *worker('serve', channel.fileno(), uid)],
                                 pass_fds=(channel.fileno(),), stdin=subprocess.DEVNULL,
                                 stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
        stack.callback(relay.stdout.close)
        stack.callback(lab.stop_process, relay)
        channel.close()
        require(select.select([relay.stdout], [], [], 10)[0] and relay.stdout.readline() == 'ready\n',
                'HTTPS relay did not start')
        policy.wait_ipv6_ready(client)
        stage = 'direct-before'
        assert_direct_blocked(client, user.pw_name)
        stage = 'application'
        with (policy.LAB / 'byedpi-application.log').open('w+', encoding='utf-8') as log:
            command = [*lab.netns(client), '/usr/sbin/runuser', '-u', user.pw_name, '--', '/usr/bin/env',
                       'HOME=' + str(home), *environment, 'OZERO_INSTALLED_POLICY_LAB=1',
                       'OZERO_INSTALLED_POLICY_BYEDPI=1', 'OZERO_INSTALLED_BYEDPI_HTTPS_LAB=1',
                       *(handover.environment if handover else []),
                       '/usr/bin/xvfb-run', '-a', launcher, '--linux-installed-vpn-smoke']
            app = subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT)
            stack.callback(lab.stop_process, app)
            wait_ready(control / 'ready', app)
            stage = 'owner'
            identity = lease_identity(uid, client)
            route = json.loads(lab.deb.run_ip(client, '-j', 'route', 'get', DESTINATION, 'uid', str(uid)))
            require(len(route) == 1 and route[0]['dev'] == policy.TUN, 'HTTPS route bypasses policy TUN')
            stage = 'marked-route'
            require_mark_rule(client, helper, mark)
            marked = json.loads(lab.deb.run_ip(client, '-N', '-j', '-4', 'route', 'get', DESTINATION,
                                               'mark', str(mark), 'uid', str(uid)))
            require(len(marked) == 1 and marked[0].get('dev') == 'lab0' and
                    marked[0].get('type', 'unicast') == 'unicast', 'Marked route does not reach the isolated peer')
            before = counters(client)
            diagnostic_context.update(counters=before, peer_packets=peer_packets(peer))
            tunnel_before = proxy_https.tunnel_counters(lab, client, policy.TUN)
            stage = 'relay-accept'
            progress = stack.enter_context((policy.LAB / 'byedpi-https-progress').open('w', encoding='ascii'))
            probe = subprocess.Popen(client_command(client, user.pw_name, 'client_https'),
                                     stdout=progress, stderr=subprocess.DEVNULL)
            stack.callback(lab.stop_process, probe)
            require(select.select([relay.stdout], [], [], 10)[0] and relay.stdout.readline() == 'accepted\n',
                    'HTTPS relay did not observe a connection')
            stage = 'peer-owner'
            require_owned_peer_socket(identity)
            stage = 'owner-recheck'
            require(lease_identity(uid, client) == identity, 'The ByeDPI policy owner changed')
            stage = 'egress-start'
            gate.sendall(b'G')
            gate.close()
            stage = 'client-tls-http'
            require(probe.wait(timeout=30) == 0, 'HTTPS probe failed')
            stage = 'relay-completion'
            require(relay.wait(timeout=10) == 0 and relay.stdout.readline() == 'relayed\n',
                    'HTTPS relay did not complete')
            stage = 'traffic-counters'
            after = counters(client)
            tunnel_after = proxy_https.tunnel_counters(lab, client, policy.TUN)
            require(all(end > start for start, end in zip(tunnel_before, tunnel_after)),
                    'HTTPS did not transfer bytes in both directions through the policy TUN')
            require(after['marked'] > before['marked'] and after['unmarked'] == before['unmarked'],
                    'HTTPS did not use marked egress exclusively')
            require(lease_identity(uid, client) == identity, 'The ByeDPI policy owner changed')
            pending = control / 'result.pending'
            pending.write_text('ok', encoding='ascii')
            pending.replace(control / 'result')
            stage = 'cleanup'
            require(app.wait(timeout=120) == 0, 'Installed policy smoke failed')
            log.seek(0)
            lines = log.read().splitlines()
            if handover:
                handover.verify('\n'.join(lines))
            for expected in ('OZERO_INSTALLED_BYEDPI_POLICY_HTTPS_OK',
                             'OZERO_INSTALLED_BYEDPI_POLICY_CLEANUP_OK', 'OZERO_INSTALLED_LINUX_POLICY_TUN_OK'):
                require(expected in lines, 'Missing installed policy assertion')
        policy.verify_cleanup(client, calls, state)
        policy.verify_native_workspaces_retired()
        stage = 'direct-after'
        assert_direct_blocked(client, user.pw_name)
        lab.command(*lab.netns(client), '/usr/sbin/nft', 'delete', 'table', 'inet', TABLE)
    print('OZERO_INSTALLED_BYEDPI_POLICY_TUN_HTTPS_OK', flush=True)


def isolated(uid, launcher, handover_fixture, descriptors):
    require(len(descriptors) == len(lab.NS_TYPES) + 2, 'Missing isolated channels')
    with https.inherited_channel(descriptors[-2]) as channel, https.inherited_channel(descriptors[-1]) as gate:
        try:
            policy.isolated(uid, launcher, descriptors[:-2],
                            scenario=lambda owner, app: exercise(owner, app, channel, gate, handover_fixture == '1'))
        except Exception:
            print('OZERO_BYEDPI_HTTPS_FAILED stage=' + stage, flush=True)
            diagnose_failure()
            sys.exit(1)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--owner-uid', type=int, required=True)
    parser.add_argument('--launcher', required=True)
    parser.add_argument('--handover-fixture', action='store_true')
    args = parser.parse_args()
    require(os.geteuid() == 0 and args.owner_uid > 0, 'Requires root and an unprivileged owner')
    launcher = Path(args.launcher).resolve(strict=True)
    require(launcher.name == 'Ozero', 'Expected installed launcher')
    # The shared runner may print socket errors; only fixed lab stages are public.
    saved_stderr = os.dup(2)
    try:
        with open(os.devnull, 'w', encoding='ascii') as sink:
            os.dup2(sink.fileno(), 2)
            proxy_https.launch_delayed(args.owner_uid, SCRIPT, launcher, '1' if args.handover_fixture else '0')
    finally:
        os.dup2(saved_stderr, 2)
        os.close(saved_stderr)


if __name__ == '__main__':
    try:
        main()
    except Exception:
        print('OZERO_BYEDPI_HTTPS_FAILED stage=' + stage, flush=True)
        sys.exit(1)
