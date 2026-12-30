import hashlib
import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import zipfile


SCRIPT = Path(__file__).resolve().parents[2] / "engine-gfvpn/prepare-sdk.py"
SPEC = importlib.util.spec_from_file_location("prepare_sdk", SCRIPT)
SDK = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(SDK)


class PrepareSdkTest(unittest.TestCase):
    def test_verified_entries_are_published_only_after_all_checks_pass(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            apk = root / "fixture.apk"
            destination = root / "output/sdk"
            with zipfile.ZipFile(apk, "w") as archive:
                archive.writestr("classes.dex", b"dex")
                archive.writestr("lib/arm64-v8a/libgojni.so", b"native")
            entries = {
                "classes.dex": ("classes.dex", hashlib.sha256(b"dex").hexdigest()),
                "lib/arm64-v8a/libgojni.so": ("libgojni.so", hashlib.sha256(b"native").hexdigest()),
            }
            with mock.patch.object(SDK, "APK_SHA", hashlib.sha256(apk.read_bytes()).hexdigest()), mock.patch.object(SDK, "ENTRIES", entries):
                entries["lib/arm64-v8a/libgojni.so"] = ("libgojni.so", "0" * 64)
                with self.assertRaisesRegex(ValueError, "SDK entry SHA-256 mismatch"):
                    SDK.prepare(apk, destination)
                self.assertFalse(destination.exists())
                entries["lib/arm64-v8a/libgojni.so"] = ("libgojni.so", hashlib.sha256(b"native").hexdigest())
                SDK.prepare(apk, destination)
                self.assertEqual(b"dex", (destination / "classes.dex").read_bytes())
                self.assertEqual(b"native", (destination / "libgojni.so").read_bytes())
                self.assertEqual(0o400, (destination / "libgojni.so").stat().st_mode & 0o777)
                with self.assertRaisesRegex(ValueError, "Destination must not already exist"):
                    SDK.prepare(apk, destination)
