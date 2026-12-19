import hashlib
import importlib.util
import io
import tempfile
import unittest
import urllib.error
from pathlib import Path
from unittest.mock import patch

STAGE_PATH = Path(__file__).parents[1] / "scripts/native/singbox/stage.py"
SPEC = importlib.util.spec_from_file_location("singbox_stage", STAGE_PATH)
stage = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(stage)


class FailingRead(io.BytesIO):
    def read(self, size=-1):
        if self.tell():
            raise TimeoutError("read timed out")
        return super().read(size)


class SingboxStageRetryTest(unittest.TestCase):
    def setUp(self):
        self.payload = b"verified archive bytes"
        self.specification = {
            "archive_name": "runtime.zip",
            "archive_url": "https://example.invalid/runtime.zip",
            "archive_size": len(self.payload),
            "archive_sha256": hashlib.sha256(self.payload).hexdigest(),
        }
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)

    def download(self, side_effect):
        with patch.object(stage.time, "sleep"), patch.object(
            stage.urllib.request, "urlopen", side_effect=side_effect
        ) as opener:
            result = stage.download_archive("test", self.specification, self.directory)
        return result, opener

    def test_retries_urlopen_timeout_then_verifies_download(self):
        result, opener = self.download([
            urllib.error.URLError(TimeoutError("handshake timed out")),
            io.BytesIO(self.payload),
        ])
        self.assertEqual(2, opener.call_count)
        self.assertEqual(self.payload, result.read_bytes())

    def test_retries_timeout_while_reading_and_restarts_file(self):
        result, opener = self.download([FailingRead(b"partial"), io.BytesIO(self.payload)])
        self.assertEqual(2, opener.call_count)
        self.assertEqual(self.payload, result.read_bytes())

    def test_does_not_retry_integrity_failure(self):
        self.specification["archive_sha256"] = "0" * 64
        with patch.object(stage.urllib.request, "urlopen", return_value=io.BytesIO(self.payload)) as opener:
            with self.assertRaisesRegex(RuntimeError, "SHA-256 mismatch"):
                stage.download_archive("test", self.specification, self.directory)
        self.assertEqual(1, opener.call_count)

    def test_rejects_oversized_archive_without_retry_or_writing_extra_bytes(self):
        class OversizedRead(io.BytesIO):
            def read(self, size=-1):
                if self.tell() == len(self.getvalue()):
                    return b"extra"
                return super().read(len(self.getvalue()))

        with patch.object(stage.urllib.request, "urlopen", return_value=OversizedRead(self.payload)) as opener:
            with self.assertRaisesRegex(RuntimeError, "exceeds its manifest size"):
                stage.download_archive("test", self.specification, self.directory)
        self.assertEqual(1, opener.call_count)
        self.assertEqual(self.payload, (self.directory / "runtime.zip").read_bytes())

    def test_permanent_url_error_is_not_retried(self):
        failure = urllib.error.URLError("permanent failure")
        with patch.object(stage.urllib.request, "urlopen", side_effect=failure) as opener:
            with self.assertRaises(urllib.error.URLError):
                stage.download_archive("test", self.specification, self.directory)
        self.assertEqual(1, opener.call_count)

    def test_caps_transient_timeout_attempts(self):
        timeout = urllib.error.URLError(TimeoutError("handshake timed out"))
        with patch.object(stage.time, "sleep"), patch.object(
            stage.urllib.request, "urlopen", side_effect=timeout
        ) as opener:
            with self.assertRaises(urllib.error.URLError):
                stage.download_archive("test", self.specification, self.directory)
        self.assertEqual(3, opener.call_count)


if __name__ == "__main__":
    unittest.main()
