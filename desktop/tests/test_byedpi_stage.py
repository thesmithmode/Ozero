import hashlib
import io
import importlib.machinery
import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import urllib.error
from urllib.parse import parse_qs, urlsplit


STAGER_PATH = (
    Path(__file__).resolve().parents[1]
    / "scripts"
    / "native"
    / "byedpi"
    / "stage.py"
)
loader = importlib.machinery.SourceFileLoader("ozero_byedpi_stage", str(STAGER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
stager = importlib.util.module_from_spec(spec)
loader.exec_module(stager)


class ByeDpiStageDownloadTest(unittest.TestCase):
    def test_transient_service_failure_retries_but_still_checks_archive_pin(self):
        url = "https://github.com/hufrea/byedpi/archive.zip"
        spec = {"archive_name": "archive.zip", "archive_url": url,
                "archive_size": 1, "archive_sha256": "0" * 64}
        failure = urllib.error.HTTPError(url, 503, "overloaded", {}, io.BytesIO())
        with tempfile.TemporaryDirectory() as directory, \
                mock.patch.object(stager.urllib.request, "urlopen", side_effect=[failure, io.BytesIO(b"x")]) as opened, \
                mock.patch.object(stager.time, "sleep") as pause:
            with self.assertRaisesRegex(RuntimeError, "SHA-256 mismatch"):
                stager.download_archive("windows-x86_64", spec, Path(directory))
            self.assertEqual(2, opened.call_count)
            self.assertTrue(failure.closed)
            pause.assert_called_once_with(1)

    def test_download_retries_are_bounded_and_forbidden_is_final(self):
        url = "https://github.com/hufrea/byedpi/archive.zip"
        for code, attempts in ((502, 3), (503, 3), (504, 3), (403, 1), (404, 1)):
            failures = [urllib.error.HTTPError(url, code, "failed", {}, io.BytesIO()) for _ in range(attempts)]
            with self.subTest(code=code), mock.patch.object(stager.time, "sleep") as pause, \
                    mock.patch.object(stager.urllib.request, "urlopen", side_effect=failures) as opened:
                with self.assertRaises(urllib.error.HTTPError) as raised:
                    stager.open_asset(url)
                self.assertIs(raised.exception, failures[-1])
                self.assertEqual(attempts, opened.call_count)
                self.assertEqual(attempts - 1, pause.call_count)

    def test_expired_release_redirect_is_retried_with_a_fresh_query(self):
        contents = b"verified pinned ByeDPI archive"
        first_url = "https://github.com/hufrea/byedpi/releases/download/v1/archive.zip?source=ci"
        specification = {
            "archive_name": "archive.zip",
            "archive_url": first_url,
            "archive_size": len(contents),
            "archive_sha256": hashlib.sha256(contents).hexdigest(),
        }
        expired_redirect = urllib.error.HTTPError(first_url, 618, "jwt:expired", {}, None)

        def download(url, destination, expected_size):
            if url == first_url:
                raise expired_redirect
            destination.write_bytes(contents)
            return len(contents), hashlib.sha256(contents).hexdigest()

        with tempfile.TemporaryDirectory() as directory:
            with mock.patch.object(stager, "download", side_effect=download) as mocked_download:
                archive = stager.download_archive(
                    "windows-x86_64", specification, Path(directory)
                )
                self.assertEqual(archive.read_bytes(), contents)
                self.assertEqual(mocked_download.call_count, 2)
                retry_url = mocked_download.call_args.args[0]
                self.assertEqual(urlsplit(retry_url).path, urlsplit(first_url).path)
                retry_query = parse_qs(urlsplit(retry_url).query)
                self.assertEqual(retry_query["source"], ["ci"])
                self.assertTrue(retry_query["ozero_retry"][0].isdigit())

    def test_rejects_non_expiry_http_errors_without_retrying(self):
        specification = {
            "archive_name": "archive.zip",
            "archive_url": "https://github.com/hufrea/byedpi/archive.zip",
            "archive_size": 1,
            "archive_sha256": "0" * 64,
        }
        forbidden = urllib.error.HTTPError(
            specification["archive_url"], 403, "Forbidden", {}, None
        )

        with tempfile.TemporaryDirectory() as directory:
            with mock.patch.object(stager, "download", side_effect=forbidden) as mocked_download:
                with self.assertRaises(urllib.error.HTTPError):
                    stager.download_archive(
                        "windows-x86_64", specification, Path(directory)
                    )

        mocked_download.assert_called_once()

    def test_rechecks_pinned_digest_after_expired_redirect_retry(self):
        contents = b"unexpected archive"
        url = "https://github.com/hufrea/byedpi/archive.zip"
        specification = {
            "archive_name": "archive.zip",
            "archive_url": url,
            "archive_size": len(contents),
            "archive_sha256": "0" * 64,
        }
        expired_redirect = urllib.error.HTTPError(url, 618, "jwt:expired", {}, None)

        def download(retry_url, destination, expected_size):
            if retry_url == url:
                raise expired_redirect
            destination.write_bytes(contents)
            return len(contents), hashlib.sha256(contents).hexdigest()

        with tempfile.TemporaryDirectory() as directory:
            with mock.patch.object(stager, "download", side_effect=download):
                with self.assertRaisesRegex(RuntimeError, "SHA-256 mismatch"):
                    stager.download_archive(
                        "windows-x86_64", specification, Path(directory)
                    )


if __name__ == "__main__":
    unittest.main()
