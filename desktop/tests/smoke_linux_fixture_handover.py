#!/usr/bin/env python3
"""Supervise a synthetic foreign VPN inside an already isolated installed policy lab."""
import os
from pathlib import Path
import pwd
import runpy
import select
import socket
import subprocess
import uuid
from types import SimpleNamespace

handover = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name('smoke_linux_deb_handover.py'))))
policy, lab, require = handover.policy, handover.lab, handover.require


class Fixture:
    def __init__(self, stack, client, peer, uid, engine):
        require(engine in ('gfvpn', 'singbox', 'fptn', 'byedpi', 'opera', 'masque', 'urnetwork', 'warp'), 'Unexpected fixture handover engine')
        self.engine = engine
        self.attempt = str(uuid.uuid4())
        user = pwd.getpwuid(uid)
        handover.ROOT.mkdir(mode=0o755)
        executable = handover.extract_fixture()
        handler = handover.install_handler()
        for directory in (handover.ROOT / 'home', handover.ROOT / 'session'):
            os.chown(directory, uid, user.pw_gid)
            directory.chmod(0o700)
        script = str(Path(__file__).with_name('smoke_linux_handover_fixture.py').resolve())
        handover.start(stack, [*lab.netns(client), *handover.RUN, script, 'supervisor', str(executable),
                               'bridge' if engine == 'warp' else 'fptn' if engine in ('fptn', 'urnetwork') else 'policy'],
                       'supervisor')
        ui = handover.start(stack, [*lab.netns(client), '/usr/bin/setpriv', '--reuid', str(uid),
                                    '--regid', str(user.pw_gid), '--clear-groups', str(handler)], 'handler')
        require(Path(f'/proc/{ui.pid}/exe').resolve() == handler.resolve(), 'Unexpected fixture handler')
        require(Path(f'/proc/{ui.pid}').stat().st_uid == uid, 'Unexpected fixture handler owner')
        lab.deb.run_ip(peer, 'address', 'add', '203.0.113.27/32', 'dev', 'lo')
        expected_source = '192.0.2.129' if engine in ('fptn', 'urnetwork', 'warp') else '192.0.2.1'
        self.peer = subprocess.Popen(
            [*lab.netns(peer), '/usr/sbin/runuser', '-u', user.pw_name, '--', *handover.RUN, '-c',
             'import runpy,sys; runpy.run_path(sys.argv[1])["serve_peer"](sys.argv[2])',
             str(Path(__file__).resolve()), expected_source],
            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
        )
        stack.callback(self.peer.stdout.close)
        stack.callback(lab.stop_process, self.peer)
        require(select.select([self.peer.stdout], [], [], 10)[0] and self.peer.stdout.readline() == 'ready\n',
                'Fixture traffic peer did not start')
        marker = policy.LAB / 'handover-fixture'
        marker.write_text(engine + ' ' + self.attempt + '\n', encoding='ascii')
        marker.chmod(0o644)
        self.environment = [
            'HOME=' + str(handover.ROOT / 'home'),
            'XDG_DATA_HOME=' + str(handover.ROOT / 'data'),
            'XDG_CONFIG_HOME=' + str(handover.ROOT / 'config'),
            'XDG_RUNTIME_DIR=' + str(handover.ROOT / 'session'),
            'OZERO_INSTALLED_FIXTURE_HANDOVER=1',
        ]

    def verify(self, output, echo=True):
        lines = output.splitlines()
        prefix = f'OZERO_FIXTURE_HANDOVER_OWNER_REJECTED engine={self.engine} attempt='
        rejected = [line for line in lines if line.startswith(prefix)]
        require(len(rejected) == 1, 'Missing fixture owner rejection')
        rejected_id = rejected[0][len(prefix):]
        require(str(uuid.UUID(rejected_id)) == rejected_id and rejected_id != self.attempt,
                'Invalid fixture rejection attempt')
        stages = [rejected[0]] + [
            f'OZERO_FIXTURE_HANDOVER_{stage} engine={self.engine} attempt={self.attempt}'
            for stage in ('RELEASED', 'HTTPS_OK', 'RESTORED', 'CLEANUP')
        ]
        require(all(lines.count(stage) == 1 for stage in stages), 'Missing fixture handover stage')
        require([line for line in lines if line in stages] == stages, 'Fixture handover order changed')
        if echo:
            for stage in stages:
                print(stage, flush=True)
        handover.wait_fixture_idle()
        require(self.peer.wait(timeout=10) == 0 and self.peer.stdout.read().splitlines() == ['served', 'served'],
                'Fixture peer did not observe both tunnel probes')


def serve_peer(expected_source):
    require(expected_source in ('192.0.2.1', '192.0.2.129'), 'Unexpected fixture source')
    with socket.socket() as listener:
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listener.bind(('203.0.113.27', 18097))
        listener.listen(2)
        listener.settimeout(540)
        print('ready', flush=True)
        for _ in range(2):
            connection, source = listener.accept()
            with connection:
                connection.settimeout(5)
                data = b''
                while len(data) < len(b'fixture-tunnel'):
                    chunk = connection.recv(len(b'fixture-tunnel') - len(data))
                    require(chunk, 'Fixture traffic ended early')
                    data += chunk
                require(source[0] == expected_source and data == b'fixture-tunnel', 'Unexpected fixture traffic')
                connection.sendall(b'fixture-peer-ok')
            print('served', flush=True)
