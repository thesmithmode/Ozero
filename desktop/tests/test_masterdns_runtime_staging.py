import hashlib
import importlib.machinery
import importlib.util
import io
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import urllib.error


STAGER_PATH = Path(__file__).resolve().parents[1] / "scripts" / "native" / "masterdns" / "stage.py"
loader = importlib.machinery.SourceFileLoader("ozero_masterdns_stage", str(STAGER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
stager = importlib.util.module_from_spec(spec)
loader.exec_module(stager)


class MasterDnsRuntimeStagingTest(unittest.TestCase):
    def test_license_download_retries_transient_http_error(self):
        payload = b"pinned license"
        transient_error = urllib.error.HTTPError("https://example.invalid/license", 618, "jwt:expired", None, None)

        with mock.patch.object(stager.urllib.request, "urlopen", side_effect=[transient_error, io.BytesIO(payload)]) as urlopen, \
             mock.patch.object(stager.time, "sleep"):
            self.assertEqual(stager.download_bytes("https://example.invalid/license"), payload)

        self.assertEqual(urlopen.call_count, 2)

    def test_archive_download_retries_and_still_verifies_size_and_hash(self):
        payload = b"pinned archive"
        transient_error = urllib.error.HTTPError("https://example.invalid/archive", 618, "jwt:expired", None, None)
        specification = {
            "archive_name": "client.zip",
            "archive_url": "https://example.invalid/archive",
            "archive_size": len(payload),
            "archive_sha256": hashlib.sha256(payload).hexdigest(),
        }

        with tempfile.TemporaryDirectory() as directory, \
             mock.patch.object(stager.urllib.request, "urlopen", side_effect=[transient_error, io.BytesIO(payload)]) as urlopen, \
             mock.patch.object(stager.time, "sleep"):
            archive = stager.download_archive("windows-x86_64", specification, Path(directory))

            self.assertEqual(archive.read_bytes(), payload)

        self.assertEqual(urlopen.call_count, 2)

    def test_archive_integrity_mismatch_is_not_retried_or_accepted(self):
        payload = b"untrusted archive"
        specification = {
            "archive_name": "client.zip",
            "archive_url": "https://example.invalid/archive",
            "archive_size": len(payload),
            "archive_sha256": "0" * 64,
        }

        with tempfile.TemporaryDirectory() as directory, \
             mock.patch.object(stager.urllib.request, "urlopen", return_value=io.BytesIO(payload)) as urlopen:
            with self.assertRaisesRegex(RuntimeError, "SHA-256 mismatch"):
                stager.download_archive("windows-x86_64", specification, Path(directory))

        urlopen.assert_called_once()


if __name__ == "__main__":
    unittest.main()
