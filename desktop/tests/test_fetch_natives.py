from __future__ import annotations

import hashlib
import importlib.util
import json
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

    def test_fetch_verifies_run_sha_and_artifact_hash_before_publishing(self):
        archives, artifacts = self.build_artifacts("linux")
        expected_run = {
            "id": 321,
            "name": fetch_natives.WORKFLOW_NAME,
            "path": fetch_natives.WORKFLOW_PATH,
            "head_sha": self.sha,
            "status": "completed",
            "conclusion": "success",
        }

        def fake_gh(arguments, *, output=None):
            if arguments[:2] == ["repo", "view"]:
                return b'{"nameWithOwner":"sample/Ozero"}'
            endpoint = arguments[-1]
            if "/actions/runs/321" in endpoint and "/artifacts" not in endpoint:
                return json.dumps(expected_run).encode()
            if endpoint.endswith("/actions/runs/321/artifacts"):
                return json.dumps({"artifacts": artifacts}).encode()
            artifact_id = int(endpoint.split("/artifacts/")[1].split("/")[0])
            output.write_bytes(archives[artifact_id])
            return b""

        with mock.patch.object(fetch_natives, "gh", side_effect=fake_gh):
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

        def fake_gh(arguments, *, output=None):
            if arguments[:2] == ["repo", "view"]:
                return b'{"nameWithOwner":"sample/Ozero"}'
            endpoint = arguments[-1]
            if "/actions/runs/321" in endpoint and "/artifacts" not in endpoint:
                return json.dumps(expected_run).encode()
            if endpoint.endswith("/actions/runs/321/artifacts"):
                return json.dumps({"artifacts": artifacts}).encode()
            artifact_id = int(endpoint.split("/artifacts/")[1].split("/")[0])
            output.write_bytes(archives[artifact_id])
            return b""

        with mock.patch.object(fetch_natives, "gh", side_effect=fake_gh):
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
            })
        native = self.root / "desktop/src/main/resources/native/windows-x86_64/keep.txt"
        native.parent.mkdir(parents=True)
        native.write_bytes(b"keep")
        return archives, artifacts


if __name__ == "__main__":
    unittest.main()
