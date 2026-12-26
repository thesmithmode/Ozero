import runpy
from pathlib import Path
import unittest
from unittest.mock import patch


module = runpy.run_path(str(Path(__file__).with_name('smoke_linux_fixture_handover.py')))
Fixture = module['Fixture']
HANDOVER = Fixture.verify.__globals__['handover']


class FixtureHandoverReportTest(unittest.TestCase):
    def setUp(self):
        self.fixture = Fixture.__new__(Fixture)
        self.fixture.engine = 'gfvpn'
        self.fixture.attempt = '11111111-1111-4111-8111-111111111111'
        self.rejected = '22222222-2222-4222-8222-222222222222'
        self.lines = [
            f'OZERO_FIXTURE_HANDOVER_OWNER_REJECTED engine=gfvpn attempt={self.rejected}',
            *[f'OZERO_FIXTURE_HANDOVER_{stage} engine=gfvpn attempt={self.fixture.attempt}'
              for stage in ('RELEASED', 'RESTORED', 'CLEANUP')],
        ]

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
