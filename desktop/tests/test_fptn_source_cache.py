import hashlib
import importlib.machinery
import importlib.util
import io
import tempfile
import unittest
import urllib.error
import urllib.parse
from pathlib import Path
from unittest import mock


STAGER_PATH = (
    Path(__file__).resolve().parents[1]
    / "scripts"
    / "native"
    / "fptn"
    / "stage.py"
)
loader = importlib.machinery.SourceFileLoader("ozero_fptn_stage", str(STAGER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
stage = importlib.util.module_from_spec(spec)
loader.exec_module(stage)


class FptnSourceCacheTest(unittest.TestCase):
    def test_downloads_and_caches_only_the_pinned_archive(self):
        archive = b"verified Conan source archive"
        digest = hashlib.sha256(archive).hexdigest()
        with tempfile.TemporaryDirectory() as temporary:
            cache_path = Path(temporary) / "s" / digest
            with mock.patch.object(
                stage.urllib.request,
                "urlopen",
                return_value=io.BytesIO(archive),
            ) as urlopen:
                stage.download_conan_source(
                    "source.zip",
                    "https://github.com/example/project/releases/download/1/source.zip",
                    len(archive),
                    digest,
                    cache_path,
                )

            self.assertEqual(cache_path.read_bytes(), archive)
            request_url = urlopen.call_args.args[0]
            query = urllib.parse.parse_qs(urllib.parse.urlsplit(request_url).query)
            self.assertEqual(len(query["ozero-cache-bust"][0]), 32)

    def test_expired_release_redirect_uses_a_fresh_url(self):
        archive = b"verified Conan source archive"
        digest = hashlib.sha256(archive).hexdigest()
        expired = urllib.error.HTTPError(
            "https://github.com/example/project/releases/download/1/source.zip",
            618,
            "expired redirect",
            {},
            None,
        )
        with tempfile.TemporaryDirectory() as temporary:
            cache_path = Path(temporary) / "s" / digest
            with mock.patch.object(
                stage.urllib.request,
                "urlopen",
                side_effect=[expired, io.BytesIO(archive)],
            ) as urlopen:
                stage.download_conan_source(
                    "source.zip",
                    "https://github.com/example/project/releases/download/1/source.zip",
                    len(archive),
                    digest,
                    cache_path,
                )

            request_urls = [call.args[0] for call in urlopen.call_args_list]
            self.assertNotEqual(request_urls[0], request_urls[1])
            self.assertEqual(cache_path.read_bytes(), archive)

    def test_replaces_a_corrupt_local_source_cache_entry(self):
        archive = b"verified Conan source archive"
        digest = hashlib.sha256(archive).hexdigest()
        with tempfile.TemporaryDirectory() as temporary:
            cache_path = Path(temporary) / "s" / digest
            cache_path.parent.mkdir()
            cache_path.write_bytes(b"corrupt cached archive")
            with mock.patch.object(
                stage.urllib.request,
                "urlopen",
                return_value=io.BytesIO(archive),
            ) as urlopen:
                stage.download_conan_source(
                    "source.zip",
                    "https://github.com/example/project/releases/download/1/source.zip",
                    len(archive),
                    digest,
                    cache_path,
                )

            urlopen.assert_called_once()
            self.assertEqual(cache_path.read_bytes(), archive)

    def test_rejects_archive_that_never_matches_the_pinned_hash(self):
        archive = b"wrong archive"
        digest = hashlib.sha256(b"right archive").hexdigest()
        with tempfile.TemporaryDirectory() as temporary:
            cache_path = Path(temporary) / "s" / digest
            with mock.patch.object(
                stage.urllib.request,
                "urlopen",
                side_effect=[io.BytesIO(archive) for _ in range(3)],
            ) as urlopen:
                with self.assertRaisesRegex(RuntimeError, "verification failed"):
                    stage.download_conan_source(
                        "source.zip",
                        "https://github.com/example/project/releases/download/1/source.zip",
                        len(archive),
                        digest,
                        cache_path,
                    )

            self.assertEqual(urlopen.call_count, 3)
            self.assertFalse(cache_path.exists())


if __name__ == "__main__":
    unittest.main()
