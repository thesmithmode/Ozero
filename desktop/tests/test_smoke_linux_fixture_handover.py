import contextlib
import io
import json
import runpy
import tempfile
from pathlib import Path
import unittest
from unittest.mock import Mock, patch


module = runpy.run_path(str(Path(__file__).with_name('smoke_linux_fixture_handover.py')))
Fixture = module['Fixture']
HANDOVER = Fixture.verify.__globals__['handover']
fixture_module = runpy.run_path(str(Path(__file__).with_name('smoke_linux_handover_fixture.py')))
Competitor = fixture_module['Competitor']


class FixtureHandoverReportTest(unittest.TestCase):
    def setUp(self):
        self.fixture = Fixture.__new__(Fixture)
        self.fixture.engine = 'gfvpn'
        self.fixture.attempt = '11111111-1111-4111-8111-111111111111'
        self.fixture.peer = Mock()
        self.fixture.peer.wait.return_value = 0
        self.fixture.peer.stdout.read.return_value = 'served\nserved\n'
        self.rejected = '22222222-2222-4222-8222-222222222222'
        self.lines = [
            f'OZERO_FIXTURE_HANDOVER_OWNER_REJECTED engine=gfvpn attempt={self.rejected}',
            *[f'OZERO_FIXTURE_HANDOVER_{stage} engine=gfvpn attempt={self.fixture.attempt}'
              for stage in ('RELEASED', 'HTTPS_OK', 'RESTORED', 'CLEANUP')],
        ]

    def test_fptn_underlay_uses_its_assigned_source_and_subnet(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / 'runtime').mkdir()
            with patch.dict(Competitor.__init__.__globals__, {'ROOT': root}):
                competitor = Competitor('/fixture/karingService', 'fptn')
                config = json.loads((root / 'runtime/config.json').read_text())
                self.assertEqual('192.0.2.128/30', competitor.subnet)
                self.assertEqual('192.0.2.129', config['outbounds'][0]['inet4_bind_address'])
                policy = Competitor('/fixture/karingService', 'policy')
                config = json.loads((root / 'runtime/config.json').read_text())
                self.assertEqual('192.0.2.0/30', policy.subnet)
                self.assertEqual('192.0.2.1', config['outbounds'][0]['inet4_bind_address'])
                with self.assertRaises(RuntimeError):
                    Competitor('/fixture/karingService', 'unknown')

    def test_verify_can_avoid_echo_when_caller_already_prints_the_original_stages(self):
        output = io.StringIO()
        with patch.object(HANDOVER, 'wait_fixture_idle') as idle, contextlib.redirect_stdout(output):
            self.fixture.verify('\n'.join(self.lines), echo=False)
        idle.assert_called_once()
        self.fixture.peer.wait.assert_called_once()
        self.assertEqual('', output.getvalue())
        with patch.object(HANDOVER, 'wait_fixture_idle'), self.assertRaises(RuntimeError):
            self.fixture.verify('\n'.join(self.lines[:-1]), echo=False)

    def test_accepts_only_ordered_stages_for_the_same_engine_and_attempt(self):
        with patch.object(HANDOVER, 'wait_fixture_idle') as idle:
            self.fixture.verify('\n'.join(self.lines))
        idle.assert_called_once()
        for lines in (self.lines[:-1], self.lines[::-1], self.lines + self.lines[-1:],
                      [line.replace('engine=gfvpn', 'engine=singbox') for line in self.lines],
                      [line.replace(self.fixture.attempt, self.rejected) for line in self.lines]):
            with self.subTest(lines=lines), patch.object(HANDOVER, 'wait_fixture_idle'), \
                    self.assertRaises((RuntimeError, ValueError)):
                self.fixture.verify('\n'.join(lines))


if __name__ == '__main__':
    unittest.main()
