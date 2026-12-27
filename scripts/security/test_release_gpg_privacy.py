import os
from pathlib import Path
import subprocess
import tempfile
import unittest

WORKFLOW = Path(__file__).resolve().parents[2] / '.github/workflows/release.yml'
UID = 'Synthetic Person <fixture@example.test>'
LOCAL_PATH = '/home/private-user/.gnupg/private-keys-v1.d'


def step_script(name):
    text = WORKFLOW.read_text(encoding='utf-8')
    step = text.split(f'      - name: {name}\n', 1)[1].split('\n      - name:', 1)[0]
    lines = step.split('        run: |\n', 1)[1].splitlines()
    return '\n'.join(line[10:] for line in lines if line.startswith('          ')) + '\n'


class ReleaseGpgPrivacyTest(unittest.TestCase):
    def run_step(self, name, key='synthetic-key', gpg_exit=0):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            bin_dir = root / 'bin'
            bin_dir.mkdir()
            gpg = bin_dir / 'gpg'
            gpg.write_text(
                '#!/bin/sh\n'
                'cat > "$CAPTURE_INPUT"\n'
                'printf "%s\\n" "$*" > "$CAPTURE_ARGS"\n'
                'printf "%s\\n" "$SYNTHETIC_DIAGNOSTIC"\n'
                'printf "%s\\n" "$SYNTHETIC_DIAGNOSTIC" >&2\n'
                'exit "$GPG_EXIT"\n', encoding='utf-8'
            )
            gpg.chmod(0o755)
            (root / 'release-out').mkdir()
            (root / 'release-out' / 'fixture.apk').touch()
            env_file = root / 'github-env'
            env_file.touch()
            env = {
                **os.environ,
                'PATH': f'{bin_dir}:{os.environ["PATH"]}',
                'GITHUB_ENV': str(env_file),
                'GPG_PRIVATE_KEY': key,
                'GPG_PASSPHRASE': 'synthetic-passphrase',
                'CAPTURE_INPUT': str(root / 'input'),
                'CAPTURE_ARGS': str(root / 'args'),
                'SYNTHETIC_DIAGNOSTIC': f'{UID} {LOCAL_PATH}',
                'GPG_EXIT': str(gpg_exit),
            }
            result = subprocess.run(
                ['bash', '-e', '-o', 'pipefail', '-c', step_script(name)],
                cwd=root, env=env, capture_output=True, text=True, timeout=10,
            )
            output = result.stdout + result.stderr
            self.assertNotIn(UID, output)
            self.assertNotIn('fixture@example.test', output)
            self.assertNotIn(LOCAL_PATH, output)
            return result, env_file.read_text(), (root / 'input').read_text() if (root / 'input').exists() else None, (root / 'args').read_text() if (root / 'args').exists() else None

    def test_import_suppresses_diagnostics_and_sets_availability_only_on_success(self):
        result, environment, key, args = self.run_step('Import GPG key')
        self.assertEqual(0, result.returncode)
        self.assertEqual('GPG_AVAILABLE=true\n', environment)
        self.assertEqual('synthetic-key', key)
        self.assertIn('--import', args)

        result, environment, _, _ = self.run_step('Import GPG key', gpg_exit=2)
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn('GPG_AVAILABLE=true', environment)
        self.assertIn('GPG key import failed', result.stderr + result.stdout)

    def test_missing_key_still_skips_signing(self):
        result, environment, key, _ = self.run_step('Import GPG key', key='')
        self.assertEqual(0, result.returncode)
        self.assertEqual('GPG_AVAILABLE=false\n', environment)
        self.assertIsNone(key)

    def test_signing_suppresses_diagnostics_and_preserves_failure(self):
        result, _, password, args = self.run_step('GPG-sign APKs')
        self.assertEqual(0, result.returncode)
        self.assertEqual('synthetic-passphrase\n', password)
        self.assertIn('--detach-sign', args)
        self.assertIn('fixture.apk.asc', args)

        result, _, _, _ = self.run_step('GPG-sign APKs', gpg_exit=2)
        self.assertNotEqual(0, result.returncode)
        self.assertIn('GPG signing failed', result.stderr + result.stdout)


if __name__ == '__main__':
    unittest.main()
