import base64
from dataclasses import dataclass
import hashlib
import io
import itertools
import json
from pathlib import Path
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest
import xml.etree.ElementTree as ET
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from deb_archive import deb_members


PACKAGING = Path(__file__).resolve().parents[1] / "scripts/package"
NATIVE_PAYLOAD = (
    "linux-x86_64/hev-socks5-tunnel",
    "linux-x86_64/hev-runtime.sha256",
    "warp/linux-x86_64/amneziawg-go",
    "warp/linux-x86_64/awg",
    "warp/linux-x86_64/AMNEZIAWG-GO-LICENSE.txt",
    "warp/linux-x86_64/AMNEZIAWG-TOOLS-COPYING.txt",
    "warp/linux-x86_64/GO-LICENSE.txt",
    "warp/linux-x86_64/source-manifest.json",
    "byedpi/linux-x86_64/ciadpi",
    "singbox/linux-x86_64/sing-box",
    "singbox/linux-x86_64/libcronet.so",
    "singbox/linux-x86_64/LICENSE",
)


FPTN_PACKAGE_MEMBERS = (
    "fptn-desktop-host", "libfptn_desktop_host.so", "FPTN-LICENSE.txt",
    "licenses/base64-LICENSE", "licenses/boringssl-LICENSE", "licenses/camouflage_tls-LICENSE",
    "licenses/fptn-LICENSE", "licenses/libtuntap-README.md", "licenses/ntp_client-license.md",
    "licenses/yaff-2-NOTICES", "licenses/yaff-LICENSE",
)


@dataclass(frozen=True)
class SourceTree:
    directory: Path
    desktop: Path
    scripts: Path
    native: Path
    staged_rulesets: Path
    icon: Path


@dataclass(frozen=True)
class PackageFixture:
    files: Path
    generated_entry: Path
    fptn: Path
    package: Path
    environment: dict[str, str]


def tar_member_size_kib(member):
    if member.isfile():
        return (member.size + 1023) // 1024
    if member.issym():
        return (len(os.fsencode(member.linkname)) + 1023) // 1024
    if member.islnk():
        return 0
    return 1


def stage_fptn_fixture(native, package_root):
    # This metadata-only package contains matching fixture bytes in both
    # sources. Authentic native runtime bytes are verified by the build lane.
    source = native / "fptn/linux-x86_64"
    entries = {}
    for name in FPTN_PACKAGE_MEMBERS:
        content = ("FPTN packaging fixture: " + name + "\n").encode()
        target = source / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(content)
        entries[name] = hashlib.sha256(content).hexdigest()
    (source / "SHA256SUMS").write_text("".join(f"{digest}  {name}\n" for name, digest in sorted(entries.items())))
    (source / "provenance.json").write_text('{"fixture":true}\n')
    directory = package_root / "opt/ozero/lib/app"
    directory.mkdir(parents=True)
    with zipfile.ZipFile(directory / "Ozero Desktop-fixture.jar", "w") as archive:
        for name in (*FPTN_PACKAGE_MEMBERS, "SHA256SUMS", "provenance.json"):
            archive.write(source / name, "native/fptn/linux-x86_64/" + name)
    return source


def stage_rulesets(source_desktop, desktop):
    """Stage tiny binary rule-sets with a manifest so repacking needs no network."""
    (desktop / "rulesets").mkdir(parents=True)
    shutil.copy2(source_desktop / "rulesets/bundled.txt", desktop / "rulesets/bundled.txt")
    staged = desktop / "build/rulesets"
    staged.mkdir(parents=True)
    manifest = {}
    for line in (source_desktop / "rulesets/bundled.txt").read_text(encoding="utf-8").splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        name, url = line.split()
        data = b"SRS\x01" + name.encode()
        (staged / name).write_bytes(data)
        manifest[name] = {"sha256": hashlib.sha256(data).hexdigest(), "size": len(data), "url": url}
    (staged / "manifest.json").write_text(json.dumps(manifest), encoding="utf-8")
    regions = {}
    country_codes = [a + b for a, b in itertools.product("abcdefghijklmnopqrstuvwxyz", repeat=2)][:250]
    for code in country_codes:
        name = f"region-geoip-{code}.srs"
        data = b"SRS" + code.encode()
        (staged / name).write_bytes(data)
        regions[name] = {"sha256": hashlib.sha256(data).hexdigest(), "size": len(data)}
    for code in ("cn", "ir"):
        name = f"region-geosite-{code}.srs"
        data = b"SRSgeosite-" + code.encode()
        (staged / name).write_bytes(data)
        regions[name] = {"sha256": hashlib.sha256(data).hexdigest(), "size": len(data)}
    (staged / "regions-manifest.json").write_text(json.dumps(regions), encoding="utf-8")
    return staged


@unittest.skipUnless(shutil.which("dpkg-deb"), "requires a Debian package tool")
class LinuxDebRecommendationsTest(unittest.TestCase):
    def test_repack_retains_existing_metadata_and_recommends_vpn_integration_tools(self):
        for recommendations, host_depends in (
            ("", "libc6, libgtk-3-0"),
            (
                "recommends: xdg-utils,\n network-manager (>= 1.20),\n systemd-resolved | systemd\n",
                "libasound2t64, libpng16-16 (>= 1.6.2), libgtk-3-0t64 (>= 3.24), libbrotli1, libc6",
            ),
        ):
            with self.subTest(recommendations=recommendations), tempfile.TemporaryDirectory() as temp:
                sources = self.prepare_sources(temp)
                fixture = self.prepare_package(temp, recommendations, host_depends, sources)
                original_members = self.check_rejected_packages(recommendations, sources, fixture)
                contents, assembled_package = self.repack_and_check_contents(
                    sources, fixture, recommendations, original_members,
                )
                self.check_tampered_sources(sources, fixture, contents, assembled_package)
                depends, recommends = self.check_package_metadata(fixture.package)
                self.check_extracted_package(sources, fixture)
                self.check_dependencies(depends, recommends, recommendations, host_depends)

    def prepare_sources(self, temp):
        directory = Path(temp)
        desktop = directory / "desktop"
        scripts = desktop / "scripts/package"
        shutil.copytree(PACKAGING, scripts)
        native = desktop / "src/main/resources/native"
        for relative_path in NATIVE_PAYLOAD:
            target = native / relative_path
            target.parent.mkdir(parents=True, exist_ok=True)
            contents = "0" * 64 if relative_path.endswith(".sha256") else "package-metadata-test\n"
            target.write_text(contents)
        source_desktop = PACKAGING.parents[1]
        staged_rulesets = stage_rulesets(source_desktop, desktop)
        shutil.copytree(source_desktop / "linux", desktop / "linux")
        icon = directory / "app/src/main/res/mipmap-xxxhdpi/ic_launcher.png"
        icon.parent.mkdir(parents=True)
        shutil.copy2(source_desktop.parent / "app/src/main/res/mipmap-xxxhdpi/ic_launcher.png", icon)
        shutil.copy2(
            source_desktop / "scripts/assemble-linux-net-helper.py",
            desktop / "scripts/assemble-linux-net-helper.py",
        )
        return SourceTree(
            directory=directory, desktop=desktop, scripts=scripts, native=native,
            staged_rulesets=staged_rulesets, icon=icon,
        )

    def prepare_package(self, temp, recommendations, host_depends, sources):
        directory, desktop, native, icon = sources.directory, sources.desktop, sources.native, sources.icon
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
            + ("Installed-Size: 1\n" if recommendations else "")
            + f"Depends: {host_depends}\n"
            + recommendations,
        )
        for name in ("postinst", "prerm"):
            script = metadata / name
            command = "install" if name == "postinst" else "uninstall"
            # Match jpackage's actual command dispatch; a script that always calls xdg
            # would falsely restore the launcher on abort, masking this regression.
            actions = "configure" if name == "postinst" else "remove|upgrade|deconfigure"
            script.write_text(
                "#!/bin/sh\nset -e\n"
                f'case "$1" in\n{actions}) xdg-desktop-menu {command} '
                '/opt/ozero/lib/ozero-Ozero.desktop ;;\nesac\n'
            )
            script.chmod(0o755)
        generated_entry = files / "opt/ozero/lib/ozero-Ozero.desktop"
        generated_entry.parent.mkdir(parents=True)
        generated_entry.write_text(
            "[Desktop Entry]\nType=Application\nName=Ozero\n"
            "Exec=/opt/ozero/bin/Ozero\nIcon=/opt/ozero/lib/Ozero.png\n"
        )
        shutil.copy2(icon, generated_entry.parent / "Ozero.png")
        size_sample = generated_entry.parent / "size-sample"
        size_sample.write_bytes(b"x" * 2049)
        (generated_entry.parent / "size-link").symlink_to(size_sample.name)
        os.link(size_sample, generated_entry.parent / "size-hardlink")
        fptn = stage_fptn_fixture(native, files)
        package = desktop / "build/compose/binaries/main/deb/ozero-fixture.deb"
        package.parent.mkdir(parents=True)
        package_environment = os.environ.copy()
        package_environment.pop("RUNNER_TEMP", None)
        package_environment.pop("OZERO_DEB_FAST_COMPRESSION", None)
        if recommendations:
            package_environment["OZERO_DEB_FAST_COMPRESSION"] = "1"
        # This fixture checks package metadata and payload placement. The
        # Debian build job compiles the real authentication agent.
        tools = directory / "fixture-tools"
        tools.mkdir()
        for name, body in {
            "pkg-config": "exit 0\n",
            "cc": 'while [ "$1" != "-o" ]; do shift; done\nprintf "#!/bin/sh\\nexit 0\\n" > "$2"\n',
        }.items():
            tool = tools / name
            tool.write_text("#!/bin/sh\n" + body)
            tool.chmod(0o755)
        package_environment.update({
            "TMPDIR": temp, "SOURCE_DATE_EPOCH": "1", "LC_ALL": "C",
            "PATH": str(tools) + os.pathsep + package_environment["PATH"],
        })
        return PackageFixture(
            files=files, generated_entry=generated_entry, fptn=fptn,
            package=package, environment=package_environment,
        )

    def check_rejected_packages(self, recommendations, sources, fixture):
        scripts, icon = sources.scripts, sources.icon
        files, package, generated_entry = fixture.files, fixture.package, fixture.generated_entry
        package_environment, fptn = fixture.environment, fixture.fptn
        subprocess.run(["dpkg-deb", "--build", "--root-owner-group", str(files), str(package)], check=True)
        original_package = package.read_bytes()
        original_members = deb_members(package)
        if not recommendations:
            invalid = subprocess.run(
                ["bash", str(scripts / "repack-linux-deb.sh")],
                env={**package_environment, "OZERO_DEB_FAST_COMPRESSION": "invalid"},
                capture_output=True, text=True,
            )
            self.assertNotEqual(0, invalid.returncode)
            self.assertIn("OZERO_DEB_FAST_COMPRESSION must be 0 or 1", invalid.stderr)
            self.assertEqual(original_package, package.read_bytes())
            # A package with the old generic icon must not pass repacking
            # or replace the input archive. Then restore the exact asset.
            generated_icon = generated_entry.parent / "Ozero.png"
            generated_icon.write_bytes(b"not the Ozero launcher")
            subprocess.run(
                ["dpkg-deb", "--build", "--root-owner-group", str(files), str(package)], check=True,
            )
            wrong_package = package.read_bytes()
            wrong_icon = subprocess.run(
                ["bash", str(scripts / "repack-linux-deb.sh")], env=package_environment,
                capture_output=True, text=True,
            )
            self.assertNotEqual(0, wrong_icon.returncode)
            self.assertIn("jpackage did not use the Ozero launcher icon", wrong_icon.stderr)
            self.assertEqual(wrong_package, package.read_bytes())
            shutil.copy2(icon, generated_icon)
            package.write_bytes(original_package)
            # A mismatched native byte must fail the full repack
            # transaction instead of publishing an inconsistent DEB.
            library = fptn / "libfptn_desktop_host.so"
            matching = library.read_bytes()
            library.write_bytes(matching + b"changed")
            mismatch = subprocess.run(
                ["bash", str(scripts / "repack-linux-deb.sh")],
                env=package_environment, capture_output=True, text=True,
            )
            self.assertNotEqual(0, mismatch.returncode)
            self.assertIn("could not stage the exact immutable FPTN runtime", mismatch.stderr)
            self.assertEqual(original_package, package.read_bytes())
            library.write_bytes(matching)
        return original_members

    def repack_and_check_contents(self, sources, fixture, recommendations, original_members):
        scripts, package_environment, package = sources.scripts, fixture.environment, fixture.package
        subprocess.run(
            ["bash", str(scripts / "repack-linux-deb.sh")],
            env=package_environment,
            check=True,
            capture_output=True,
        )
        assembled_package = package.read_bytes()
        members = deb_members(package)
        if recommendations:
            self.assertIn("control.tar.gz", members)
            self.assertIn("data.tar.gz", members)
        else:
            self.assertEqual(
                [name for name in original_members if name.startswith(("control.tar", "data.tar"))],
                [name for name in members if name.startswith(("control.tar", "data.tar"))],
            )
        contents = subprocess.run(
            ["dpkg-deb", "--contents", str(package)], check=True, capture_output=True, text=True,
        ).stdout
        for name in (
            "manifest.json", "regions-manifest.json", "region-geoip-aa.srs",
            "region-geosite-cn.srs", "region-geosite-ir.srs",
            "geosite-ru-blocked.srs", "geoip-telegram.srs",
        ):
            self.assertIn("./usr/lib/ozero/rulesets/" + name, contents)
        self.assertIn("./usr/libexec/ozero/ozero-auth-agent", contents)
        self.assertIn("./usr/libexec/ozero/ozero-tray.py", contents)
        self.assertIn("./opt/ozero/lib/Ozero.png", contents)
        self.assertIn("./usr/libexec/ozero/ozero-net-helper", contents)
        return contents, assembled_package

    def check_tampered_sources(self, sources, fixture, contents, assembled_package):
        staged_rulesets, scripts, desktop = sources.staged_rulesets, sources.scripts, sources.desktop
        package_environment, package = fixture.environment, fixture.package
        tampered_region = staged_rulesets / "region-geoip-aa.srs"
        original_region = tampered_region.read_bytes()
        tampered_region.write_bytes(original_region + b"x")
        tampered_region_repack = subprocess.run(
            ["bash", str(scripts / "repack-linux-deb.sh")],
            env=package_environment,
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(0, tampered_region_repack.returncode)
        self.assertIn("regional rule-set does not match its manifest", tampered_region_repack.stderr)
        tampered_region.write_bytes(original_region)
        for name in (*FPTN_PACKAGE_MEMBERS, "SHA256SUMS", "provenance.json"):
            row = next(line for line in contents.splitlines()
                       if line.endswith(" ./usr/libexec/ozero/fptn/" + name))
            mode = "-rwxr-xr-x" if name == "fptn-desktop-host" else "-rw-r--r--"
            self.assertEqual(row.split()[:2], [mode, "root/root"])
        tampered = staged_rulesets / "geosite-telegram.srs"
        original = tampered.read_bytes()
        tampered.write_bytes(original + b"x")
        tampered_repack = subprocess.run(
            ["bash", str(scripts / "repack-linux-deb.sh")],
            env=package_environment,
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(0, tampered_repack.returncode)
        self.assertIn("bundled rule-sets do not match", tampered_repack.stderr)
        tampered.write_bytes(original)
        protocol_source = desktop / "linux/helper-src/protocol.py"
        protocol_source.write_bytes(protocol_source.read_bytes() + b"# stale source\n")
        stale_repack = subprocess.run(
            ["bash", str(scripts / "repack-linux-deb.sh")],
            env=package_environment,
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(0, stale_repack.returncode)
        self.assertIn("generated Linux helper is stale", stale_repack.stderr)
        self.assertEqual(assembled_package, package.read_bytes())

    def check_package_metadata(self, package):
        # Read the final Debian data archive, not the build directory. Hardlinks there have no payload.
        data = subprocess.check_output(["dpkg-deb", "--fsys-tarfile", str(package)])
        with tarfile.open(fileobj=io.BytesIO(data)) as tar:
            estimated_kib = sum(tar_member_size_kib(member) for member in tar)
        self.assertEqual([str(estimated_kib)], self.package_entries(package, "Installed-Size"))
        depends = self.package_entries(package, "Depends")
        recommends = self.package_entries(package, "Recommends")
        return depends, recommends

    def check_extracted_package(self, sources, fixture):
        package, fptn = fixture.package, fixture.fptn
        icon, directory = sources.icon, sources.directory
        with tempfile.TemporaryDirectory() as extracted_directory:
            subprocess.run(["dpkg-deb", "--extract", str(package), extracted_directory], check=True)
            control_directory = Path(extracted_directory) / "control"
            subprocess.run(["dpkg-deb", "--control", str(package), str(control_directory)], check=True)
            self.assertTrue((Path(extracted_directory) / "opt/ozero/lib/ozero-Ozero.desktop").is_file())
            theme = Path(extracted_directory) / "usr/share/icons/hicolor"
            self.assertEqual(icon.read_bytes(), (theme / "192x192/apps/ozero-Ozero.png").read_bytes())
            viewport = ET.parse(theme / "scalable/apps/ozero-Ozero.svg").getroot()
            self.assertEqual("20 23 152 152", viewport.attrib["viewBox"])
            embedded = viewport[0].attrib["{http://www.w3.org/1999/xlink}href"]
            self.assertEqual(icon.read_bytes(), base64.b64decode(embedded.split(",", 1)[1], validate=True))
            for directory_name in ("opt/ozero/lib", "usr/share/applications"):
                entry = Path(extracted_directory) / directory_name / "ozero-Ozero.desktop"
                self.assertIn("Icon=ozero-Ozero", entry.read_text().splitlines())
            for name in (*FPTN_PACKAGE_MEMBERS, "SHA256SUMS", "provenance.json"):
                installed = Path(extracted_directory) / "usr/libexec/ozero/fptn" / name
                self.assertEqual(installed.read_bytes(), (fptn / name).read_bytes())
            self.assertTrue(
                (Path(extracted_directory) / "usr/share/applications/ozero-Ozero.desktop").is_file()
            )
            self.assertIn(
                "xdg-desktop-menu install /opt/ozero/lib/ozero-Ozero.desktop",
                (control_directory / "postinst").read_text(encoding="utf-8"),
            )
            self.assertIn(
                "xdg-desktop-menu uninstall /opt/ozero/lib/ozero-Ozero.desktop",
                (control_directory / "prerm").read_text(encoding="utf-8"),
            )
            postinst = control_directory / "postinst"
            prerm = control_directory / "prerm"
            postrm = control_directory / "postrm"
            self.assertIn("ozero-net-helper resume", postinst.read_text(encoding="utf-8"))
            self.assertIn("ozero-net-helper shutdown", prerm.read_text(encoding="utf-8"))
            self.assertIn("ozero-net-helper revoke-authorizations", prerm.read_text(encoding="utf-8"))
            self.assertIn("abort-upgrade|abort-remove|abort-deconfigure", postrm.read_text(encoding="utf-8"))
            self.assertTrue(os.access(postrm, os.X_OK))
            for script in (postinst, prerm, postrm):
                subprocess.run(["/bin/sh", "-n", str(script)], check=True)
            self.check_maintenance_scripts(directory, postinst, prerm, postrm)

    def check_maintenance_scripts(self, directory, postinst, prerm, postrm):
        operations = directory / "maintenance-operations"
        fake_helper = directory / "fake-ozero-helper"
        fake_helper.write_text(
            "#!/bin/sh\n"
            f"printf '%s\\n' \"$1\" >> {str(operations)!r}\n",
            encoding="utf-8",
        )
        fake_helper.chmod(0o755)
        fake_bin = directory / "bin"
        fake_bin.mkdir()
        fake_xdg = fake_bin / "xdg-desktop-menu"
        fake_xdg.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
        fake_xdg.chmod(0o755)
        for script in (postinst, prerm, postrm):
            content = script.read_text(encoding="utf-8").replace(
                "/usr/libexec/ozero/ozero-net-helper",
                str(fake_helper),
            )
            script.write_text(content, encoding="utf-8")
        environment = {**os.environ, "PATH": f"{fake_bin}:/usr/bin:/bin"}
        subprocess.run(
            ["/bin/sh", str(postinst), "configure"], check=True, env=environment,
        )
        subprocess.run(["/bin/sh", str(prerm), "upgrade"], check=True, env=environment)
        subprocess.run(["/bin/sh", str(prerm), "remove"], check=True, env=environment)
        subprocess.run(["/bin/sh", str(prerm), "deconfigure"], check=True, env=environment)
        subprocess.run(["/bin/sh", str(postrm), "abort-upgrade"], check=True, env=environment)
        subprocess.run(["/bin/sh", str(postrm), "remove"], check=True, env=environment)
        self.assertEqual(
            ["resume", "shutdown", "shutdown", "revoke-authorizations", "resume", "shutdown"],
            operations.read_text(encoding="utf-8").splitlines(),
        )
        self.check_maintenance_rollbacks(directory, postinst, prerm, operations, fake_xdg, environment)

    def check_maintenance_rollbacks(self, directory, postinst, prerm, operations, fake_xdg, environment):
        # dpkg invokes the *installed* postinst on rollback after an interrupted
        # upgrade/removal. Test the control scripts that came out of the actual DEB.
        for action in ("upgrade", "remove"):
            with self.subTest(rollback=action):
                operations.write_text("", encoding="utf-8")
                fake_xdg.write_text("#!/bin/sh\n[ \"$1\" != uninstall ]\n", encoding="utf-8")
                aborted = subprocess.run(["/bin/sh", str(prerm), action], env=environment)
                self.assertNotEqual(0, aborted.returncode)
                subprocess.run(["/bin/sh", str(postinst), "abort-" + action], check=True, env=environment)
                self.assertEqual(["shutdown"] + (["revoke-authorizations"] if action == "remove" else []) + ["resume"], operations.read_text().splitlines())
        # Rollback after prerm successfully removed the launcher must restore it as well.
        registered = directory / "menu-entry"
        fake_xdg.write_text(
            '#!/bin/sh\ncase "$1" in\n'
            '  install) : > "$MENU_ENTRY" ;;\n'
            '  uninstall) rm -f -- "$MENU_ENTRY" ;;\nesac\n', encoding="utf-8",
        )
        menu_env = {**environment, "MENU_ENTRY": str(registered)}
        for action in ("upgrade", "remove", "deconfigure"):
            with self.subTest(menu_rollback=action):
                subprocess.run(["/bin/sh", str(postinst), "configure"], check=True, env=menu_env)
                self.assertTrue(registered.is_file())
                subprocess.run(["/bin/sh", str(prerm), action], check=True, env=menu_env)
                self.assertFalse(registered.exists())
                subprocess.run(["/bin/sh", str(postinst), "abort-" + action], check=True, env=menu_env)
                self.assertTrue(registered.is_file())
        operations.write_text("", encoding="utf-8")
        subprocess.run(["/bin/sh", str(postinst), "abort-deconfigure"], check=True, env=menu_env)
        self.assertEqual(["resume"], operations.read_text().splitlines())

    def check_dependencies(self, depends, recommends, recommendations, host_depends):
        self.assertEqual(
            {
                "libasound2t64 | libasound2", "libc6", "libexpat1", "libfontconfig1", "libfreetype6",
                "fonts-wqy-microhei | fonts-noto-cjk", "fonts-lohit-deva | fonts-noto-core",
                "libgl1", "libpng16-16t64 | libpng16-16", "libx11-6", "libxext6", "libxi6",
                "libxrender1", "libxtst6", "xdg-utils", "zlib1g",
                "hicolor-icon-theme", "librsvg2-common",
                "python3", "iproute2", "pkexec", "util-linux", "nftables",
                "libgtk-3-0t64 | libgtk-3-0", "libpolkit-agent-1-0", "libpolkit-gobject-1-0",
            } | ({
                "libbrotli1", "libpng16-16t64 (>= 1.6.2) | libpng16-16 (>= 1.6.2)",
                "libgtk-3-0t64 (>= 3.24) | libgtk-3-0 (>= 3.24)",
            } if "libbrotli1" in host_depends else set()),
            set(depends),
        )
        self.assertEqual(len(depends), len(set(depends)))
        self.assertNotIn("libasound2t64", depends)
        expected_nm = "network-manager (>= 1.20)" if recommendations else "network-manager"
        self.assertEqual(1, recommends.count(expected_nm))
        self.assertNotIn("systemd-resolved | systemd (<< 252~)", recommends)
        self.assertNotIn("systemd-resolved | systemd", recommends)
        if recommendations:
            self.assertIn("xdg-utils", recommends)

    def package_entries(self, package, field):
        value = subprocess.check_output(["dpkg-deb", "--field", str(package), field], text=True)
        return [entry.strip() for entry in value.split(",") if entry.strip()]
