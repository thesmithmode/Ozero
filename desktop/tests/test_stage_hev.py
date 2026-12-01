import hashlib
import importlib.machinery
import importlib.util
from io import BytesIO
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import urllib.error
import urllib.parse


SCRIPT_PATH = Path(__file__).resolve().parents[1] / "scripts" / "native" / "stage-hev.py"
loader = importlib.machinery.SourceFileLoader("hev_stager", str(SCRIPT_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
hev_stager = importlib.util.module_from_spec(spec)
loader.exec_module(hev_stager)


class HevStagerTest(unittest.TestCase):
    def test_http_618_retries_with_cache_buster_and_verifies_pinned_sha256(self):
        archive = b"pinned hev release archive"
        requests = []
        failure = urllib.error.HTTPError(
            hev_stager.LINUX_URL,
            618,
            "expired redirect",
            None,
            None,
        )

        def urlopen(request, timeout):
            requests.append(request)
            self.assertEqual(timeout, 90)
            if len(requests) == 1:
                raise failure
            query = urllib.parse.parse_qs(urllib.parse.urlsplit(request.full_url).query)
            self.assertEqual(query.get("ozero_retry"), ["123"])
            return BytesIO(archive)

        with tempfile.TemporaryDirectory() as directory:
            destination = Path(directory) / "hev-linux"
            with mock.patch.object(hev_stager.time, "time_ns", return_value=123), \
                 mock.patch.object(hev_stager.urllib.request, "urlopen", side_effect=urlopen):
                hev_stager.download(
                    hev_stager.LINUX_URL,
                    hashlib.sha256(archive).hexdigest(),
                    destination,
                )

            self.assertEqual(len(requests), 2)
            self.assertEqual(destination.read_bytes(), archive)

    def test_non_618_http_error_is_not_retried(self):
        failure = urllib.error.HTTPError(
            hev_stager.LINUX_URL,
            404,
            "not found",
            None,
            None,
        )
        with tempfile.TemporaryDirectory() as directory:
            destination = Path(directory) / "hev-linux"
            with mock.patch.object(hev_stager.urllib.request, "urlopen", side_effect=failure) as urlopen:
                with self.assertRaises(urllib.error.HTTPError):
                    hev_stager.download(hev_stager.LINUX_URL, "0" * 64, destination)

            urlopen.assert_called_once()
            self.assertFalse(destination.exists())

    def test_checksum_mismatch_discards_downloaded_archive(self):
        with tempfile.TemporaryDirectory() as directory:
            destination = Path(directory) / "hev-linux"
            with mock.patch.object(
                hev_stager.urllib.request,
                "urlopen",
                return_value=BytesIO(b"unexpected archive"),
            ):
                with self.assertRaisesRegex(RuntimeError, "SHA-256 mismatch"):
                    hev_stager.download(hev_stager.LINUX_URL, "0" * 64, destination)

            self.assertFalse(destination.exists())


if __name__ == "__main__":
    unittest.main()
