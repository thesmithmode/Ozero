import hashlib
import importlib.machinery
import importlib.util
import io
import json
import tempfile
import unittest
import urllib.error
import urllib.parse
from contextlib import redirect_stdout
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
    def test_copy_overlay_stages_windows_fixture_from_test_sources(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            client = root / "src/fptn-client"
            client.mkdir(parents=True)
            (client / "CMakeLists.txt").write_text("project(test)\n")
            stage.copy_overlay(root)
            fixture = Path(__file__).parent / "native/fptn/windows_packet_fixture.cpp"
            self.assertEqual((client / "host_api" / fixture.name).read_bytes(), fixture.read_bytes())
            self.assertFalse((stage.OVERLAY / fixture.name).exists())

    def test_native_time_patch_disables_default_ntp_network_access(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            time_dir = root / "src/fptn-protocol-lib/time"
            time_dir.mkdir(parents=True)
            header = time_dir / "time_provider.h"
            implementation = time_dir / "time_provider.cpp"
            header.write_text(
                '  explicit TimeProvider(\n'
                '      NtpServers servers = {\n'
                '        {"pool.ntp.org", 123},\n'
                '        {"ru.pool.ntp.org", 123},\n'
                '        {"ntp.ix.ru", 123}\n'
                '      });',
                encoding="utf-8",
            )
            implementation.write_text(
                '  ntp_thread_ = std::thread([this] {\n'
                '    const std::scoped_lock lock(mutex_);\n'
                '    Refresh();\n'
                '  });',
                encoding="utf-8",
            )

            stage.patch_local_time_source(root)

            self.assertIn("NtpServers servers = {}", header.read_text(encoding="utf-8"))
            self.assertNotIn("pool.ntp.org", header.read_text(encoding="utf-8"))
            self.assertIn(
                "if (!servers_.empty())",
                implementation.read_text(encoding="utf-8"),
            )
            with self.assertRaises(RuntimeError):
                stage.patch_local_time_source(root)

    def test_windows_build_profile_matches_native_cpp_standard(self):
        self.assertEqual(
            stage.conan_build_profile_args("windows-x86_64"),
            ["-s:b", "compiler.cppstd=17"],
        )

    def test_linux_build_profile_keeps_existing_settings(self):
        self.assertEqual(stage.conan_build_profile_args("linux-x86_64"), [])

    def test_conan_package_count_requires_binary_revisions(self):
        listing = {
            "Local Cache": {
                "fmt/12.1.0": {
                    "revisions": {
                        "recipe-revision": {
                            "packages": {
                                "package-id": {"revisions": {"package-revision": {}}},
                                "empty-package": {"revisions": {}},
                            }
                        }
                    }
                }
            }
        }

        self.assertEqual(stage.conan_package_count(json.dumps(listing)), 1)
        self.assertEqual(stage.conan_package_count("{}"), 0)
        self.assertEqual(stage.conan_package_count("not-json"), 0)

    def test_command_capture_keeps_json_stdout_separate_from_status_stderr(self):
        result = stage.subprocess.CompletedProcess(
            args=["conan", "list"],
            returncode=0,
            stdout='{"Local Cache": {}}',
            stderr="Found 0 packages",
        )
        with mock.patch.object(stage.subprocess, "run", return_value=result):
            output = stage.run(
                ["conan", "list"],
                capture_output=True,
                capture_stderr=True,
            )

        self.assertEqual(output, '{"Local Cache": {}}')

    def test_conan_cache_manifest_detects_archive_corruption(self):
        with tempfile.TemporaryDirectory() as temporary:
            archive = Path(temporary) / "conan-cache.tgz"
            archive.write_bytes(b"valid cache")
            self.assertTrue(stage.write_conan_cache_manifest(archive))
            self.assertTrue(stage.verify_conan_cache_archive(archive))

            archive.write_bytes(b"corrupt cache")
            self.assertFalse(stage.verify_conan_cache_archive(archive))

    def test_conan_cache_archive_rejects_symlinks(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            source = root / "source.tgz"
            archive = root / "conan-cache.tgz"
            source.write_bytes(b"valid cache")
            archive.symlink_to(source)

            self.assertFalse(stage.verify_conan_cache_archive(archive))

    def test_cache_restore_checks_integrity_and_rejects_empty_packages(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            archive = root / "conan-cache.tgz"
            home = root / "conan-home"
            archive.write_bytes(b"valid cache")
            stage.write_conan_cache_manifest(archive)
            listing = json.dumps({"Local Cache": {}})
            with mock.patch.object(stage, "run", side_effect=["", "", listing]) as run:
                self.assertFalse(
                    stage.restore_conan_dependency_cache(archive, home, {})
                )

            self.assertEqual(run.call_args_list[0].args[0][1:3], ["cache", "restore"])
            self.assertEqual(run.call_args_list[1].args[0][1:3], ["cache", "check-integrity"])
            self.assertEqual(run.call_args_list[2].args[0][1:3], ["list", "*:*#*"])
            self.assertFalse(home.exists())

    def test_cache_save_uses_binary_package_pattern_and_skips_empty_listings(self):
        with tempfile.TemporaryDirectory() as temporary:
            archive = Path(temporary) / "conan-cache.tgz"
            with mock.patch.object(stage, "run", return_value='{"Local Cache": {}}') as run:
                self.assertFalse(stage.save_conan_dependency_cache(archive, {}))

            self.assertEqual(run.call_args.args[0], ["conan", "list", "*:*#*", "--format=json"])
            self.assertFalse(archive.exists())

    def test_cache_save_archives_a_nonempty_package_list(self):
        listing = {
            "Local Cache": {
                "fmt/12.1.0": {
                    "revisions": {
                        "recipe-revision": {
                            "packages": {
                                "package-id": {"revisions": {"package-revision": {}}}
                            }
                        }
                    }
                }
            }
        }

        with tempfile.TemporaryDirectory() as temporary:
            archive = Path(temporary) / "conan-cache.tgz"

            def conan_run(args, **kwargs):
                if args[1] == "list":
                    return json.dumps(listing)
                if args[1:3] == ["cache", "save"]:
                    Path(args[-1]).write_bytes(b"valid archive")
                return ""

            with mock.patch.object(stage, "run", side_effect=conan_run) as run:
                self.assertTrue(stage.save_conan_dependency_cache(archive, {}))

            self.assertTrue(stage.verify_conan_cache_archive(archive))
            self.assertEqual(
                run.call_args_list[1].args[0][2:5],
                ["save", "*:*", "--no-source"],
            )

    def test_pinned_cci_recipes_are_exported_after_source_pin_validation(self):
        cci_commit = "a" * 40
        fmt_sha = "b" * 64
        re2_sha = "c" * 64
        pins = {
            "conan": {
                "conanCenterIndex": {
                    "repository": "https://github.com/conan-io/conan-center-index.git",
                    "commit": cci_commit,
                },
                "recipes": {
                    "fmt": {"version": "12.1.0", "source": "fmt.zip"},
                    "re2": {"version": "20251105", "source": "re2.tar.gz"},
                },
                "sources": {
                    "fmt.zip": {
                        "url": "https://github.com/fmtlib/fmt/releases/fmt.zip",
                        "sha256": fmt_sha,
                    },
                    "re2.tar.gz": {
                        "url": "https://github.com/google/re2/releases/re2.tar.gz",
                        "sha256": re2_sha,
                    },
                },
            }
        }
        with tempfile.TemporaryDirectory() as temporary:
            cci_root = Path(temporary)
            fmt_recipe = cci_root / "recipes/fmt/all"
            re2_recipe = cci_root / "recipes/re2/all"
            fmt_recipe.mkdir(parents=True)
            re2_recipe.mkdir(parents=True)
            for recipe in (fmt_recipe, re2_recipe):
                (recipe / "conanfile.py").write_text("class Recipe: pass", encoding="utf-8")
            (fmt_recipe / "conandata.yml").write_text(
                f'sources:\n  "12.1.0":\n    url: "{pins["conan"]["sources"]["fmt.zip"]["url"]}"\n'
                f'    sha256: "{fmt_sha}"\n',
                encoding="utf-8",
            )
            (re2_recipe / "conandata.yml").write_text(
                f'sources:\n  "20251105":\n    url: "{pins["conan"]["sources"]["re2.tar.gz"]["url"]}"\n'
                f'    sha256: "{re2_sha}"\n',
                encoding="utf-8",
            )
            with mock.patch.object(stage, "PINS", pins), mock.patch.object(
                stage,
                "git_checkout",
                return_value=cci_root,
            ) as git_checkout, mock.patch.object(stage, "run") as run:
                stage.stage_pinned_conan_recipes(cci_root / "checkout", {})

        git_checkout.assert_called_once_with(
            "https://github.com/conan-io/conan-center-index.git",
            cci_commit,
            cci_root / "checkout",
        )
        self.assertEqual(run.call_count, 2)
        self.assertEqual(
            run.call_args_list[0].args[0][1:5],
            ["export", str(fmt_recipe), "--name=fmt", "--version=12.1.0"],
        )
        self.assertEqual(
            run.call_args_list[1].args[0][1:5],
            ["export", str(re2_recipe), "--name=re2", "--version=20251105"],
        )
        self.assertTrue(
            all(call.args[0][-1] == "--no-remote" for call in run.call_args_list)
        )

    def test_pinned_cci_recipe_source_mismatch_fails_before_export(self):
        wrong_sha = "d" * 64
        pins = {
            "conan": {
                "conanCenterIndex": {
                    "repository": "https://github.com/conan-io/conan-center-index.git",
                    "commit": "a" * 40,
                },
                "recipes": {"fmt": {"version": "12.1.0", "source": "fmt.zip"}},
                "sources": {
                    "fmt.zip": {
                        "url": "https://github.com/fmtlib/fmt/releases/fmt.zip",
                        "sha256": "b" * 64,
                    }
                },
            }
        }
        with tempfile.TemporaryDirectory() as temporary:
            cci_root = Path(temporary)
            recipe = cci_root / "recipes/fmt/all"
            recipe.mkdir(parents=True)
            (recipe / "conanfile.py").write_text("class Recipe: pass", encoding="utf-8")
            (recipe / "conandata.yml").write_text(
                'sources:\n  "12.1.0":\n'
                '    url: "https://github.com/fmtlib/fmt/releases/fmt.zip"\n'
                f'    sha256: "{wrong_sha}"\n',
                encoding="utf-8",
            )
            with mock.patch.object(stage, "PINS", pins), mock.patch.object(
                stage,
                "git_checkout",
                return_value=cci_root,
            ), mock.patch.object(stage, "run") as run:
                with self.assertRaisesRegex(RuntimeError, "does not match"):
                    stage.stage_pinned_conan_recipes(cci_root / "checkout", {})

        run.assert_not_called()

    def test_source_cache_path_uses_conan_global_core_configuration(self):
        with tempfile.TemporaryDirectory() as temporary:
            cache_root = Path(temporary) / "conan source cache"
            arguments = stage.conan_source_cache_core_conf_args(cache_root)

            self.assertEqual(arguments[0], "--core-conf")
            self.assertEqual(
                arguments[1],
                f"core.sources:download_cache={cache_root.resolve()}",
            )
            self.assertTrue(Path(arguments[1].split("=", 1)[1]).is_absolute())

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

    def test_transient_transport_errors_retry_with_fresh_urls_and_safe_logs(self):
        archive = b"verified Conan source archive"
        digest = hashlib.sha256(archive).hexdigest()
        source_url = "https://github.com/example/project/releases/download/1/source.zip"
        failures = [
            urllib.error.URLError(TimeoutError("socket timed out")),
            ConnectionResetError("connection reset"),
        ]
        output = io.StringIO()
        with tempfile.TemporaryDirectory() as temporary:
            cache_path = Path(temporary) / "s" / digest
            with mock.patch.object(
                stage.urllib.request,
                "urlopen",
                side_effect=[*failures, io.BytesIO(archive)],
            ) as urlopen, redirect_stdout(output):
                stage.download_conan_source(
                    "source.zip",
                    source_url,
                    len(archive),
                    digest,
                    cache_path,
                )

            request_urls = [call.args[0] for call in urlopen.call_args_list]
            self.assertEqual(len(request_urls), 3)
            self.assertEqual(len(set(request_urls)), 3)
            self.assertEqual(cache_path.read_bytes(), archive)
            self.assertIn(f"{len(archive)} bytes", output.getvalue())
            self.assertIn(digest[:12], output.getvalue())
            self.assertNotIn(source_url, output.getvalue())

    def test_transient_transport_retries_fail_closed_after_the_attempt_limit(self):
        digest = hashlib.sha256(b"pinned archive").hexdigest()
        source_url = "https://github.com/example/project/releases/download/1/source.zip"
        failures = [
            urllib.error.URLError(TimeoutError("socket timed out"))
            for _ in range(3)
        ]
        with tempfile.TemporaryDirectory() as temporary:
            cache_path = Path(temporary) / "s" / digest
            with mock.patch.object(
                stage.urllib.request,
                "urlopen",
                side_effect=failures,
            ) as urlopen:
                with self.assertRaises(RuntimeError) as raised:
                    stage.download_conan_source(
                        "source.zip",
                        source_url,
                        len(b"pinned archive"),
                        digest,
                        cache_path,
                    )

            self.assertEqual(urlopen.call_count, stage.CONAN_SOURCE_DOWNLOAD_ATTEMPTS)
            self.assertNotIn(source_url, str(raised.exception))
            self.assertFalse(cache_path.exists())

    def test_prefetch_phase_log_contains_no_pinned_url(self):
        archive = b"verified Conan source archive"
        digest = hashlib.sha256(archive).hexdigest()
        source_url = "https://github.com/example/project/releases/download/1/source.zip"
        output = io.StringIO()
        pins = {
            "conan": {
                "sources": {
                    "source.zip": {
                        "url": source_url,
                        "size": len(archive),
                        "sha256": digest,
                    }
                }
            }
        }
        with tempfile.TemporaryDirectory() as temporary:
            with mock.patch.object(stage, "PINS", pins), mock.patch.object(
                stage.urllib.request,
                "urlopen",
                return_value=io.BytesIO(archive),
            ), redirect_stdout(output):
                stage.stage_conan_source_cache(Path(temporary))

        self.assertIn("FPTN phase: pinned Conan source prefetch", output.getvalue())
        self.assertIn("Verified Conan source: source.zip", output.getvalue())
        self.assertIn(f"{len(archive)} bytes", output.getvalue())
        self.assertIn(digest[:12], output.getvalue())
        self.assertNotIn(source_url, output.getvalue())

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
