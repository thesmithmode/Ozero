"""The acceptance lane must consume exactly the candidate the build lane actually publishes."""
import hashlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import warnings
import zipfile

SCRIPT = Path(__file__).resolve().parents[2] / ".github/scripts/unpack-desktop-acceptance.py"


def write_duplicate_manifest(out):
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", UserWarning)
        out.writestr("SHA256SUMS", b"duplicate")


class DebianCandidateIdentity(unittest.TestCase):
    def test_old_and_current_artifacts_and_rejections(self):
        sha = "1" * 40
        for case in ("legacy", "current", "wrong_identity", "wrong_hash", "extra", "duplicate", "bad_version"):
            with self.subTest(case=case), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                files = {"ozero_1.0_amd64.deb": b"synthetic package", "THIRD-PARTY-SOURCE.txt": b"notice"}
                if case != "legacy":
                    version = "oops" if case == "bad_version" else "1.0~qa1"
                    files["OZERO-BUILD.txt"] = (
                        f"source_commit={sha}\nactions_run=123\npackage=ozero\nversion={version}\narchitecture=amd64\n"
                    ).encode()
                manifest = "".join(hashlib.sha256(data).hexdigest() + "  " + name + "\n" for name, data in files.items())
                if case == "wrong_hash":
                    files["OZERO-BUILD.txt"] += b"modified"
                files["SHA256SUMS"] = manifest.encode()
                if case == "extra":
                    files["internal.txt"] = b"unexpected"
                archive = root / "candidate.zip"
                with zipfile.ZipFile(archive, "w") as out:
                    for name, data in files.items():
                        out.writestr(name, data)
                    if case == "duplicate":
                        write_duplicate_manifest(out)
                target = root / "candidate.deb"
                proc = subprocess.run(
                    [sys.executable, "-I", "-B", str(SCRIPT), str(archive), str(target)],
                    env={**os.environ, "SOURCE_RUN_ID": "123", "SOURCE_SHA": "2" * 40 if case == "wrong_identity" else sha},
                    capture_output=True,
                    timeout=10,
                )
                self.assertEqual(proc.returncode == 0, case in ("current", "legacy"), proc.stderr)
                if proc.returncode == 0:
                    self.assertEqual(target.read_bytes(), files["ozero_1.0_amd64.deb"])
                else:
                    self.assertFalse(target.exists())
