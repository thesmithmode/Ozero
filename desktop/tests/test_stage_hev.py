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
            hev_stager.WINDOWS_URL,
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
                    hev_stager.WINDOWS_URL,
                    hashlib.sha256(archive).hexdigest(),
                    destination,
                )

            self.assertEqual(len(requests), 2)
            self.assertEqual(destination.read_bytes(), archive)

    def test_partial_read_timeout_restarts_the_download_and_hash_from_zero(self):
        archive = b"complete pinned archive"

        class TimedOutResponse(BytesIO):
            def read(self, size):
                if self.tell():
                    raise TimeoutError("timed out reading the release")
                return super().read(size)

        with tempfile.TemporaryDirectory() as directory:
            destination = Path(directory) / "hev-windows.zip"
            with mock.patch.object(
                hev_stager.urllib.request, "urlopen",
                side_effect=[TimedOutResponse(b"partial"), BytesIO(archive)],
            ) as urlopen:
                hev_stager.download(hev_stager.WINDOWS_URL, hashlib.sha256(archive).hexdigest(), destination)

            self.assertEqual(urlopen.call_count, 2)
            self.assertEqual(destination.read_bytes(), archive)

    def test_connect_timeouts_are_bounded_but_other_url_errors_fail_immediately(self):
        for reason, attempts in [(TimeoutError("connect timed out"), 2), (OSError("not a timeout"), 1)]:
            with self.subTest(reason=reason), tempfile.TemporaryDirectory() as directory:
                destination = Path(directory) / "hev-windows.zip"
                with mock.patch.object(
                    hev_stager.urllib.request, "urlopen", side_effect=urllib.error.URLError(reason),
                ) as urlopen:
                    with self.assertRaises(urllib.error.URLError):
                        hev_stager.download(hev_stager.WINDOWS_URL, "0" * 64, destination)

                self.assertEqual(urlopen.call_count, attempts)
                self.assertFalse(destination.exists())

    def test_non_618_http_error_is_not_retried(self):
        failure = urllib.error.HTTPError(
            hev_stager.WINDOWS_URL,
            404,
            "not found",
            None,
            None,
        )
        with tempfile.TemporaryDirectory() as directory:
            destination = Path(directory) / "hev-linux"
            with mock.patch.object(hev_stager.urllib.request, "urlopen", side_effect=failure) as urlopen:
                with self.assertRaises(urllib.error.HTTPError):
                    hev_stager.download(hev_stager.WINDOWS_URL, "0" * 64, destination)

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
                    hev_stager.download(hev_stager.WINDOWS_URL, "0" * 64, destination)

            self.assertFalse(destination.exists())

    def test_linux_build_pins_source_and_expands_alt_signal_stack(self):
        with tempfile.TemporaryDirectory() as directory:
            build_root = Path(directory)
            source = build_root / "hev-socks5-tunnel-source"
            detector = source / hev_stager.LINUX_STACK_DETECTOR
            commands = []
            def run(args, **_kwargs):
                commands.append(args)
                if args[:2] == ["git", "clone"]:
                    source_path = Path(args[-1])
                    detector_path = source_path / hev_stager.LINUX_STACK_DETECTOR
                    detector_path.parent.mkdir(parents=True)
                    detector_path.write_text(
                        "struct _HevTaskStackDetector {\n    char stack[SIGSTKSZ];\n};\n"
                        "    ss.ss_size = SIGSTKSZ;\n",
                        encoding="utf-8",
                    )
                if args[0] == "make":
                    executable = source / "bin" / "hev-socks5-tunnel"
                    executable.parent.mkdir()
                    executable.write_bytes(b"HEV runtime")
            with mock.patch.object(hev_stager.subprocess, "run", side_effect=run):
                executable = hev_stager.build_linux_runtime(build_root)

            self.assertEqual(b"HEV runtime", executable.read_bytes())
            self.assertTrue(any(hev_stager.LINUX_SOURCE_COMMIT in command for command in commands))
            self.assertIn(f"char stack[{hev_stager.LINUX_ALT_STACK_BYTES}]", detector.read_text(encoding="utf-8"))
            self.assertIn("ss.ss_size = sizeof (self->stack);", detector.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
