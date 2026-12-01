import hashlib
import importlib.machinery
import importlib.util
import io
from pathlib import Path
import tempfile
import unittest
import urllib.error
from urllib.parse import parse_qs, urlsplit
from unittest import mock


STAGER_PATH = (
    Path(__file__).resolve().parents[1]
    / "scripts"
    / "native"
    / "masque"
    / "download_asset.py"
)
loader = importlib.machinery.SourceFileLoader("ozero_masque_asset_download", str(STAGER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
stager = importlib.util.module_from_spec(spec)
loader.exec_module(stager)


class MasqueAssetDownloadTest(unittest.TestCase):
    def test_expired_release_redirect_retries_with_fresh_url_and_checks_digest(self):
        contents = b"verified pinned MASQUE runtime archive"
        url = "https://github.com/Diniboy1123/usque/releases/download/v4.2.1/usque.zip"
        expired = urllib.error.HTTPError(url, 618, "jwt:expired", {}, None)

        with tempfile.TemporaryDirectory() as temporary:
            destination = Path(temporary) / "usque.zip"
            with mock.patch.object(
                stager.urllib.request,
                "urlopen",
                side_effect=[expired, io.BytesIO(contents)],
            ) as urlopen:
                stager.download_asset(url, destination, hashlib.sha256(contents).hexdigest())

            self.assertEqual(destination.read_bytes(), contents)
            self.assertEqual(urlopen.call_count, 2)
            original_request = urlopen.call_args_list[0].args[0]
            retry_request = urlopen.call_args_list[1].args[0]
            self.assertEqual(original_request.full_url, url)
            self.assertEqual(urlsplit(retry_request.full_url).path, urlsplit(url).path)
            retry_query = parse_qs(urlsplit(retry_request.full_url).query)
            self.assertEqual(len(retry_query["ozero_retry"]), 1)

    def test_permanent_http_error_is_not_retried(self):
        url = "https://www.wintun.net/builds/wintun-0.14.1.zip"
        forbidden = urllib.error.HTTPError(url, 403, "Forbidden", {}, None)

        with tempfile.TemporaryDirectory() as temporary:
            with mock.patch.object(stager.urllib.request, "urlopen", side_effect=forbidden) as urlopen:
                with self.assertRaises(urllib.error.HTTPError):
                    stager.download_asset(url, Path(temporary) / "wintun.zip", "0" * 64)

        urlopen.assert_called_once()

    def test_expired_release_redirect_is_retried_at_most_once(self):
        url = "https://github.com/Diniboy1123/usque/releases/download/v4.2.1/usque.zip"
        expired = urllib.error.HTTPError(url, 618, "jwt:expired", {}, None)

        with tempfile.TemporaryDirectory() as temporary:
            destination = Path(temporary) / "usque.zip"
            with mock.patch.object(
                stager.urllib.request,
                "urlopen",
                side_effect=[expired, expired],
            ) as urlopen:
                with self.assertRaises(urllib.error.HTTPError):
                    stager.download_asset(url, destination, "0" * 64)

            self.assertFalse(destination.exists())
            self.assertEqual(urlopen.call_count, 2)

    def test_hash_mismatch_does_not_retry_or_replace_destination(self):
        url = "https://github.com/Diniboy1123/usque/releases/download/v4.2.1/usque.zip"
        with tempfile.TemporaryDirectory() as temporary:
            destination = Path(temporary) / "usque.zip"
            destination.write_bytes(b"previous verified archive")
            with mock.patch.object(
                stager.urllib.request,
                "urlopen",
                return_value=io.BytesIO(b"unexpected archive"),
            ) as urlopen:
                with self.assertRaisesRegex(RuntimeError, "SHA-256 mismatch"):
                    stager.download_asset(url, destination, "0" * 64)

            self.assertEqual(destination.read_bytes(), b"previous verified archive")
            urlopen.assert_called_once()


if __name__ == "__main__":
    unittest.main()
