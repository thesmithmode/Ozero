import importlib.util
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / 'scripts/linux_vpn_evidence.py'
spec = importlib.util.spec_from_file_location('linux_vpn_evidence', SCRIPT)
evidence = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = evidence
spec.loader.exec_module(evidence)


def record(message, component='engine', level='INFO'):
    return f'2026-12-26T01:02:03.123Z {level} [{component}] {message}'


def proof(engine='WARP', policy='warp', subject='karing', status='confirmed', *,
          run='a123456789ab', attempt=1, step=1, path='single', component=None):
    return record(f'proof run={run} attempt={attempt} step={step} engineId={engine} '
                  f'policyEngine={policy} path={path} subject={subject} status={status}',
                  component or evidence.LABELS.get(engine, 'Auto'))


def phase(outcome='begin', *, run='a123456789ab', attempt=1, component='WARP'):
    name = 'PREPARING' if outcome == 'begin' else 'VERIFYING'
    level = 'WARN' if outcome in ('failed', 'rejected') else 'INFO'
    return record(f'connect phase={name} outcome={outcome} attempt={attempt} run={run} elapsedMs=4',
                  component, level)


def success(engine='WARP', *, run='a123456789ab', attempt=1):
    policy = engine.lower()
    return [phase(run=run, attempt=attempt, component=evidence.LABELS[engine]),
            proof(engine, policy, run=run, attempt=attempt),
            proof(engine, policy, 'https', 'confirmed', run=run, attempt=attempt, step=2),
            proof(engine, policy, 'restore', 'finish_skipped', run=run, attempt=attempt, step=3),
            phase('completed', run=run, attempt=attempt, component=evidence.LABELS[engine])]


class EvidenceTests(unittest.TestCase):
    def test_each_engine_requires_its_own_single_attempt(self):
        lines = []
        for index, engine in enumerate(evidence.ENGINES, 1):
            lines.extend(success(engine, attempt=index))
        self.assertEqual(set(evidence.ENGINES), evidence.evaluate(lines))

    def test_async_record_order_is_sorted_by_step(self):
        lines = success()
        self.assertEqual({'WARP'}, evidence.evaluate([lines[2], lines[4], lines[0], lines[3], lines[1]]))

    def test_different_attempts_or_runs_cannot_be_combined(self):
        lines = success()
        for replacement in (
            proof(subject='https', run='b123456789ab', step=2),
            proof(subject='https', attempt=2, step=2),
        ):
            changed = lines.copy()
            changed[2] = replacement
            self.assertEqual(set(), evidence.evaluate(changed))

    def test_chain_and_wrong_engine_never_count(self):
        lines = success('BYEDPI')
        lines[1] = proof('BYEDPI', 'byedpi-singbox', path='chain')
        lines[2] = proof('BYEDPI', 'byedpi-singbox', 'https', step=2, path='chain')
        self.assertEqual(set(), evidence.evaluate(lines))
        lines = success('WARP')
        lines[2] = proof('WARP', 'singbox', 'https', step=2)
        self.assertEqual(set(), evidence.evaluate(lines))
        lines[1] = proof('OTHER', 'warp')
        lines[2] = proof('OTHER', 'warp', 'https', step=2)
        self.assertEqual(set(), evidence.evaluate(lines))

    def test_failure_rollback_cancellation_and_contradiction_are_not_success(self):
        for subject, status in [('restore', 'confirmed'), ('restore', 'failed'),
                                ('https', 'probe_failed'), ('karing', 'unconfirmed')]:
            lines = success()
            lines.append(proof(subject=subject, status=status, step=4))
            self.assertEqual(set(), evidence.evaluate(lines), (subject, status))
        for outcome in ('failed', 'cancelled', 'rejected', 'cancel_requested'):
            self.assertEqual(set(), evidence.evaluate(success() + [phase(outcome)]), outcome)
        self.assertEqual(set(), evidence.evaluate(success()[:-1]))

    def test_missing_reordered_or_duplicate_steps_are_unconfirmed(self):
        lines = success()
        self.assertEqual(set(), evidence.evaluate([lines[0], lines[2], lines[3], lines[4]]))
        self.assertEqual(set(), evidence.evaluate(lines + [lines[1]]))
        lines[1] = proof(subject='karing', step=2)
        lines[2] = proof(subject='https', step=1)
        self.assertEqual(set(), evidence.evaluate(lines))
        lines = success()
        lines[2] = proof(subject='https', step=2, component='another')
        self.assertEqual(set(), evidence.evaluate(lines))

    def test_malformed_and_unknown_status_are_rejected(self):
        for bad in ('proof run=abc', proof(status='not_a_status').split('] ', 1)[1],
                    proof(path='unknown').split('] ', 1)[1]):
            with self.assertRaises(evidence.EvidenceError):
                evidence.evaluate(success() + [record(bad)])
        self.assertEqual({'WARP'}, evidence.evaluate(success() + [record('connect phase=SELECTION outcome=cancelled')]))

    def test_old_phase_records_are_ignored_and_attempt_ids_are_run_scoped(self):
        old = [record('connect phase=VERIFYING outcome=failed code=START_FAILED cleanup=true '
                      'attempt=1 elapsedMs=3', 'WARP', 'WARN'),
               record('connect phase=PREPARING outcome=begin attempt=1 elapsedMs=1', 'WARP')]
        current = success(run='a123456789ab')
        current += [phase('failed', run='b123456789ab')]
        self.assertEqual({'WARP'}, evidence.evaluate(old + current))
        self.assertEqual(('a123456789ab', 1), evidence.summarize(old + current)['WARP'][0])

    def test_phase_component_verification_and_safe_failure_code(self):
        lines = success()
        lines[-1] = lines[-1].replace('phase=VERIFYING', 'phase=STARTING')
        self.assertEqual(set(), evidence.evaluate(lines))
        lines = success()
        lines[-1] = lines[-1].replace('[WARP]', '[FPTN]')
        self.assertEqual(set(), evidence.evaluate(lines))
        failed = record('connect phase=VERIFYING outcome=failed <redacted-token> cleanup=true '
                        'attempt=1 run=a123456789ab elapsedMs=9', 'WARP', 'WARN')
        self.assertEqual(set(), evidence.evaluate(success() + [failed]))

    def test_explanations_are_per_attempt_without_combining(self):
        self.assertEqual('нет попытки', evidence.summarize([])['WARP'][1])
        self.assertEqual('Karing не подтверждён', evidence.summarize([phase()])['WARP'][1])
        self.assertEqual('HTTPS не подтверждён после Karing',
                         evidence.summarize([phase(), proof()])['WARP'][1])
        self.assertEqual('попытка не завершена или итог противоречив',
                         evidence.summarize(success()[:-1])['WARP'][1])

    def test_default_path_uses_only_absolute_xdg_state(self):
        self.assertEqual(Path('/state/ozero/logs/desktop.log'),
                         evidence.default_log({'XDG_STATE_HOME': '/state'}, '/home/test'))
        self.assertEqual(Path('/home/test/.local/state/ozero/logs/desktop.log'),
                         evidence.default_log({'XDG_STATE_HOME': 'relative'}, '/home/test'))

    def test_rotation_and_cli_do_not_print_private_log_lines(self):
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / 'desktop.log'
            lines = success()
            log.with_name(log.name + '.1').write_text('\n'.join(lines[:2]) + '\n', encoding='utf-8')
            log.write_text('\n'.join(lines[2:]) + '\nPRIVATE_SAMPLE_VALUE\n', encoding='utf-8')
            self.assertEqual({'WARP'}, evidence.evaluate(evidence.read_logs(log)))
            result = subprocess.run([sys.executable, str(SCRIPT), '--file', str(log)],
                                    capture_output=True, text=True, check=False)
            self.assertEqual(1, result.returncode)
            self.assertIn('WARP: подтверждено run=a123456789ab attempt=1', result.stdout)
            self.assertNotIn('PRIVATE_SAMPLE_VALUE', result.stdout + result.stderr)
            self.assertNotIn(str(log), result.stdout + result.stderr)

    def test_cli_all_confirmed_and_malformed_returns_fixed_errors(self):
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / 'desktop.log'
            lines = []
            for index, engine in enumerate(evidence.ENGINES, 1):
                lines.extend(success(engine, attempt=index))
            log.write_text('\n'.join(lines) + '\n', encoding='utf-8')
            result = subprocess.run([sys.executable, str(SCRIPT), '--file', str(log)],
                                    capture_output=True, text=True, check=False)
            self.assertEqual(0, result.returncode)
            self.assertEqual(8, result.stdout.count('подтверждено'))
            log.write_text(record('proof PRIVATE_SAMPLE_VALUE') + '\n', encoding='utf-8')
            result = subprocess.run([sys.executable, str(SCRIPT), '--file', str(log)],
                                    capture_output=True, text=True, check=False)
            self.assertEqual(2, result.returncode)
            self.assertNotIn('PRIVATE_SAMPLE_VALUE', result.stdout + result.stderr)
            self.assertNotIn(str(log), result.stdout + result.stderr)

    def test_unreadable_or_nonregular_input_is_not_silently_accepted(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'desktop.log'
            with self.assertRaises(evidence.EvidenceError):
                evidence.read_logs(path)
            path.write_bytes(b'\xff')
            with self.assertRaises(evidence.EvidenceError):
                evidence.read_logs(path)
            path.unlink()
            path.symlink_to(directory)
            with self.assertRaises(evidence.EvidenceError):
                evidence.read_logs(path)


if __name__ == '__main__':
    unittest.main()
