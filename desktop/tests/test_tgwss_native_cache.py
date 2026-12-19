import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
VERIFIER = ROOT / "desktop/scripts/native/tgwss-underlay/verify.py"
SOURCE = ROOT / "desktop/windows/tgwss-underlay/main_windows.go"
WORKFLOW = ROOT / ".github/workflows/desktop.yml"
RELAY = ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/vpn/windows/WindowsTelegramUnderlayRelay.kt"


class TgwssNativeCacheTest(unittest.TestCase):
    def test_source_pin_and_key_cover_helper(self):
        digest = hashlib.sha256(SOURCE.read_bytes()).hexdigest()
        self.assertIn(digest, RELAY.read_text(encoding="utf-8"))
        keys = [line for line in WORKFLOW.read_text(encoding="utf-8").splitlines()
                if 'key: ozero-native-' in line and 'matrix.component' in line]
        self.assertTrue(any("desktop/windows/tgwss-underlay/main_windows.go" in key for key in keys))

    def test_verifier_rejects_stale_source_and_corrupt_binary(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            source = directory / "source.go"
            source.write_bytes(b"source")
            binary = directory / "ozero-tgwss-underlay.exe"
            binary.write_bytes(b"binary")
            manifest = directory / "source-manifest.json"
            data = dict(version=1, toolchain="go1.25.14",
                        sourceSha256=hashlib.sha256(b"source").hexdigest(),
                        binarySha256=hashlib.sha256(b"binary").hexdigest())
            manifest.write_text(json.dumps(data))
            def verify():
                return subprocess.run([sys.executable, str(VERIFIER), "--source", str(source),
                                       "--directory", str(directory)], capture_output=True).returncode
            self.assertEqual(0, verify())
            source.write_bytes(b"changed")
            self.assertNotEqual(0, verify())
            source.write_bytes(b"source")
            binary.write_bytes(b"corrupt")
            self.assertNotEqual(0, verify())


if __name__ == "__main__":
    unittest.main()
