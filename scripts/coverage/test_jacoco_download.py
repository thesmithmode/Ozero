import os
import subprocess
import tempfile
import unittest
from pathlib import Path


SCRIPT = Path(__file__).resolve().parents[2] / '.github/scripts/download-jacoco-cli.sh'


class JacocoDownloadTest(unittest.TestCase):
    def run_download(self, mode):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            log = root / 'calls'
            curl = root / 'curl'
            curl.write_text('''#!/bin/sh
printf '%s\\n' "$*" >> "$FAKE_LOG"
case "$FAKE_MODE:$*" in
  fallback:*repo.maven.apache.org*) exit 22 ;;
  failed:*) exit 22 ;;
esac
while [ "$1" != --output ]; do shift; done
printf jar > "$2"
''')
            curl.chmod(0o755)
            checksum = root / 'sha256sum'
            checksum.write_text('''#!/bin/sh
[ "$FAKE_MODE" != corrupt ]
''')
            checksum.chmod(0o755)
            output = root / 'jacoco.jar'
            output.write_text('stale')
            env = dict(os.environ, PATH=f'{root}:{os.environ["PATH"]}', FAKE_LOG=str(log), FAKE_MODE=mode)
            result = subprocess.run(['bash', str(SCRIPT), str(output)], env=env, capture_output=True, text=True)
            return result, log.read_text().splitlines(), output.read_text() if output.exists() else None

    def test_primary_failure_uses_verified_mirror(self):
        result, calls, output = self.run_download('fallback')
        self.assertEqual(result.returncode, 0)
        self.assertEqual(output, 'jar')
        self.assertEqual(len(calls), 2)
        self.assertIn('repo.maven.apache.org', calls[0])
        self.assertIn('maven-central.storage-download.googleapis.com', calls[1])

    def test_corrupt_or_unavailable_artifact_is_not_retained(self):
        for mode in ('corrupt', 'failed'):
            with self.subTest(mode=mode):
                result, calls, output = self.run_download(mode)
                self.assertEqual(result.returncode, 0)
                self.assertEqual(len(calls), 2)
                self.assertIsNone(output)
                self.assertIn('marked incomplete', result.stdout)
