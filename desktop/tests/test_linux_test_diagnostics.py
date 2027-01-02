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
    def test_xhttp_summary_prints_only_exact_counts_from_its_report(self):
        workflow = (SCRIPT.parents[1] / 'workflows/desktop.yml').read_text()
        step = workflow.split('- name: Summarize desktop Kotlin test and coverage results', 1)[1]
        script = step.split("          python3 - <<'PY'\n", 1)[1].split('\n          PY', 1)[0]
        script = '\n'.join(line.removeprefix('          ') for line in script.splitlines())
        valid = 'XHTTP_GROUP auto lines=1 profiles=1 endpoints=1 parsed=1/1 accepted=1/1 transferred=1/1'
        second = valid.replace('auto', 'stream-one')
        with tempfile.TemporaryDirectory() as tmp:
            reports = Path(tmp) / 'desktop/build/test-results/test'
            reports.mkdir(parents=True)
            body = '\n'.join((valid, second, valid + ' secret', valid.replace('auto', 'other'),
                              valid.replace('lines=1', 'lines=1secret')))
            xml = f'<testsuite><system-out>{body}</system-out></testsuite>'
            (reports / 'TEST-ru.ozero.desktop.engines.gfvpn.ImportedXhttpTrafficTest.xml').write_text(xml)
            (reports / 'TEST-other.xml').write_text(xml)
            result = subprocess.run([sys.executable, '-c', script], cwd=tmp, text=True, capture_output=True, check=True)
            self.assertEqual([valid, second], result.stdout.splitlines())

    def test_progress_report_accepts_only_complete_safe_events(self):
        for state in ('STARTING', 'SUITE', 'RUNNING', 'FINISHED'):
            for method_id in ('012345abcdef', 'unknown'):
                value = f'{state} class=ru.ozero.Test method_id={method_id} sequence=0 attempt=2'
                with self.subTest(value=value):
                    self.assertEqual(value, watchdog.progress_status(value))
        for value in (
            'RUNNING class=ru.ozero.Test method_id=012345abcdef sequence=1',
            'RUNNING class=ru.ozero.Test method_id=012345abcdef sequence=1 attempt=0',
            'RUNNING class=ru.ozero.Test method_id=012345abcdef sequence=1 attempt=01',
            'RUNNING class=ru.ozero.Test method_id=012345abcdef sequence=1 attempt=1 secret',
            'RUNNING class=ru.ozero.Test method_id=secret sequence=1 attempt=1',
            'RUNNING class=ru.ozero.Test/secret method_id=unknown sequence=1 attempt=1',
            'OTHER class=ru.ozero.Test method_id=unknown sequence=1 attempt=1',
            '',
        ):
            with self.subTest(value=value):
                self.assertEqual('no test event recorded', watchdog.progress_status(value))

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
            self.assertEqual('first\n', (directory / 'desktop-threads-1-1-1.txt').read_text())
            self.assertEqual('second\n', (directory / 'desktop-threads-2-1-1.txt').read_text())

    def test_watchdog_samples_only_the_same_stalled_test_at_bounded_intervals(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            progress = directory / 'desktop.progress'
            progress.write_text('RUNNING class=ru.ozero.Test method_id=012345abcdef sequence=1 attempt=1\n')
            os.utime(progress, (100, 100))
            captured = {}
            with patch.object(watchdog.time, 'time') as now, \
                 patch.object(watchdog.time, 'monotonic') as monotonic, \
                 patch.object(watchdog, 'capture') as capture:
                capture.side_effect = ['first\n', 'second\n', 'third\n']
                for timestamp in (184, 185, 194, 195, 204, 205, 215):
                    now.return_value = timestamp
                    monotonic.return_value = timestamp
                    watchdog.capture_stalled_test(1, directory, 'desktop', captured)
                self.assertEqual(3, capture.call_count)
                self.assertEqual(['first\n', 'second\n', 'third\n'], [
                    (directory / f'desktop-threads-1-1-{index}.txt').read_text() for index in (1, 2, 3)])
                progress.write_text('RUNNING class=ru.ozero.Test method_id=012345abcdef sequence=2 attempt=1\n')
                os.utime(progress, (100, 100))
                capture.side_effect = lambda _: progress.write_text('FINISHED class=ru.ozero.Test method_id=012345abcdef sequence=2 attempt=1\n')
                watchdog.capture_stalled_test(1, directory, 'desktop', captured)
                self.assertFalse((directory / 'desktop-threads-1-2-1.txt').exists())

    def test_watchdog_spaces_late_captures_by_actual_elapsed_time(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            progress = directory / 'desktop.progress'
            progress.write_text('RUNNING class=ru.ozero.Test method_id=012345abcdef sequence=1 attempt=1\n')
            os.utime(progress, (100, 100))
            captured = {}
            with patch.object(watchdog.time, 'time') as now, \
                 patch.object(watchdog.time, 'monotonic') as monotonic, \
                 patch.object(watchdog, 'capture') as capture:
                def slow_capture(_):
                    monotonic.return_value += 4
                    return 'filtered\n'

                capture.side_effect = slow_capture
                for timestamp, expected in ((210, 1), (212, 1), (220, 1), (223, 1),
                                            (224, 2), (233, 2), (238, 3), (252, 3)):
                    now.return_value = monotonic.return_value = timestamp
                    watchdog.capture_stalled_test(1, directory, 'desktop', captured)
                    self.assertEqual(expected, capture.call_count)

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

    def test_thread_dump_preserves_only_allowlisted_test_locations(self):
        owner = 'ru.ozero.desktop.MainIsolatedPolicyTest.'
        method = 'Auto_waits_for_Linux_route_evidence_and_never_starts_a_second_metadata_request'
        raw = (f'  at {owner}{method}$lambda$41$lambda$40(MainIsolatedPolicyTest.kt:314)\n'
               f'  at {owner}finishLinuxAutoProbe(MainIsolatedPolicyTest.kt:354)\n'
               f'  at {owner}{method}(MainIsolatedPolicyTest.kt:327)\n')
        self.assertEqual(
            f'    at {owner}{method}$lambda$41$lambda$40:314\n'
            f'    at {owner}finishLinuxAutoProbe:354\n'
            f'    at {owner}{method}:327\n', diagnostics.safe_thread_dump(raw))

    def test_thread_dump_rejects_untrusted_test_locations(self):
        owner = 'ru.ozero.desktop.MainIsolatedPolicyTest.'
        method = 'Auto_waits_for_Linux_route_evidence_and_never_starts_a_second_metadata_request'
        raw = (f'  at {owner}other(MainIsolatedPolicyTest.kt:999)\n'
               f'  at {owner}{method}$secret(MainIsolatedPolicyTest.kt:888)\n'
               f'  at {owner}{method}(Secret.kt:777)\n'
               f'  at {owner}{method}(MainIsolatedPolicyTest.kt:0)\n'
               f'  at {owner}{method}(MainIsolatedPolicyTest.kt:1000001)\n'
               f'  at {owner}{method}(/private/MainIsolatedPolicyTest.kt:666)\n'
               f'  at {owner}{method}(Unknown Source)\n')
        result = diagnostics.safe_thread_dump(raw)
        for value in (':999', ':888', ':777', ':0', ':1000001', ':666', '/private', 'Secret.kt'):
            self.assertNotIn(value, result)
        self.assertIn(f'    at {owner}{method}\n', result)

    def test_thread_dump_accepts_exact_backtick_method_name_only(self):
        owner = 'ru.ozero.desktop.MainIsolatedPolicyTest.'
        method = 'Auto waits for Linux route evidence and never starts a second metadata request'
        raw = (f'  at {owner}{method}(MainIsolatedPolicyTest.kt:314)\n'
               f'  at {owner}{method} secret(MainIsolatedPolicyTest.kt:999)\n')
        self.assertEqual(
            f'    at {owner}Auto_waits_for_Linux_route_evidence_and_never_starts_a_second_metadata_request:314\n',
            diagnostics.safe_thread_dump(raw),
        )

    def test_capture_never_emits_worker_arguments_or_exception_details(self):
        listing = '11 worker.org.gradle.process.internal.worker.GradleWorkerMain Gradle Test Executor 1 /private/secret'
        dump = 'java.lang.Thread.State: WAITING\n  at java.lang.Thread.run(Thread.java:10)\n'
        with patch.object(watchdog, 'descendants', return_value={'11'}), \
             patch.object(watchdog, 'jcmd', side_effect=[listing, dump]):
            self.assertEqual('Thread state: WAITING\n    at java.lang.Thread.run\n', watchdog.capture(1))
        with patch.object(watchdog, 'jcmd', side_effect=OSError('/private/secret')):
            self.assertEqual('Thread dump unavailable\n', watchdog.capture(1))


class LinuxTestDiagnosticsTest(unittest.TestCase):
    def test_icon_fingerprint_is_bounded_and_class_scoped(self):
        digest = 'a' * 64
        event = {'class': 'ru.ozero.desktop.DesktopWindowIconEvidenceTest',
                 'message': f'OZERO_ICON_SHA256 width=64 height=64 sha256={digest}\n'
                            f'OZERO_ICON_SHA256 width=64 height=32 sha256={digest}\n'
                            f'OZERO_ICON_SHA256 width=64 height=64 sha256={digest} secret'}
        result = diagnostics.format_failure(event, set())
        self.assertEqual(1, result.count('LINUX_ICON_SHA256'))
        self.assertIn(f'LINUX_ICON_SHA256 width=64 height=64 sha256={digest}', result)
        self.assertNotIn('secret', result)
        event['class'] = 'ru.ozero.desktop.OtherTest'
        self.assertNotIn('LINUX_ICON_SHA256', diagnostics.format_failure(event, set()))

    def test_handover_counts_are_bounded_class_scoped_and_do_not_leak(self):
        event = {'class': 'ru.ozero.desktop.MainIsolatedHandoverPolicyTest',
                 'message': 'OZERO_HANDOVER_COUNTS group=request false=1 true=2 other=0 '
                            '==> expected: <private> but was: <secret>\n'
                            'OZERO_HANDOVER_COUNTS group=karing false=1 true=0 other=99\n'
                            'OZERO_HANDOVER_COUNTS group=request false=123 true=0 other=0\n'
                            'OZERO_HANDOVER_COUNTS group=request false=1 true=2 other=0 secret'}
        result = diagnostics.format_failure(event, set())
        self.assertIn('LINUX_HANDOVER_COUNTS group=request false=1 true=2 other=0', result)
        self.assertIn('LINUX_HANDOVER_COUNTS group=karing false=1 true=0 other=99', result)
        self.assertEqual(2, result.count('LINUX_HANDOVER_COUNTS'))
        self.assertNotIn('secret', result)
        event['class'] = 'ru.ozero.desktop.OtherTest'
        self.assertNotIn('LINUX_HANDOVER_COUNTS', diagnostics.format_failure(event, set()))

    def test_stdin_process_does_not_publish_exception_message(self):
        event = {'class': 'ru.ozero.desktop.DesktopWindowIconEvidenceTest',
                 'method_id': '012345abcdef', 'exception': 'java.lang.AssertionError',
                 'duration_ms': 9, 'frames': [], 'message': 'private/path and secret'}
        process = subprocess.run([sys.executable, '-I', '-B', str(SCRIPT)], input=json.dumps(event),
                                 text=True, capture_output=True, check=True)
        self.assertIn('LINUX_TEST_FAILURE class=ru.ozero.desktop.DesktopWindowIconEvidenceTest', process.stdout)
        self.assertNotIn('private', process.stdout + process.stderr)
        self.assertNotIn('secret', process.stdout + process.stderr)

    def test_route_timeout_reports_only_a_known_stage_for_the_native_session(self):
        marker = 'OZERO_ROUTE_TIMEOUT stage=CLOSED'
        event = {'class': 'ru.ozero.desktop.engines.singbox.BundledSingboxModernSessionsTest',
                 'message': marker}
        self.assertIn(marker, diagnostics.format_failure(event, set()))
        for message in (marker + ' private', 'OZERO_ROUTE_TIMEOUT stage=PRIVATE'):
            self.assertNotIn('OZERO_ROUTE_TIMEOUT', diagnostics.format_failure(dict(event, message=message), set()))
        self.assertNotIn(marker, diagnostics.format_failure(dict(event, **{'class': 'other'}), set()))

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

    def test_icon_brightness_diagnostics_are_bounded_and_class_scoped(self):
        event = {'class': 'ru.ozero.desktop.DesktopWindowIconEvidenceTest',
                 'message': 'OZERO_ICON_LOWER width=64 height=64 levels=100,80,60,40,20\n'
                            'OZERO_ICON_LOWER width=64 height=64 levels=100,80,60,40,4097\n'
                            'OZERO_ICON_LOWER width=64 height=64 levels=100,80,60,40,20 secret'}
        result = diagnostics.format_failure(event, set())
        self.assertEqual(1, result.count('LINUX_ICON_LOWER'))
        self.assertIn('LINUX_ICON_LOWER width=64 height=64 levels=100,80,60,40,20', result)
        self.assertNotIn('secret', result)
        event['class'] = 'ru.ozero.desktop.OtherTest'
        self.assertNotIn('LINUX_ICON_LOWER', diagnostics.format_failure(event, set()))
