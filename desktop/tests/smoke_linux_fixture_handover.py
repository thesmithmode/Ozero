#!/usr/bin/env python3
"""Supervise a synthetic foreign VPN inside an already isolated installed policy lab."""
import os
from pathlib import Path
import pwd
import runpy
import uuid
from types import SimpleNamespace

handover = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name('smoke_linux_deb_handover.py'))))
policy, lab, require = handover.policy, handover.lab, handover.require


class Fixture:
    def __init__(self, stack, client, uid, engine):
        require(engine in ('gfvpn', 'singbox', 'fptn'), 'Unexpected fixture handover engine')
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
                               'fptn' if engine == 'fptn' else 'standard'],
                       'supervisor')
        ui = handover.start(stack, [*lab.netns(client), '/usr/bin/setpriv', '--reuid', str(uid),
                                    '--regid', str(user.pw_gid), '--clear-groups', str(handler)], 'handler')
        require(Path(f'/proc/{ui.pid}/exe').resolve() == handler.resolve(), 'Unexpected fixture handler')
        require(Path(f'/proc/{ui.pid}').stat().st_uid == uid, 'Unexpected fixture handler owner')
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

    def verify(self, output):
        lines = output.splitlines()
        prefix = f'OZERO_FIXTURE_HANDOVER_OWNER_REJECTED engine={self.engine} attempt='
        rejected = [line for line in lines if line.startswith(prefix)]
        require(len(rejected) == 1, 'Missing fixture owner rejection')
        rejected_id = rejected[0][len(prefix):]
        require(str(uuid.UUID(rejected_id)) == rejected_id and rejected_id != self.attempt,
                'Invalid fixture rejection attempt')
        stages = [rejected[0]] + [
            f'OZERO_FIXTURE_HANDOVER_{stage} engine={self.engine} attempt={self.attempt}'
            for stage in ('RELEASED', 'RESTORED', 'CLEANUP')
        ]
        require(all(lines.count(stage) == 1 for stage in stages), 'Missing fixture handover stage')
        require([line for line in lines if line in stages] == stages, 'Fixture handover order changed')
        for stage in stages:
            print(stage, flush=True)
        handover.wait_fixture_idle()
