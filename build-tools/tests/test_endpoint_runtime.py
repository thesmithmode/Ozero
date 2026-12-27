import hashlib
import io
import tarfile
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

import yaml

from scripts import stage_endpoint, verify_manual_runtimes


class EndpointRuntimeTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)

    def stage(self, target, *, flags="with_ikev2,with_openconnect", arch=None, corrupt=False):
        platform, machine = {
            "arm64-v8a": ("android", "arm64"),
            "x86_64": ("android", "amd64"),
            "linux-x86_64": ("linux", "amd64"),
            "windows-x86_64": ("windows", "amd64"),
        }[target]
        prefix = f"sing-box-1.15.0-beta.6-{platform}-{machine}/"
        payload = io.BytesIO()
        if platform == "windows":
            with zipfile.ZipFile(payload, "w") as archive:
                archive.writestr(prefix + "sing-box.exe", b"endpoint")
                archive.writestr(prefix + "libcronet.dll", b"cronet")
                archive.writestr(prefix + "LICENSE", b"license")
        else:
            files = {"sing-box": b"endpoint", "LICENSE": b"license"}
            if platform == "linux":
                files["libcronet.so"] = b"cronet"
            with tarfile.open(fileobj=payload, mode="w:gz") as archive:
                for name, content in files.items():
                    entry = tarfile.TarInfo(prefix + name)
                    entry.size = len(content)
                    archive.addfile(entry, io.BytesIO(content))
        spec = stage_endpoint.specification(target)
        digest = hashlib.sha256(payload.getvalue()).hexdigest()
        spec.update(archive_size=payload.tell(), archive_sha256="0" * 64 if corrupt else digest)
        payload.seek(0)
        metadata = (
            f"runtime: go1.26.10\n\tbuild\t-tags={flags}\n"
            f"\tbuild\tGOOS={platform}\n\tbuild\tGOARCH={arch or machine}\n"
        )
        with patch("urllib.request.urlopen", return_value=payload), \
                patch("subprocess.check_output", return_value=metadata), \
                patch.object(stage_endpoint, "specification", return_value=spec):
            stage_endpoint.stage(target, self.root)

    def test_android_archives_stage_executable_and_license_alongside_existing_engines(self):
        for abi in ("arm64-v8a", "x86_64"):
            self.stage(abi)
            engine = self.root / "engine-singbox/build"
            self.assertEqual(b"endpoint", (engine / "native" / abi / "libozero_endpoint.so").read_bytes())
            self.assertEqual(b"license", (engine / "endpoint-assets/endpoint/LICENSE").read_bytes())
            source = (engine / "endpoint-assets/endpoint/SOURCE.txt").read_text()
            self.assertIn("https://github.com/SagerNet/sing-box/tree/", source)

    def test_desktop_stages_only_the_requested_endpoint_without_overwriting_stable_runtime(self):
        for target, name in (("linux-x86_64", "sing-box"), ("windows-x86_64", "sing-box.exe")):
            native = self.root / "desktop/src/main/resources/native"
            stable = native / "singbox" / target / name
            stable.parent.mkdir(parents=True)
            stable.write_bytes(b"stable")
            self.stage(target)
            self.assertEqual(b"stable", stable.read_bytes())
            self.assertEqual(b"endpoint", (native / "endpoint" / target / name).read_bytes())
            self.assertEqual(b"license", (native / "endpoint" / target / "LICENSE").read_bytes())

    def test_cli_must_fit_the_desktop_runtime_extraction_limit(self):
        with patch.object(stage_endpoint, "MAX_RUNTIME_BYTES", 4), self.assertRaisesRegex(RuntimeError, "size"):
            self.stage("linux-x86_64")
        self.assertFalse(list(self.root.rglob("sing-box")))

    def test_android_packaging_jobs_stage_every_requested_abi_before_assembly(self):
        github = Path(__file__).resolve().parents[2] / ".github"
        for workflow, job in (("ci", "assemble-debug"), ("release", "build-apk"), ("soak", "soak"),
                              ("codeql", "analyze"), ("throughput-bench", "throughput-bench"),
                              ("fptn-transport", "android")):
            with self.subTest(workflow=workflow):
                source = github / "workflows" / f"{workflow}.yml"
                steps = yaml.safe_load(source.read_text(encoding="utf-8"))["jobs"][job]["steps"]
                staged = set()
                for step in steps:
                    command = step.get("run", "")
                    if "assembleDebug" in command or "assembleRelease" in command:
                        expected = {"arm64-v8a"}
                        if "-Pozero.soak.x86_64=true" in command:
                            expected.add("x86_64")
                        self.assertEqual(expected, staged)
                        break
                    if step.get("uses") == "./.github/actions/prepare-app-native":
                        action = github / "actions/prepare-app-native/action.yml"
                        nested = yaml.safe_load(action.read_text(encoding="utf-8"))["runs"]["steps"]
                    else:
                        nested = [step]
                    for item in nested:
                        if item.get("uses") == "./.github/actions/stage-manual-runtimes":
                            self.assertTrue(item["with"]["ndk-path"])
                            staged.add(item["with"]["target"])
                else:
                    self.fail("APK build step is missing")

    def test_checksum_failure_never_publishes_an_executable(self):
        with self.assertRaisesRegex(RuntimeError, "SHA-256 mismatch"):
            self.stage("arm64-v8a", corrupt=True)
        self.assertFalse(list(self.root.rglob("libozero_endpoint.so")))

    def test_wrong_abi_or_missing_exact_build_tag_fails_before_publication(self):
        for overrides in ({"arch": "amd64"}, {"flags": "with_ikev2"},
                          {"flags": "with_openconnect,with_ikev2_other"}):
            with self.subTest(overrides=overrides), self.assertRaises(RuntimeError):
                self.stage("arm64-v8a", **overrides)
            self.assertFalse(list(self.root.rglob("libozero_endpoint.so")))

    def test_apk_must_include_exact_binaries_and_both_license_notices(self):
        self.stage("arm64-v8a")
        engine = self.root / "engine-singbox/build"
        (engine / "native/arm64-v8a/libozero_psiphon.so").write_bytes(b"psiphon")
        license_file = engine / "psiphon-assets/psiphon/LICENSE"
        license_file.parent.mkdir(parents=True)
        license_file.write_bytes(b"psiphon license")
        (license_file.parent / "SOURCE.txt").write_bytes(b"source")
        dependency = license_file.parent / "dependencies/abc"
        dependency.mkdir(parents=True)
        (dependency / "MODULE.txt").write_bytes(b"module")
        (dependency / "LICENSE").write_bytes(b"dependency license")
        apk = self.root / "app.apk"
        files = {
            "lib/arm64-v8a/libozero_endpoint.so": b"endpoint",
            "lib/arm64-v8a/libozero_psiphon.so": b"psiphon",
            "assets/endpoint/LICENSE": b"license",
            "assets/endpoint/SOURCE.txt": (engine / "endpoint-assets/endpoint/SOURCE.txt").read_bytes(),
            "assets/psiphon/LICENSE": b"psiphon license",
            "assets/psiphon/SOURCE.txt": b"source",
            "assets/psiphon/dependencies/abc/MODULE.txt": b"module",
            "assets/psiphon/dependencies/abc/LICENSE": b"dependency license",
        }
        for changed in (None, *files):
            with self.subTest(changed=changed):
                with zipfile.ZipFile(apk, "w") as archive:
                    for name, data in files.items():
                        archive.writestr(name, b"wrong" if changed == name else data)
                if changed is None:
                    verify_manual_runtimes.verify(apk, "arm64-v8a", self.root)
                else:
                    with self.assertRaises(RuntimeError):
                        verify_manual_runtimes.verify(apk, "arm64-v8a", self.root)

    def test_desktop_jar_rejects_missing_endpoint_even_with_stable_binary(self):
        target = "linux-x86_64"
        self.stage(target)
        native = self.root / "desktop/src/main/resources/native"
        psiphon = native / "psiphon" / target
        psiphon.mkdir(parents=True)
        (psiphon / "LICENSE").write_bytes(b"notice")
        (psiphon / "SOURCE.txt").write_bytes(b"source")
        dependency = psiphon / "dependencies/abc"
        dependency.mkdir(parents=True)
        (dependency / "MODULE.txt").write_bytes(b"module")
        (dependency / "LICENSE").write_bytes(b"dependency license")
        (psiphon / "ozero-psiphon").write_bytes(b"console")
        image = self.root / "app"
        jar = image / "Ozero/lib/app/Ozero Desktop-1.0.jar"
        jar.parent.mkdir(parents=True)
        with zipfile.ZipFile(jar, "w") as archive:
            archive.writestr(f"native/singbox/{target}/sing-box", b"stable")
            for path in native.rglob("*"):
                if path.is_file() and path.name != "sing-box":
                    archive.write(path, path.relative_to(native.parent).as_posix())
        with self.assertRaisesRegex(RuntimeError, "endpoint/linux-x86_64/sing-box"):
            verify_manual_runtimes.verify(image, target, self.root)
        with zipfile.ZipFile(jar, "a") as archive:
            archive.writestr(f"native/endpoint/{target}/sing-box", b"endpoint")
        verify_manual_runtimes.verify(image, target, self.root)
        (jar.parent / "Ozero Desktop-2.0.jar").write_bytes(jar.read_bytes())
        with self.assertRaisesRegex(RuntimeError, "exactly one"):
            verify_manual_runtimes.verify(image, target, self.root)
