import importlib.util
import json
import subprocess
import sys
import unittest
from pathlib import Path


SCRIPT = Path(__file__).resolve().parents[2] / '.github/scripts/linux-test-diagnostics.py'
spec = importlib.util.spec_from_file_location('linux_test_diagnostics', SCRIPT)
diagnostics = importlib.util.module_from_spec(spec)
spec.loader.exec_module(diagnostics)


class LinuxTestDiagnosticsTest(unittest.TestCase):
    def test_stdin_process_does_not_publish_exception_message(self):
        event = {'class': 'ru.ozero.desktop.DesktopWindowIconEvidenceTest',
                 'method_id': '012345abcdef', 'exception': 'java.lang.AssertionError',
                 'duration_ms': 9, 'frames': [], 'message': 'private/path and secret'}
        process = subprocess.run([sys.executable, '-I', '-B', str(SCRIPT)], input=json.dumps(event),
                                 text=True, capture_output=True, check=True)
        self.assertIn('LINUX_TEST_FAILURE class=ru.ozero.desktop.DesktopWindowIconEvidenceTest', process.stdout)
        self.assertNotIn('private', process.stdout + process.stderr)
        self.assertNotIn('secret', process.stdout + process.stderr)

    def test_failure_reports_only_approved_fields_and_project_frames(self):
        event = {
            'class': 'ru.ozero.desktop.ExampleTest', 'method_id': '012345abcdef',
            'exception': 'java.lang.AssertionError', 'duration_ms': 123,
            'frames': [
                {'class': 'ru.ozero.desktop.ExampleTest', 'file': 'ExampleTest.kt', 'line': 42},
                {'class': 'ru.ozero.desktop.Other', 'file': '../secret.kt', 'line': 5},
                {'class': 'third.party.Secret', 'file': 'ExampleTest.kt', 'line': 9},
            ],
            'message': 'sensitive data', 'other': 'sensitive data',
        }
        result = diagnostics.format_failure(event, {'ExampleTest.kt'})
        self.assertEqual('LINUX_TEST_FAILURE class=ru.ozero.desktop.ExampleTest method_id=012345abcdef '
                         'exception=java.lang.AssertionError duration_ms=123 frames=ExampleTest.kt:42', result)
        self.assertNotIn('sensitive', result)

    def test_invalid_values_and_icon_message_cannot_inject_output(self):
        event = {'class': 'ru.ozero.desktop.Bad\nsecret', 'method_id': 'secret',
                 'exception': 'private.Secret', 'duration_ms': -1,
                 'frames': [{'class': 'ru.ozero.desktop.X', 'file': 'Secret.kt', 'line': 1}],
                 'message': 'OZERO_MINT_EWMH_ICON_FRAME width=64 height=64 area=4096 '
                            'dark=100 white=100 left=4 right=4 lower=4 reason=ok\nsecret'}
        result = diagnostics.format_failure(event, set())
        self.assertEqual('LINUX_TEST_FAILURE class=unknown method_id=unknown exception=unknown '
                         'duration_ms=unknown frames=none', result)
        self.assertNotIn('secret', result)

    def test_only_icon_failure_emits_valid_bounded_numeric_metrics(self):
        event = {'class': 'ru.ozero.desktop.DesktopWindowIconEvidenceTest', 'method_id': '012345abcdef',
                 'exception': 'org.opentest4j.AssertionFailedError', 'duration_ms': 10, 'frames': [],
                 'message': 'Actual artwork did not match:\n'
                            'OZERO_MINT_EWMH_ICON_FRAME width=64 height=64 area=4096 '
                            'dark=300 white=200 left=3 right=4 lower=5 reason=lower\n'
                            'OZERO_MINT_EWMH_ICON_FRAME width=128 height=128 area=1 '
                            'dark=300 white=200 left=3 right=4 lower=5 reason=ok\nsecret'}
        result = diagnostics.format_failure(event, set())
        self.assertIn('\nLINUX_ICON_METRICS width=64 height=64 area=4096 dark=300 white=200 '
                      'left=3 right=4 lower=5', result)
        self.assertNotIn('128', result)
        self.assertNotIn('secret', result)
        event['class'] = 'ru.ozero.desktop.OtherTest'
        self.assertNotIn('LINUX_ICON_METRICS', diagnostics.format_failure(event, set()))

    def test_junit_assertion_suffix_preserves_last_icon_frame(self):
        event = {'class': 'ru.ozero.desktop.DesktopWindowIconEvidenceTest', 'method_id': '012345abcdef',
                 'exception': 'org.opentest4j.AssertionFailedError', 'duration_ms': 10, 'frames': [],
                 'message': 'OZERO_MINT_EWMH_ICON_FRAME width=128 height=128 area=16384 '
                            'dark=300 white=200 left=3 right=4 lower=5 reason=lower '
                            '==> expected: <true> but was: <false>'}
        self.assertIn('LINUX_ICON_METRICS width=128', diagnostics.format_failure(event, set()))
