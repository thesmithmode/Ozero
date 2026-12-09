from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import smoke_linux_deb_package_lifecycle as lifecycle


@unittest.skipUnless(shutil.which("dpkg-deb"), "requires Debian package tools")
class LinuxDebPackageLifecycleTest(unittest.TestCase):
    def test_smoke_builds_a_newer_version_of_the_installed_package(self):
        with tempfile.TemporaryDirectory(prefix="ozero-deb-lifecycle-test-") as temporary:
            directory = Path(temporary)
            package_root = directory / "input"
            metadata = package_root / "DEBIAN"
            metadata.mkdir(parents=True)
            metadata.chmod(0o755)
            (metadata / "control").write_text(
                "Package: ozero-lifecycle-fixture\n"
                "Version: 1.2.3-4\n"
                "Architecture: amd64\n"
                "Maintainer: Fixture <fixture@example.invalid>\n"
                "Description: Package lifecycle fixture\n",
                encoding="utf-8",
            )
            payload = package_root / "usr/share/ozero-lifecycle-fixture"
            payload.parent.mkdir(parents=True)
            payload.write_text("fixture\n", encoding="utf-8")
            initial = directory / "initial.deb"
            subprocess.run(
                ["dpkg-deb", "--build", "--root-owner-group", str(package_root), str(initial)],
                check=True,
                capture_output=True,
            )

            upgraded, version = lifecycle.upgraded_package(initial, directory / "upgrade")

            self.assertEqual("1.2.3-4", lifecycle.package_version(initial))
            self.assertEqual("1.2.3-4.1", version)
            self.assertEqual(version, lifecycle.package_version(upgraded))
            archive_members = self.deb_members(upgraded)
            self.assertIn("data.tar.gz", archive_members)
            self.assertNotIn("data.tar.xz", archive_members)
            extracted = directory / "extracted"
            subprocess.run(["dpkg-deb", "--extract", str(upgraded), str(extracted)], check=True)
            self.assertEqual(
                "fixture\n",
                (extracted / "usr/share/ozero-lifecycle-fixture").read_text(encoding="utf-8"),
            )

    @staticmethod
    def deb_members(package_file):
        archive = package_file.read_bytes()
        if not archive.startswith(b"!<arch>\n"):
            raise AssertionError("Debian package is not an ar archive")
        members = []
        offset = 8
        while offset < len(archive):
            header = archive[offset:offset + 60]
            if len(header) != 60 or header[58:60] != b"`\n":
                raise AssertionError("Debian package contains a malformed ar member")
            name = header[:16].decode("ascii").strip().rstrip("/")
            size = int(header[48:58].decode("ascii").strip())
            members.append(name)
            offset += 60 + size + (size & 1)
        return members
