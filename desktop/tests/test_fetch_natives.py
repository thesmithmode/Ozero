from __future__ import annotations

import hashlib
import importlib.util
import json
import stat
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock


SCRIPT = Path(__file__).resolve().parents[1] / "scripts/native/fetch-natives.py"
SPEC = importlib.util.spec_from_file_location("fetch_natives", SCRIPT)
fetch_natives = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(fetch_natives)


class FetchNativesTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        fetch_natives.REPOSITORY_ROOT = self.root
        self.sha = "a" * 40

    def test_native_assets_fetch_when_unrelated_workflow_jobs_failed(self):
        archives, artifacts = self.build_artifacts("linux")
        expected_run = {
            "id": 321,
            "name": fetch_natives.WORKFLOW_NAME,
            "path": fetch_natives.WORKFLOW_PATH,
            "head_sha": self.sha,
            "status": "completed",
            "conclusion": "failure",
        }
        with mock.patch.object(fetch_natives, "gh", side_effect=self.gh_mock("linux", expected_run, artifacts, archives)):
            fetch_natives.fetch("321", self.sha, "linux")

        native = self.root / "desktop/src/main/resources/native"
        self.assertEqual(b"linux-x86_64/hev-socks5-tunnel", (native / "linux-x86_64/hev-socks5-tunnel").read_bytes())
        self.assertTrue((native / "linux-x86_64/hev-socks5-tunnel").stat().st_mode & 0o100)
        self.assertEqual(b"keep", (native / "windows-x86_64/keep.txt").read_bytes())

    def test_bad_artifact_digest_leaves_existing_resources_untouched(self):
        archives, artifacts = self.build_artifacts("linux")
        artifacts[0]["digest"] = "sha256:" + "0" * 64
        expected_run = {
            "id": 321,
            "name": fetch_natives.WORKFLOW_NAME,
            "path": fetch_natives.WORKFLOW_PATH,
            "head_sha": self.sha,
            "status": "completed",
            "conclusion": "success",
        }
        native = self.root / "desktop/src/main/resources/native"
        existing = native / "linux-x86_64/hev-socks5-tunnel"
        existing.parent.mkdir(parents=True)
        existing.write_bytes(b"existing runtime")

        with mock.patch.object(fetch_natives, "gh", side_effect=self.gh_mock("linux", expected_run, artifacts, archives)):
            with self.assertRaises(fetch_natives.FetchError):
                fetch_natives.fetch("321", self.sha, "linux")

        self.assertEqual(b"existing runtime", existing.read_bytes())

    def test_run_must_match_the_requested_source_sha(self):
        native = self.root / "desktop/src/main/resources/native/linux-x86_64/hev-socks5-tunnel"
        native.parent.mkdir(parents=True)
        native.write_bytes(b"existing runtime")
        run = {
            "id": 321,
            "name": fetch_natives.WORKFLOW_NAME,
            "path": fetch_natives.WORKFLOW_PATH,
            "head_sha": "b" * 40,
            "status": "completed",
            "conclusion": "success",
        }

        def fake_gh(arguments, *, output=None):
            if arguments[:2] == ["repo", "view"]:
                return b'{"nameWithOwner":"sample/Ozero"}'
            return json.dumps(run).encode()

        with mock.patch.object(fetch_natives, "gh", side_effect=fake_gh):
            with self.assertRaises(fetch_natives.FetchError):
                fetch_natives.fetch("321", self.sha, "linux")

        self.assertEqual(b"existing runtime", native.read_bytes())

    def test_duplicate_artifact_name_is_rejected(self):
        archives, artifacts = self.build_artifacts("linux")
        artifacts.append(dict(artifacts[0]))
        run = self.valid_run()
        with mock.patch.object(fetch_natives, "gh", side_effect=self.gh_mock("linux", run, artifacts, archives)):
            with self.assertRaises(fetch_natives.FetchError):
                fetch_natives.fetch("321", self.sha, "linux")

    def test_local_zip_fixtures_still_require_live_metadata_and_digest(self):
        archives, artifacts = self.build_artifacts("linux")
        archive_dir = self.root / "archive-downloads"
        archive_dir.mkdir()
        for artifact, contents in zip(artifacts, archives.values()):
            (archive_dir / f"{artifact['name']}.zip").write_bytes(contents)
        metadata_gh = self.gh_mock("linux", self.valid_run(conclusion="failure"), artifacts, archives)

        def fake_gh(arguments, *, output=None):
            if arguments[-1].endswith("/zip"):
                raise AssertionError("local archive mode must not request archive redirects")
            return metadata_gh(arguments, output=output)

        with mock.patch.object(fetch_natives, "gh", side_effect=fake_gh):
            fetch_natives.fetch("321", self.sha, "linux", archive_dir)

        native = self.root / "desktop/src/main/resources/native"
        self.assertEqual(
            b"linux-x86_64/hev-socks5-tunnel",
            (native / "linux-x86_64/hev-socks5-tunnel").read_bytes(),
        )

    def test_bad_local_zip_digest_does_not_publish_or_replace_existing_resources(self):
        archives, artifacts = self.build_artifacts("linux")
        archive_dir = self.root / "archive-downloads"
        archive_dir.mkdir()
        for artifact in artifacts:
            contents = archives[artifact["id"]]
            if artifact is artifacts[0]:
                contents += b"changed after metadata digest was recorded"
            (archive_dir / f"{artifact['name']}.zip").write_bytes(contents)
        native = self.root / "desktop/src/main/resources/native"
        existing = native / "linux-x86_64/hev-socks5-tunnel"
        existing.parent.mkdir(parents=True)
        existing.write_bytes(b"existing runtime")
        metadata_gh = self.gh_mock("linux", self.valid_run(), artifacts, archives)

        def fake_gh(arguments, *, output=None):
            if arguments[-1].endswith("/zip"):
                raise AssertionError("local archive mode must not request archive redirects")
            return metadata_gh(arguments, output=output)

        with mock.patch.object(fetch_natives, "gh", side_effect=fake_gh):
            with self.assertRaises(fetch_natives.FetchError):
                fetch_natives.fetch("321", self.sha, "linux", archive_dir)

        self.assertEqual(b"existing runtime", existing.read_bytes())

    def test_failed_platform_native_job_is_rejected_even_when_artifacts_exist(self):
        archives, artifacts = self.build_artifacts("linux")
        run = self.valid_run(conclusion="failure")
        jobs = self.native_jobs("linux")
        jobs[0]["conclusion"] = "failure"
        native = self.root / "desktop/src/main/resources/native/linux-x86_64/hev-socks5-tunnel"
        native.parent.mkdir(parents=True)
        native.write_bytes(b"existing runtime")
        gh_mock = self.gh_mock("linux", run, artifacts, archives, jobs=jobs)
        with mock.patch.object(fetch_natives, "gh", side_effect=gh_mock):
            with self.assertRaises(fetch_natives.FetchError):
                fetch_natives.fetch("321", self.sha, "linux")
        self.assertEqual(b"existing runtime", native.read_bytes())

    def test_oversized_reported_artifact_is_rejected_before_download(self):
        archives, artifacts = self.build_artifacts("linux")
        artifacts[0]["size_in_bytes"] = fetch_natives.MAX_REPORTED_ARTIFACT_BYTES + 1
        gh_mock = self.gh_mock("linux", self.valid_run(), artifacts, archives)
        with mock.patch.object(fetch_natives, "gh", side_effect=gh_mock) as mocked_gh:
            with self.assertRaises(fetch_natives.FetchError):
                fetch_natives.fetch("321", self.sha, "linux")
        self.assertFalse(any("/zip" in call.args[0][-1] for call in mocked_gh.call_args_list))

    def test_archive_paths_cannot_escape_component_allowlist(self):
        with tempfile.TemporaryDirectory() as directory:
            archive_path = Path(directory) / "fixture.zip"
            with zipfile.ZipFile(archive_path, "w") as archive:
                archive.writestr("../outside", b"bad")
            digest = hashlib.sha256(archive_path.read_bytes()).hexdigest()
            with self.assertRaises(fetch_natives.FetchError):
                fetch_natives.extract_artifact(
                    archive_path,
                    digest,
                    Path(directory) / "stage",
                    "singbox/linux-x86_64",
                    {"singbox/linux-x86_64/sing-box"},
                )

    def test_archive_paths_reject_windows_unsafe_names(self):
        for suffix in ("bad:name", "trailing.", "trailing ", "CON.txt", "COM1"):
            with self.subTest(suffix=suffix):
                with self.assertRaises(fetch_natives.FetchError):
                    fetch_natives.validate_member(f"singbox/windows-x86_64/{suffix}", "singbox/windows-x86_64")

    def test_archive_rejects_symlink_type_surprises(self):
        with tempfile.TemporaryDirectory() as directory:
            archive_path = Path(directory) / "fixture.zip"
            item = zipfile.ZipInfo("singbox/linux-x86_64/sing-box")
            item.external_attr = (stat.S_IFLNK | 0o777) << 16
            with zipfile.ZipFile(archive_path, "w") as archive:
                archive.writestr(item, b"target")
            digest = hashlib.sha256(archive_path.read_bytes()).hexdigest()
            with self.assertRaises(fetch_natives.FetchError):
                fetch_natives.extract_artifact(
                    archive_path,
                    digest,
                    Path(directory) / "stage",
                    "singbox/linux-x86_64",
                    {"singbox/linux-x86_64/sing-box"},
                )

    def build_artifacts(self, platform):
        archives = {}
        artifacts = []
        base_id = 800
        for index, (component, (prefix, _, required)) in enumerate(fetch_natives.PLATFORMS[platform].items()):
            artifact_id = base_id + index
            archive_path = self.root / f"{component}.zip"
            archive_path.parent.mkdir(parents=True, exist_ok=True)
            with zipfile.ZipFile(archive_path, "w") as archive:
                for path in sorted(required):
                    archive.writestr(path, path.encode())
            contents = archive_path.read_bytes()
            archives[artifact_id] = contents
            artifacts.append({
                "id": artifact_id,
                "name": fetch_natives.artifact_name(platform, component),
                "expired": False,
                "digest": "sha256:" + hashlib.sha256(contents).hexdigest(),
                "size_in_bytes": len(contents),
            })
        native = self.root / "desktop/src/main/resources/native/windows-x86_64/keep.txt"
        native.parent.mkdir(parents=True)
        native.write_bytes(b"keep")
        return archives, artifacts

    def valid_run(self, conclusion="success"):
        return {
            "id": 321,
            "name": fetch_natives.WORKFLOW_NAME,
            "path": fetch_natives.WORKFLOW_PATH,
            "head_sha": self.sha,
            "status": "completed",
            "conclusion": conclusion,
        }

    def native_jobs(self, platform):
        prefix = "Linux native — " if platform == "linux" else "Windows native — "
        return [
            {"name": prefix + component, "status": "completed", "conclusion": "success"}
            for component in fetch_natives.PLATFORMS[platform]
        ]

    def gh_mock(self, platform, run, artifacts, archives, jobs=None):
        jobs = self.native_jobs(platform) if jobs is None else jobs

        def fake_gh(arguments, *, output=None):
            if arguments[:2] == ["repo", "view"]:
                return b'{"nameWithOwner":"sample/Ozero"}'
            endpoint = arguments[-1]
            if endpoint.endswith("/jobs?per_page=100&filter=latest"):
                return json.dumps({"jobs": jobs}).encode()
            if endpoint.endswith("/actions/runs/321/artifacts?per_page=100"):
                return json.dumps({"artifacts": artifacts}).encode()
            if "/actions/runs/321" in endpoint and "/artifacts" not in endpoint:
                return json.dumps(run).encode()
            artifact_id = int(endpoint.split("/artifacts/")[1].split("/")[0])
            output.write_bytes(archives[artifact_id])
            return b""

        return fake_gh


if __name__ == "__main__":
    unittest.main()
