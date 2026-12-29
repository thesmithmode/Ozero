import importlib.util
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch


SCRIPT = Path(__file__).resolve().parents[2] / '.github/scripts/linux-test-diagnostics.py'
spec = importlib.util.spec_from_file_location('linux_test_diagnostics', SCRIPT)
diagnostics = importlib.util.module_from_spec(spec)
spec.loader.exec_module(diagnostics)
WATCHDOG = Path(__file__).resolve().parents[2] / '.github/scripts/linux-test-watchdog.py'
watchdog_spec = importlib.util.spec_from_file_location('linux_test_watchdog', WATCHDOG)
watchdog = importlib.util.module_from_spec(watchdog_spec)
watchdog_spec.loader.exec_module(watchdog)


class LinuxThreadDiagnosticsTest(unittest.TestCase):
    def test_watchdog_captures_each_retry_with_same_sequence_and_timestamp(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            progress = directory / 'desktop.progress'

            def write_progress(attempt):
                progress.write_text('RUNNING class=ru.ozero.Test method_id=012345abcdef '
                                    f'sequence=1 attempt={attempt}\n')
                os.utime(progress, (100, 100))

            write_progress(1)

            polls = iter((1, 2))

            def next_poll(_):
                if next(polls) == 1:
                    write_progress(2)
                else:
                    raise StopIteration

            with patch.object(watchdog.time, 'time', return_value=200), \
                 patch.object(watchdog.time, 'sleep', side_effect=next_poll), \
                 patch.object(watchdog, 'capture', side_effect=['first\n', 'second\n']):
                with self.assertRaises(StopIteration):
                    watchdog.watch(1, directory)
            self.assertEqual('first\n', (directory / 'desktop-threads-1-1.txt').read_text())
            self.assertEqual('second\n', (directory / 'desktop-threads-2-1.txt').read_text())

    def test_worker_selection_requires_both_gradle_worker_identity_and_descendant(self):
        listing = ('11 worker.org.gradle.process.internal.worker.GradleWorkerMain Gradle Test Executor 1\n'
                   '12 worker.org.gradle.process.internal.worker.GradleWorkerMain Gradle Test Executor 2\n'
                   '13 arbitrary.Java Gradle Test Executor 3\n')
        self.assertEqual(['11'], watchdog.select_workers(listing, {'11', '13'}))

    def test_thread_dump_only_emits_allowlisted_stack_frames_and_states(self):
        raw = '''"secret thread /private/path" #2
   java.lang.Thread.State: RUNNABLE
        at org.jetbrains.skia.CanvasKt._nDrawPicture(Native Method)
        at ru.ozero.desktop.MainExample.waitFor(MainExample.kt:42)
        at secret.Private.token(Secret.kt:9)
        at java.lang.ProcessImpl.start(/private/argument)
        - locked <secret>
'''
        result = diagnostics.safe_thread_dump(raw)
        self.assertIn('Thread state: RUNNABLE', result)
        self.assertIn('org.jetbrains.skia.CanvasKt._nDrawPicture', result)
        self.assertIn('ru.ozero.desktop.MainExample.waitFor', result)
        for value in ('secret', '/private', 'Secret.kt', 'MainExample.kt', 'locked'):
            self.assertNotIn(value, result)

    def test_thread_dump_rejects_malformed_frames_and_state_injection(self):
        raw = 'java.lang.Thread.State: RUNNABLE\n  at java.lang.Thread.run(Bad/secret:3)\n'
        self.assertEqual('Thread state: RUNNABLE\n', diagnostics.safe_thread_dump(raw))

    def test_capture_never_emits_worker_arguments_or_exception_details(self):
        listing = '11 worker.org.gradle.process.internal.worker.GradleWorkerMain Gradle Test Executor 1 /private/secret'
        dump = 'java.lang.Thread.State: WAITING\n  at java.lang.Thread.run(Thread.java:10)\n'
        with patch.object(watchdog, 'descendants', return_value={'11'}), \
             patch.object(watchdog, 'jcmd', side_effect=[listing, dump]):
            self.assertEqual('Thread state: WAITING\n    at java.lang.Thread.run\n', watchdog.capture(1))
        with patch.object(watchdog, 'jcmd', side_effect=OSError('/private/secret')):
            self.assertEqual('Thread dump unavailable\n', watchdog.capture(1))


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
