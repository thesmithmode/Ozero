import hashlib
import importlib.util
import json
import os
import subprocess
from pathlib import Path
import tempfile
import unittest
import zipfile
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location("urnetwork_runtime_reuse", ROOT / ".github/scripts/urnetwork-runtime-reuse.py")
REUSE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(REUSE)


def digest(data):
    return hashlib.sha256(data).hexdigest()


class UrnetworkRuntimeReuseTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)
        self.stager = self.directory / "stager"
        self.stager.mkdir()
        for name in ("stage.py", "lock.json", "ozero_bootstrap_dns_test.go", "ozero_control_pins.go",
                     "ozero_control_pins_cgo.go", "ozero_control_pins_test.go", "ozero_provider_ready.go",
                     "ozero_provider_ready_cgo.go", "ozero_provider_ready_test.go", "ozero_provide.go",
                     "ozero_provide_cgo.go", "ozero_provide_test.go", "ozero_registration_cgo.go"):
            (self.stager / name).write_bytes(name.encode())
        binary, license_text, notices = b"fixture binary", b"license", b"notices"
        self.manifest = {
            "schemaVersion": 1, "target": "linux-x86_64",
            "stager": {"scriptSha256": digest(b"stage.py"), "lockSha256": digest(b"lock.json")},
            "buildInputs": {"sourceFiles": {
                "urnetworkBootstrapDnsTestSha256": digest(b"ozero_bootstrap_dns_test.go"),
                "urnetworkControlPinsSdkSha256": digest(b"ozero_control_pins.go"),
                "urnetworkControlPinsCgoSha256": digest(b"ozero_control_pins_cgo.go"),
                "urnetworkControlPinsTestSha256": digest(b"ozero_control_pins_test.go"),
                "urnetworkProviderSnapshotSdkSha256": digest(b"ozero_provider_ready.go"),
                "urnetworkProviderSnapshotCgoSha256": digest(b"ozero_provider_ready_cgo.go"),
                "urnetworkProviderSnapshotTestSha256": digest(b"ozero_provider_ready_test.go"),
                "urnetworkProvideSdkSha256": digest(b"ozero_provide.go"),
                "urnetworkProvideCgoSha256": digest(b"ozero_provide_cgo.go"),
                "urnetworkProvideTestSha256": digest(b"ozero_provide_test.go"),
                "urnetworkRegistrationCgoSha256": digest(b"ozero_registration_cgo.go"),
            }},
            "artifact": {"file": "libURnetworkSdk.so", "sha256": digest(binary), "sizeBytes": len(binary)},
            "sdk": {"licenseSha256": digest(license_text)},
            "notices": {"file": "THIRD-PARTY-LICENSES.txt", "sha256": digest(notices)},
        }
        self.files = {"libURnetworkSdk.so": binary, "LICENSE": license_text, "THIRD-PARTY-LICENSES.txt": notices}

    def archive(self, modifications=None):
        files = {**self.files, "build-manifest.json": json.dumps(self.manifest).encode()}
        files.update(modifications or {})
        archive = self.directory / "native.zip"
        with zipfile.ZipFile(archive, "w") as output:
            for path, data in files.items():
                output.writestr(REUSE.PATH_PREFIX + path, data)
        return archive, "sha256:" + REUSE.sha256(archive)

    def test_exact_artifact_and_stager_are_verified(self):
        archive, checksum = self.archive()
        target = self.directory / "verified"
        REUSE.extract_verified(archive, checksum, target, self.stager)
        self.assertEqual(self.files["libURnetworkSdk.so"], (target / REUSE.PATH_PREFIX / "libURnetworkSdk.so").read_bytes())

    def test_archive_digest_stager_test_and_binary_are_independently_required(self):
        archive, checksum = self.archive()
        with self.assertRaisesRegex(ValueError, "digest mismatch"):
            REUSE.extract_verified(archive, "sha256:" + "0" * 64, self.directory / "badhash", self.stager)
        (self.stager / "ozero_bootstrap_dns_test.go").write_text("changed")
        with self.assertRaisesRegex(ValueError, "DNS test changed"):
            REUSE.extract_verified(archive, checksum, self.directory / "badtest", self.stager)
        (self.stager / "ozero_bootstrap_dns_test.go").write_bytes(b"ozero_bootstrap_dns_test.go")
        archive, checksum = self.archive({"libURnetworkSdk.so": b"tampered native"})
        with self.assertRaisesRegex(ValueError, "binary mismatch"):
            REUSE.extract_verified(archive, checksum, self.directory / "badbinary", self.stager)
        archive, checksum = self.archive({"../../outside": b"escape"})
        with self.assertRaisesRegex(ValueError, "Unexpected artifact entries"):
            REUSE.extract_verified(archive, checksum, self.directory / "badpath", self.stager)
        self.assertFalse((self.directory / "outside").exists())

    def test_control_pin_inputs_are_verified_individually(self):
        archive, checksum = self.archive()
        for index, name in enumerate(("ozero_control_pins.go", "ozero_control_pins_cgo.go",
                                      "ozero_control_pins_test.go")):
            path = self.stager / name
            path.write_text("changed")
            with self.assertRaisesRegex(ValueError, "control pin input changed"):
                REUSE.extract_verified(archive, checksum, self.directory / f"pin-{index}", self.stager)
            path.write_bytes(name.encode())

    def test_provider_snapshot_inputs_are_verified_individually(self):
        archive, checksum = self.archive()
        for index, name in enumerate(("ozero_provider_ready.go", "ozero_provider_ready_cgo.go",
                                      "ozero_provider_ready_test.go")):
            path = self.stager / name
            path.write_text("changed")
            with self.assertRaisesRegex(ValueError, "provider snapshot input changed"):
                REUSE.extract_verified(archive, checksum, self.directory / f"provider-{index}", self.stager)
            path.write_bytes(name.encode())
        del self.manifest["buildInputs"]["sourceFiles"]["urnetworkProviderSnapshotSdkSha256"]
        old_archive, checksum = self.archive()
        with self.assertRaisesRegex(ValueError, "provider snapshot input changed"):
            REUSE.extract_verified(old_archive, checksum, self.directory / "old-abi", self.stager)

    def test_provide_inputs_are_verified_individually_and_required(self):
        archive, checksum = self.archive()
        for index, name in enumerate(("ozero_provide.go", "ozero_provide_cgo.go", "ozero_provide_test.go")):
            path = self.stager / name
            path.write_text("changed")
            with self.assertRaisesRegex(ValueError, "provide input changed"):
                REUSE.extract_verified(archive, checksum, self.directory / f"provide-{index}", self.stager)
            path.write_bytes(name.encode())
        del self.manifest["buildInputs"]["sourceFiles"]["urnetworkProvideSdkSha256"]
        archive, checksum = self.archive()
        with self.assertRaisesRegex(ValueError, "provide input changed"):
            REUSE.extract_verified(archive, checksum, self.directory / "old-provide", self.stager)

    def test_registration_bridge_is_required_and_verified(self):
        archive, checksum = self.archive()
        path = self.stager / "ozero_registration_cgo.go"
        path.write_text("changed")
        with self.assertRaisesRegex(ValueError, "registration input changed"):
            REUSE.extract_verified(archive, checksum, self.directory / "registration-changed", self.stager)
        path.write_bytes(b"ozero_registration_cgo.go")
        del self.manifest["buildInputs"]["sourceFiles"]["urnetworkRegistrationCgoSha256"]
        archive, checksum = self.archive()
        with self.assertRaisesRegex(ValueError, "registration input changed"):
            REUSE.extract_verified(archive, checksum, self.directory / "registration-missing", self.stager)

    def test_trusted_dot_job_and_exact_key_are_required(self):
        repo = "owner/repo"
        run = {
            "id": 11, "repository": {"full_name": repo}, "head_repository": {"full_name": repo},
            "event": "push", "head_branch": "dot", "head_sha": "a" * 40,
            "path": REUSE.WORKFLOW, "run_attempt": 2,
        }
        job = {
            "id": 12, "name": REUSE.JOB, "status": "completed", "conclusion": "success", "run_id": 11,
            "run_attempt": 2, "head_sha": "a" * 40,
            "started_at": "2026-12-23T20:00:00Z", "completed_at": "2026-12-23T20:01:00Z",
        }
        artifact = {
            "name": REUSE.ARTIFACT, "size_in_bytes": 200, "digest": "sha256:" + "b" * 64,
            "workflow_run": {"id": 11, "head_sha": "a" * 40}, "created_at": "2026-12-23T20:00:30Z",
        }
        self.assertTrue(REUSE.same_run(run, repo, 99))
        self.assertFalse(REUSE.same_run({**run, "head_branch": "PC"}, repo, 99))
        self.assertFalse(REUSE.same_run(run, repo, 11))
        self.assertFalse(REUSE.same_run({**run, "id": "11"}, repo, 99))
        self.assertFalse(REUSE.same_run({**run, "id": -1}, repo, 99))
        self.assertTrue(REUSE.successful_job(job, run))
        self.assertFalse(REUSE.successful_job({**job, "run_attempt": 1}, run))
        self.assertFalse(REUSE.successful_job({**job, "conclusion": "failure"}, run))
        self.assertTrue(REUSE.artifact_from_job(artifact, run, job))
        self.assertFalse(REUSE.artifact_from_job({**artifact, "created_at": "2026-12-23T20:01:01Z"}, run, job))
        key = "ozero-native-Linux-X64-urnetwork-sdk-go-1.27.4-zig-0.17.1-ubuntu-22.04-" + "a" * 64 + "-" + "b" * 64
        self.assertIsNotNone(REUSE.KEY.fullmatch(key))
        self.assertTrue(REUSE.cache_key_matches("2026-12-23T20:00:30.0000000Z   key: " + key, key))
        self.assertFalse(REUSE.cache_key_matches("2026-12-23T20:00:30.0000000Z   key: " + key + "0", key))

    def test_recovery_publishes_verified_cache_only_for_exact_ancestor_job(self):
        archive, checksum = self.archive()
        repository, current = "owner/repo", 99
        old, head = "a" * 40, "b" * 40
        key = "ozero-native-Linux-X64-urnetwork-sdk-go-1.27.4-zig-0.17.1-ubuntu-22.04-" + "a" * 64 + "-" + "b" * 64
        run = {
            "id": 11, "repository": {"full_name": repository}, "head_repository": {"full_name": repository},
            "event": "push", "head_branch": "dot", "head_sha": old,
            "path": REUSE.WORKFLOW, "run_attempt": 2,
        }
        job = {
            "id": 12, "name": REUSE.JOB, "status": "completed", "conclusion": "success", "run_id": 11,
            "run_attempt": 2, "head_sha": old,
            "started_at": "2026-12-23T20:00:00Z", "completed_at": "2026-12-23T20:01:00Z",
        }
        artifact = {
            "id": 13, "name": REUSE.ARTIFACT, "size_in_bytes": archive.stat().st_size, "digest": checksum,
            "workflow_run": {"id": 11, "head_sha": old}, "created_at": "2026-12-23T20:00:30Z",
        }
        responses = [
            {"workflow_runs": [run]}, {"status": "ahead", "merge_base_commit": {"sha": old}},
            {"jobs": [job]}, {"artifacts": [artifact]},
        ]
        original_run = subprocess.run

        def simulate_log(command, **kwargs):
            self.assertEqual(command[:3], ["gh", "api", "--allow-escape-sequences"])
            self.assertTrue(command[-1].endswith("/jobs/12/logs"))
            self.assertEqual(kwargs["stderr"], subprocess.PIPE)
            self.assertNotIn("GH_DEBUG", kwargs["env"])
            return "\x1b[36mOther shell output\x1b[0m\n2026-12-23T20:00:30.0000000Z   key: " + key

        def simulate_download(command, **kwargs):
            if command[:2] == ["gh", "api"]:
                self.assertEqual(command[:3], ["gh", "api", "--allow-escape-sequences"])
                self.assertTrue(command[-1].endswith("/artifacts/13/zip"))
                self.assertEqual(kwargs["stderr"], subprocess.PIPE)
                self.assertNotIn("GH_DEBUG", kwargs["env"])
                kwargs["stdout"].write(archive.read_bytes())
                return subprocess.CompletedProcess(command, 0)
            return original_run(command, **kwargs)

        root = self.directory / "output" / "native"
        manifest = self.directory / "manifest" / "integrity"
        output = self.directory / "github-output"
        with patch.object(REUSE, "ROOT", root), patch.object(REUSE, "MANIFEST", manifest), \
                patch.object(REUSE, "STAGER", self.stager), \
                patch.object(REUSE, "INTEGRITY", ROOT / "desktop/scripts/native/cache-integrity.py"), \
                patch.object(REUSE, "api", side_effect=responses), \
                patch.object(REUSE.subprocess, "check_output", side_effect=simulate_log), \
                patch.object(REUSE.subprocess, "run", side_effect=simulate_download), \
                patch.dict(os.environ, {"GITHUB_OUTPUT": str(output), "GH_DEBUG": "api"}):
            REUSE.restore(repository, current, head, key)
        self.assertEqual(self.files["libURnetworkSdk.so"], (root / REUSE.PATH_PREFIX / "libURnetworkSdk.so").read_bytes())
        self.assertTrue(manifest.is_file())
        self.assertEqual("restored=true\nrun_id=11\n", output.read_text())

    def test_workflow_reuses_only_dot_and_never_bypasses_other_validation(self):
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text()
        recover = workflow.split("- name: Recover exact URnetwork SDK from a verified dot artifact", 1)[1].split(
            "- name: Build URnetwork Linux SDK", 1
        )[0]
        self.assertIn("github.ref == 'refs/heads/dot'", recover)
        self.assertIn("steps.native-cache-validation.outputs.valid != 'true'", recover)
        build = workflow.split("- name: Build URnetwork Linux SDK", 1)[1].split(
            "- name: Create native runtime cache manifest", 1
        )[0]
        self.assertIn("steps.urnetwork-artifact-cache.outputs.restored != 'true'", build)
        self.assertIn("stage.py --target linux-x86_64", build)


if __name__ == "__main__":
    unittest.main()
