import hashlib
import io
import importlib.machinery
import importlib.util
import os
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
    @unittest.skipUnless(hasattr(os, "O_NOFOLLOW"), "Local source checkout is used on Linux")
    def test_linux_license_comes_from_pinned_checkout_without_network(self):
        contents = b"fixture MIT license\n"
        digest = hashlib.sha1(f"blob {len(contents)}\0".encode("ascii") + contents).hexdigest()
        manifest = {"license": {"url": "https://invalid.example/LICENSE", "git_blob_sha1": digest}}
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "upstream" / "LICENSE"
            source.parent.mkdir()
            source.write_bytes(contents)
            with mock.patch.object(stager, "stage_linux_source", return_value=source) as build, \
                    mock.patch.object(stager, "open_asset", side_effect=AssertionError("unexpected network")):
                target = stager.stage_target("linux-x86_64", {}, manifest, root)
            build.assert_called_once()
            self.assertEqual(contents, (target / "LICENSE").read_bytes())

    @unittest.skipUnless(hasattr(os, "O_NOFOLLOW"), "Local source checkout is used on Linux")
    def test_source_license_rejects_tampering_links_and_size_without_publishing(self):
        contents = b"fixture MIT license\n"
        digest = hashlib.sha1(f"blob {len(contents)}\0".encode("ascii") + contents).hexdigest()
        manifest = {"license": {"url": "https://invalid.example/LICENSE", "git_blob_sha1": digest}}
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            output, source = root / "output", root / "LICENSE"
            output.mkdir()
            for data in (b"tampered", b"", b"x" * (stager.MAX_LICENSE_SIZE + 1)):
                source.write_bytes(data)
                with self.subTest(size=len(data)), self.assertRaises(RuntimeError):
                    stager.stage_license(manifest, output, source)
                self.assertFalse((output / "LICENSE").exists())
            source.unlink()
            target = root / "actual"
            target.write_bytes(contents)
            source.symlink_to(target)
            with self.assertRaisesRegex(RuntimeError, "regular file"):
                stager.stage_license(manifest, output, source)
            self.assertFalse((output / "LICENSE").exists())

    def test_windows_license_download_still_requires_the_same_git_blob_pin(self):
        contents = b"fixture MIT license\n"
        digest = hashlib.sha1(f"blob {len(contents)}\0".encode("ascii") + contents).hexdigest()
        manifest = {"license": {"url": "https://example.invalid/LICENSE", "git_blob_sha1": digest}}
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory)
            with mock.patch.object(stager, "open_asset", return_value=io.BytesIO(contents)) as download:
                stager.stage_license(manifest, output)
            download.assert_called_once_with(manifest["license"]["url"])
            self.assertEqual(contents, (output / "LICENSE").read_bytes())
            (output / "LICENSE").unlink()
            with mock.patch.object(stager, "open_asset", return_value=io.BytesIO(b"different")), \
                    self.assertRaisesRegex(RuntimeError, "pinned upstream"):
                stager.stage_license(manifest, output)
            self.assertFalse((output / "LICENSE").exists())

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

    def test_rejects_invalid_archive_pins_before_opening_url(self):
        specification = {
            "archive_name": "archive.zip",
            "archive_url": "https://example.invalid/archive.zip",
            "archive_size": 1,
            "archive_sha256": "0" * 64,
        }
        cases = (
            ("archive_name", "../archive.zip", "archive name is unsafe"),
            ("archive_size", True, "archive size is invalid"),
            ("archive_sha256", "A" * 64, "archive SHA-256 is invalid"),
        )
        with tempfile.TemporaryDirectory() as directory, mock.patch.object(stager, "open_asset") as opened:
            for key, value, message in cases:
                with self.subTest(key=key), self.assertRaisesRegex(RuntimeError, message):
                    stager.download_archive("windows-x86_64", {**specification, key: value}, Path(directory))
        opened.assert_not_called()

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
