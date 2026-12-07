from pathlib import Path
import os
import shutil
import subprocess
import tempfile
import unittest


PACKAGING = Path(__file__).resolve().parents[1] / "scripts/package"
NATIVE_PAYLOAD = (
    "linux-x86_64/hev-socks5-tunnel",
    "warp/linux-x86_64/amneziawg-go",
    "warp/linux-x86_64/awg",
    "warp/linux-x86_64/AMNEZIAWG-GO-LICENSE.txt",
    "warp/linux-x86_64/AMNEZIAWG-TOOLS-COPYING.txt",
    "warp/linux-x86_64/GO-LICENSE.txt",
    "warp/linux-x86_64/source-manifest.json",
    "byedpi/linux-x86_64/ciadpi",
    "singbox/linux-x86_64/sing-box",
    "singbox/linux-x86_64/LICENSE",
)


@unittest.skipUnless(shutil.which("dpkg-deb"), "requires a Debian package tool")
class LinuxDebRecommendationsTest(unittest.TestCase):
    def test_repack_retains_existing_metadata_and_recommends_vpn_integration_tools(self):
        for recommendations in ("", "recommends: xdg-utils,\n network-manager (>= 1.20)\n"):
            with self.subTest(recommendations=recommendations), tempfile.TemporaryDirectory() as temp:
                directory = Path(temp)
                desktop = directory / "desktop"
                scripts = desktop / "scripts/package"
                shutil.copytree(PACKAGING, scripts)
                native = desktop / "src/main/resources/native"
                for relative_path in NATIVE_PAYLOAD:
                    target = native / relative_path
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_text("package-metadata-test\n")
                shutil.copytree(PACKAGING.parents[1] / "linux", desktop / "linux")

                files = directory / "input"
                metadata = files / "DEBIAN"
                metadata.mkdir(parents=True)
                metadata.chmod(0o755)
                (metadata / "control").write_text(
                    "Package: ozero-fixture\n"
                    "Version: 1.0\n"
                    "Architecture: amd64\n"
                    "Maintainer: Fixture <fixture@example.invalid>\n"
                    "Description: Desktop packaging fixture\n"
                    "Depends: libc6\n"
                    + recommendations,
                )
                for name in ("postinst", "prerm"):
                    script = metadata / name
                    script.write_text("#!/bin/sh\nxdg-desktop-menu --help\n")
                    script.chmod(0o755)
                applications = files / "usr/share/applications"
                applications.mkdir(parents=True)
                (applications / "ozero.desktop").write_text("[Desktop Entry]\nType=Application\nName=Ozero\n")
                package = desktop / "build/compose/binaries/main/deb/ozero-fixture.deb"
                package.parent.mkdir(parents=True)

                subprocess.run(["dpkg-deb", "--build", "--root-owner-group", str(files), str(package)], check=True)
                subprocess.run(
                    ["bash", str(scripts / "repack-linux-deb.sh")],
                    env={**os.environ, "RUNNER_TEMP": temp, "SOURCE_DATE_EPOCH": "1", "LC_ALL": "C"},
                    check=True,
                    capture_output=True,
                )
                depends = self.package_entries(package, "Depends")
                recommends = self.package_entries(package, "Recommends")

                self.assertEqual({"libc6", "python3", "iproute2", "pkexec", "util-linux"}, set(depends))
                expected_nm = "network-manager (>= 1.20)" if recommendations else "network-manager"
                self.assertEqual(1, recommends.count(expected_nm))
                self.assertIn("systemd-resolved | systemd", recommends)
                if recommendations:
                    self.assertIn("xdg-utils", recommends)

    def package_entries(self, package, field):
        value = subprocess.check_output(["dpkg-deb", "--field", str(package), field], text=True)
        return [entry.strip() for entry in value.split(",") if entry.strip()]
