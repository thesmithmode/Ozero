import gzip
import io
import os
import re
import tarfile
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

from check_artifacts import BLOCK_SIZE, Scanner

ROOT = Path(__file__).resolve().parents[2]
TOKEN = b"ghp_" + b"A" * 36


def archive(name, payload):
    stream = io.BytesIO()
    with zipfile.ZipFile(stream, "w", zipfile.ZIP_DEFLATED) as package:
        package.writestr(name, payload)
    return stream.getvalue()


class ArtifactPrivacyFixture(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)

    def check(self, *paths):
        return subprocess.run(
            [sys.executable, Path(__file__).with_name("check_artifacts.py"), *paths],
            cwd=self.root, capture_output=True,
        )

    def assert_blocked(self, *paths, reason=b"possible credential detected"):
        result = self.check(*paths)
        self.assertEqual(1, result.returncode)
        self.assertIn(reason, result.stderr)
        self.assertNotIn(TOKEN, result.stderr + result.stdout)
        self.assertNotIn(b"private-name", result.stderr + result.stdout)
        self.assertNotIn(b"Traceback", result.stderr)


class ArtifactPrivacyTest(ArtifactPrivacyFixture):
    def test_block_message_identifies_only_the_rule_even_inside_archives(self):
        target = self.root / "private-name.jar"
        for payload, rule in [(TOKEN, b"GITHUB_TOKEN"), (b"subscriptionToken=" + b"x" * 20, b"SUBSCRIPTION")]:
            with self.subTest(rule=rule):
                target.write_bytes(archive("private-name", payload))
                result = self.check(target)
                self.assertEqual(1, result.returncode)
                self.assertEqual(b"", result.stdout)
                self.assertEqual(b"Artifact withheld: possible credential detected. Rule: " + rule, result.stderr.strip())

    def test_scans_every_apk_and_nested_compressed_asset(self):
        (self.root / "first.apk").write_bytes(archive("classes.dex", b"public"))
        self.assertEqual(0, self.check("*.apk").returncode)
        (self.root / "second.apk").write_bytes(archive("assets/data.zip", archive("private-name", TOKEN)))
        self.assert_blocked("*.apk")

    def test_installed_application_and_raw_installer_are_both_checked(self):
        app = self.root / "app"
        app.mkdir()
        installer = self.root / "installer.exe"
        installer.write_bytes(b"MZ")
        jar = app / "private-name.jar"
        jar.write_bytes(archive("resource.txt", TOKEN))
        self.assert_blocked(installer, app)
        jar.write_bytes(archive("resource.txt", b"public"))
        self.assertEqual(0, self.check(installer, app).returncode)
        installer.write_bytes(b"MZ" + TOKEN)
        self.assert_blocked(installer, app)

    def test_deb_payload_is_checked_before_candidate_upload(self):
        tree = self.root / "package"
        (tree / "DEBIAN").mkdir(parents=True)
        (tree / "DEBIAN/control").write_text(
            "Package: fixture\nVersion: 1\nArchitecture: all\nMaintainer: Test <test@example.invalid>\nDescription: fixture\n"
        )
        (tree / "private-name.jar").write_bytes(archive("asset", TOKEN))
        subprocess.run(["dpkg-deb", "--build", tree, self.root / "test.deb"], check=True, capture_output=True)
        self.assert_blocked("test.deb")
        (tree / "private-name.jar").write_bytes(archive("asset", b"public"))
        subprocess.run(["dpkg-deb", "--build", tree, self.root / "test.deb"], check=True, capture_output=True)
        self.assertEqual(0, self.check("test.deb").returncode)

    def test_diagnostics_detect_split_and_utf16_values_without_echoing_them(self):
        log = self.root / "private-name.xml"
        for value in (TOKEN, TOKEN.decode().encode("utf-16le"), b"AKIA" + b"X" * 16):
            log.write_bytes(b" " * (BLOCK_SIZE - 3) + value)
            self.assert_blocked("--optional", "missing", self.root)

    def test_credentials_in_directory_names_are_withheld(self):
        directory = self.root / TOKEN.decode()
        directory.mkdir()
        (directory / "report.xml").write_bytes(b"public")
        self.assert_blocked(self.root)

    def test_pem_payload_is_distinct_from_a_parser_constant(self):
        header = b"-----BEGIN " + b"PRIVATE KEY-----"
        log = self.root / "private-name.txt"
        log.write_bytes(header)
        self.assertEqual(0, self.check(log).returncode)
        log.write_bytes(header + b"\n" + b"A" * 64)
        self.assert_blocked(log)

    def test_no_upload_permission_on_missing_required_package_or_bad_archive(self):
        self.assert_blocked("*.apk", reason=b"inspection incomplete")
        self.assertEqual(0, self.check("--optional", "missing").returncode)
        (self.root / "private-name.apk").write_bytes(b"invalid")
        self.assert_blocked("--optional", "*.apk", reason=b"inspection incomplete")

    def test_short_fine_grained_pat_and_utf16_are_withheld(self):
        token = "github_pat_" + "A" * 40
        for encoding in ("ascii", "utf-16le", "utf-16be"):
            (self.root / "report").write_bytes(token.encode(encoding))
            self.assert_blocked("report")

    def test_private_profiles_and_keys_in_diagnostics(self):
        log = self.root / "report.xml"
        key = b"ABCD1234" * 5 + b"abQ="
        credential = b"synthetic" * 3
        for value in (
            b"-----BEGIN " + b"ENCRYPTED PRIVATE KEY-----\\n" + key,
            b"[Interface]\nPrivateKey = " + key,
            b'{"private_key":"' + key + b'"}',
            b"https://node.example.org/api/v1/client/subscribe?token=" + credential,
            b"https://node.example.org/sub/" + credential,
            b"subscriptionToken=" + credential,
            b"vless://" + credential + b"@node.example.org:443",
            b"trojan://" + credential + b"@node.example.org:443",
            b"vmess://" + b"QUJD" * 16,
            b"ikev2://test:" + credential + b"@node.example.org:500",
            b"openconnect://test:" + credential + b"@node.example.org:443",
            b"trojan://" + key + b"@server.invalid:443",
            b"hy2://" + credential + b"@node.example.org:443",
            b"ss://" + credential + b"@node.example.org:443",
        ):
            with self.subTest(kind=value[:6]):
                log.write_bytes(value)
                self.assert_blocked(log)
        log.write_bytes(b"PrivateKey = <redacted>\nsubscriptionToken=***\n"
                        b"vless://fixture@server.invalid:443\nhttps://server.test/sub/fixture\n"
                        b"vless://synthetic-user-test@server.invalid:443\nprivate_key\nvless://\nhttps://server.invalid/download/file")
        self.assertEqual(0, self.check(log).returncode)

    def test_zip_directory_and_extra_including_local_header(self):
        entry = zipfile.ZipInfo("public")
        entry.extra = b"\xff\xff" + len(TOKEN).to_bytes(2, "little") + TOKEN
        for payload in (archive(TOKEN.decode() + "/", b""), archive(entry, b"")):
            (self.root / "data.zip").write_bytes(payload)
            self.assert_blocked("data.zip")
        local_only = payload[:payload.rindex(TOKEN)] + payload[payload.rindex(TOKEN):].replace(TOKEN, b"." * len(TOKEN))
        (self.root / "data.zip").write_bytes(local_only)
        self.assert_blocked("data.zip")

    def test_tar_includes_classes_links_and_pax_metadata(self):
        path = self.root / "data.tar"
        for kind in ("class", "link", "pax", "clean"):
            with tarfile.open(path, "w") as package:
                entry = tarfile.TarInfo("classes/main.class")
                if kind == "link":
                    entry.type = tarfile.SYMTYPE
                    entry.linkname = TOKEN.decode()
                if kind == "pax":
                    entry.pax_headers = {"comment": TOKEN.decode()}
                data = TOKEN if kind == "class" else b""
                entry.size = len(data)
                package.addfile(entry, io.BytesIO(data))
            if kind == "clean":
                self.assertEqual(0, self.check(path).returncode)
            else:
                self.assert_blocked(path)

    def test_nested_expansion_uses_shared_budget_even_with_underreported_input(self):
        payload = archive("a.zip", archive("file", b"x" * 5000))
        scanner = Scanner()
        scanner.remaining = 4096
        with self.assertRaises(ValueError):
            scanner.inspect_file(io.BytesIO(payload), "a.zip", len(payload))
        scanner = Scanner()
        scanner.remaining = 512
        with self.assertRaises(ValueError):
            scanner.inspect_file(io.BytesIO(b"x" * 513), "raw", 1)

    def test_coverage_stage_cannot_republish_junit_or_classes(self):
        build = self.root / "app/build"
        junit = "test-results/testDebugUnitTest/TEST-example.AppTest.xml"
        bytecode = "tmp/kotlin-classes/debug/Test.class"
        extra = "test-results/testDebugUnitTest/report.xml"
        for rel in ("reports/jacoco/jacocoTestReport.xml", "jacoco/testDebugUnitTest.exec",
                    junit, bytecode, extra):
            path = build / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b"clean")
        for idx, (rel, payload, category) in enumerate((
            (None, b"", None),
            (junit, TOKEN, b"JUNIT"),
            (bytecode, TOKEN, b"CLASS"),
            (junit, b"private-name" + b"@contact.internal", b"JUNIT"),
            ("jacoco/testDebugUnitTest.exec", TOKEN, b"EXECUTION"),
            ("reports/jacoco/jacocoTestReport.xml", TOKEN, b"COVERAGE"),
        )):
            if rel:
                (build / rel).write_bytes(payload)
            result = subprocess.run(
                [sys.executable, "-m", "scripts.coverage.android_shards", "stage", "test-app", f"stage{idx}"],
                cwd=self.root, capture_output=True,
                env=dict(os.environ, PYTHONPATH=str(ROOT), GITHUB_RUN_ID="1", GITHUB_SHA="abc"),
            )
            if rel:
                self.assertNotEqual(0, result.returncode)
                self.assertIn(b"possible credential detected", result.stderr)
                self.assertIn(b"Category: " + category, result.stderr)
                self.assertNotIn(Path(rel).name.encode(), result.stderr + result.stdout)
                self.assertNotIn(TOKEN, result.stderr + result.stdout)
                self.assertNotIn(b"private-name", result.stderr + result.stdout)
                (build / rel).write_bytes(b"clean")
            else:
                self.assertEqual(0, result.returncode)
                staged = self.root / f"stage{idx}" / "app/build"
                self.assertEqual(b"clean", (staged / junit).read_bytes())
                self.assertEqual(b"clean", (staged / bytecode).read_bytes())
                self.assertFalse((staged / extra).exists())

    def test_native_coverage_expansion_is_checked_and_bounded(self):
        path = self.root / "obj/code.gcov.json.gz"
        path.parent.mkdir()
        path.write_bytes(gzip.compress(b"clean"))
        self.assertEqual(0, self.check("**/*.gcov.json.gz").returncode)
        path.write_bytes(gzip.compress(TOKEN))
        self.assert_blocked("**/*.gcov.json.gz")
        path.write_bytes(gzip.compress(b"x" * 2048))
        scanner = Scanner()
        scanner.remaining = 1024
        with self.assertRaises(ValueError):
            scanner.inspect_path(path)


class ArtifactDiagnosticsPrivacyTest(ArtifactPrivacyFixture):
    def test_withheld_tar_reports_only_the_affected_member_category(self):
        target = self.root / "private-archive.tar"
        contact = "private-name@contact.internal".encode("utf-16le")
        for suffix, category in (("class", b"CLASS"), ("exec", b"EXECUTION")):
            with self.subTest(suffix=suffix):
                with tarfile.open(target, "w") as package:
                    entry = tarfile.TarInfo("private-member." + suffix)
                    entry.size = len(contact)
                    package.addfile(entry, io.BytesIO(contact))
                result = self.check("--diagnostics", target)
                self.assertEqual(1, result.returncode)
                self.assertEqual(b"", result.stdout)
                self.assertEqual(
                    b"Artifact withheld: possible credential detected. Rule: CONTACT Kind: EMAIL"
                    b" Encoding: NUL_STRIPPED Location: CONTENT\nCategory: " + category,
                    result.stderr.strip(),
                )

    def test_contact_diagnostics_identify_kind_encoding_and_location_without_content(self):
        target = self.root / "private-name.class"
        cases = (
            (b"telegram: @private_name", b"HANDLE", b"RAW"),
            (b"private-name@contact.internal", b"EMAIL", b"RAW"),
            ("phone=+000000000000".encode("utf-16le"), b"PHONE", b"NUL_STRIPPED"),
        )
        for value, kind, encoding in cases:
            with self.subTest(kind=kind, encoding=encoding):
                target.write_bytes(b"\xca\xfe\xba\xbe" + value)
                result = self.check("--diagnostics", target)
                self.assertEqual(1, result.returncode)
                self.assertEqual(b"", result.stdout)
                self.assertEqual(
                    b"Artifact withheld: possible credential detected. Rule: CONTACT Kind: " + kind
                    + b" Encoding: " + encoding + b" Location: CONTENT\nCategory: CLASS",
                    result.stderr.strip(),
                )

    def test_contact_diagnostics_locate_nested_archive_and_tar_fields(self):
        nested = self.root / "private-name.zip"
        nested.write_bytes(archive("inner.zip", archive("data.txt", b"private-name@contact.internal")))
        target = self.root / "private-name.tar"
        for location in (b"NAME", b"METADATA"):
            stream = io.BytesIO()
            with tarfile.open(fileobj=stream, mode="w") as package:
                entry = tarfile.TarInfo("telegram: @private_name" if location == b"NAME" else "safe")
                if location == b"METADATA":
                    entry.type = tarfile.SYMTYPE
                    entry.linkname = "telegram: @private_name"
                package.addfile(entry)
            target.write_bytes(stream.getvalue())
            with self.subTest(location=location):
                result = self.check("--diagnostics", target)
                self.assertEqual(1, result.returncode)
                self.assertEqual(b"", result.stdout)
                self.assertEqual(
                    b"Artifact withheld: possible credential detected. Rule: CONTACT Kind: HANDLE"
                    b" Encoding: RAW Location: " + location, result.stderr.strip(),
                )
        result = self.check("--diagnostics", nested)
        self.assertEqual(1, result.returncode)
        self.assertEqual(b"", result.stdout)
        self.assertEqual(
            b"Artifact withheld: possible credential detected. Rule: CONTACT Kind: EMAIL"
            b" Encoding: RAW Location: CONTENT", result.stderr.strip(),
        )

    def test_non_contact_diagnostic_keeps_existing_message(self):
        target = self.root / "private-name.class"
        target.write_bytes(TOKEN)
        result = self.check("--diagnostics", target)
        self.assertEqual(1, result.returncode)
        self.assertEqual(b"", result.stdout)
        self.assertEqual(
            b"Artifact withheld: possible credential detected. Rule: GITHUB_TOKEN\nCategory: CLASS",
            result.stderr.strip(),
        )

    def test_diagnostics_detect_private_paths_and_contacts_without_printing_them(self):
        log = self.root / "private-name.log"
        for value in (
            "/home/" + "private-name/Documents",
            "/Users/" + "private-name/Library",
            "/Users/" + "runner/Documents",
            "/home/" + "runner private-name/Documents",
            "/".join(("D:", "Users", "runneradmin", "Downloads")),
            "\\".join(("D:", "Users", "private-name", "AppData")),
            "\\\\".join(("C:", "Users", "private-name", "Downloads")),
            "private-name" + "@contact.internal",
            "contact=private-name" + "@contact.internal",
            "phone=+" + "000" * 4,
            "telegram: @private_name",
        ):
            for encoding in ("utf-8", "utf-16le"):
                log.write_bytes(value.encode(encoding))
                self.assert_blocked("--diagnostics", log)
        log.write_text("\n".join((
            "/home/" + "runner/work/project",
            "\\".join(("C:", "Users", "runneradmin", "AppData")),
            "email=test@example.invalid", "test@host.example.org", "contact=<redacted>", "total=10000000000",
            "https://api.example.org/users/lookup", "org.example.Test@1b302c",
        )))
        self.assertEqual(0, self.check("--diagnostics", log).returncode)

    def test_intermediate_links_are_not_optional_even_when_no_file_matches(self):
        target = self.root / "source"
        target.mkdir()
        (target / "report.log").write_text("ok")
        link = self.root / "reports" / "linked"
        link.parent.mkdir()
        link.symlink_to(target, target_is_directory=True)
        for pattern in ("reports/linked/report.log", "reports/*/*.log", "reports/**/*.log",
                        "reports/linked/missing", "reports/*/*.xml", "reports/**/*.xml"):
            with self.subTest(pattern=pattern):
                self.assert_blocked("--optional", pattern, reason=b"inspection incomplete")
        self.assert_blocked(link / "report.log", reason=b"inspection incomplete")
        self.assertEqual(0, self.check("--optional", "source/*.xml").returncode)

    def test_compressed_report_checks_all_member_names_and_comments_within_budget(self):
        report = self.root / "unit.gcov.json.gz"
        base = gzip.compress(b"{}")
        for flag in (8, 16):
            header = base[:3] + bytes([flag]) + base[4:10]
            report.write_bytes(base + header + TOKEN + b"\0" + base[10:])
            self.assert_blocked(report)
        report.write_bytes(base)
        scanner = Scanner()
        scanner.remaining = len(base) + 1
        with self.assertRaises(ValueError):
            scanner.inspect_path(report)

    def test_smoke_credentials_are_withheld_even_when_console_redacts_them(self):
        log = self.root / "ozero-deb-package-smoke.log"
        for value in ("password=private-name", "access_token=private-name",
                      "client_secret: private-name", "proxyPassword=private-name", '{"secret": "private-name"}', "token: private-name",
                      "Authorization: Bearer private-name", "Proxy-Authorization: Basic private-name",
                      "private-key=private-name", "eyJ" + "A" * 24 + ".private-name.signature"):
            for encoding in ("utf-8", "utf-16le"):
                log.write_bytes(value.encode(encoding))
                self.assert_blocked("--diagnostics", "--optional", "ozero-deb-*.log")
        log.write_text("password=<redacted> token=*** authorization: [redacted]\n"
                       "HOME=/home/" + "runner\n" + "\\".join(("C:", "Users", "runneradmin")) + "\n")
        self.assertEqual(0, self.check("--diagnostics", log).returncode)

    def test_log_sanitizer_markers_and_class_templates_are_not_plaintext_fields(self):
        log = self.root / "installed-linux-vpn-smoke.log"
        log.write_text("token=<redacted-token> Authorization=&lt;redacted-token&gt;\n")
        template = self.root / "ProfileIdentity.class"
        template.write_bytes(b"\xca\xfe\xba\xbe\x01\x00\x0apassword=\x01")
        self.assertEqual(0, self.check("--diagnostics", log, template).returncode)
        log.write_text("password=<redacted>private-name")
        self.assert_blocked("--diagnostics", log)
        template.write_bytes(TOKEN)
        self.assert_blocked("--diagnostics", template)

    def test_direct_path_inspection_rejects_intermediate_link(self):
        (self.root / "source").mkdir()
        (self.root / "source" / "report.log").write_text("ok")
        link = self.root / "linked"
        link.symlink_to(self.root / "source", target_is_directory=True)
        with self.assertRaises(ValueError):
            Scanner().inspect_path(link / "report.log")

    def test_jacoco_kotlin_receiver_is_code_but_a_quoted_address_is_private(self):
        report = self.root / "WindowsWfpLease.kt.html"
        code = ('<span class="fc" id="L152">    this@GuardLease.tunnelInterfaceIndex = tunnelInterfaceIndex</span>\n'
                'val input = this@WindowsPacketPipeNativeSession.input\n'
                'fun resolve() = this@WarpRoutedSocksServer.resolve(host, port)\n'
                '    this@DnsOverHttpsUpstreamResolver.lookupIpv4(hostname, cancellation)\n'
                '    this@WindowsOverlappedPacketIo.read(buffer, offset, length, INFINITE)\n'
                'override fun activeConsoleCaller() = this@WinApi.activeConsoleCaller()\n')
        report.write_text(code)
        self.assertEqual(0, self.check("--diagnostics", report).returncode)
        for address in ("private-name" + "@contact.internal", "this" + "@GuardLease.tunnelInterfaceIndex"):
            report.write_text(code + 'val contact = &quot;' + address + '&quot;')
            self.assert_blocked("--diagnostics", report)
        report.write_text(code.replace('id="L152"', 'title="private-name' + '@contact.internal"'))
        self.assert_blocked("--diagnostics", report)
        log = self.root / "session.log"
        log.write_text(code)
        self.assert_blocked("--diagnostics", log)

    def test_jacoco_kotlin_receiver_in_call_arguments_preserves_quoted_addresses(self):
        report = self.root / "GfVpnExitInfo.kt.html"
        line = 'super.connect(InetSocketAddress("127.0.0.1", this@GfVpnExitSocketFactory.port), timeout)'
        for quote in ('"', '&quot;'):
            code = '<span class="fc" id="L56">' + line.replace('"', quote) + '</span>\n'
            report.write_text(code)
            self.assertEqual(0, self.check("--diagnostics", report).returncode)
            for value in ("this@GfVpnExitSocketFactory.port", "note, this@GfVpnExitSocketFactory.port)"):
                report.write_text(code + 'send(message, ' + quote + value + quote + ')')
                self.assert_blocked("--diagnostics", report)

    def test_json_and_compressed_native_coverage_inspect_paths_contacts_and_fields(self):
        for name in ("powershell.json", "go.json", "unit.gcov.json.gz"):
            report = self.root / name
            encode = gzip.compress if name.endswith(".gz") else bytes
            report.write_bytes(encode(b'{"file":"/home/' + b'runner/work/project/test.cpp","lines":[]}'))
            self.assertEqual(0, self.check("--diagnostics", report).returncode)
            for value in (b'{"file":"/home/' + b'private-name/work/test.cpp"}',
                          b'{"note":"private-name' + b'@contact.internal"}',
                          b'{"access_token":"private-name"}'):
                report.write_bytes(encode(value))
                self.assert_blocked("--diagnostics", report)


class ArtifactWorkflowTest(unittest.TestCase):
    def test_report_and_apk_uploads_require_a_successful_scan_even_after_test_failure(self):
        for file in ("ci.yml", "desktop.yml"):
            workflow = (ROOT / ".github/workflows" / file).read_text()
            if file == "ci.yml" and "&inspect-reports" in workflow:
                anchor = re.search(r"      - &inspect-reports\n        (name: .*?)(?=      - name: )", workflow, re.S)
                self.assertIsNotNone(anchor)
                workflow = workflow.replace(anchor[0], "      - " + anchor[1]).replace(
                    "      - *inspect-reports\n", "      - " + anchor[1])
            steps = workflow.split("      - name: ")
            for index, step in enumerate(steps[1:], 1):
                label = step.splitlines()[0].lower()
                if label.startswith("upload ") and any(
                    term in label for term in ("test reports", "debug apk", "diagnostics", "junit results", "thread dumps")
                ):
                    with self.subTest(step=label):
                        self.assertIn("scripts/security/check_artifacts.py", steps[index - 1])
                        self.assertRegex(step, r"if: .*steps\.privacy-[a-z-]+\.outcome == 'success'")

    def test_scans_deb_before_first_upload_and_installed_exe_before_modification(self):
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text()
        candidate = workflow.split("name: Stage and checksum the repacked Debian candidate")[1]
        self.assertIn('check_artifacts.py "$dir"', candidate.split("name: Upload Linux Debian replay candidate")[0])
        installed = workflow.split("if ($installerProcess.ExitCode -ne 0)")[1].split("$originalLauncherHash =")[0]
        self.assertIn("check_artifacts.py $installers[0].FullName $installedAppRoot", installed)
        self.assertIn("if ($LASTEXITCODE -ne 0) { throw", installed)

    def test_coverage_uploads_require_complete_inspection(self):
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text()
        steps = workflow.split("      - name: ")
        for label in ("Upload Python coverage", "Upload desktop Kotlin coverage report",
                      "Upload repository Desktop coverage", "Upload installed Linux JaCoCo receipt",
                      "Upload Windows JaCoCo execution data", "Upload Linux JaCoCo execution data"):
            index = next(i for i, step in enumerate(steps) if step.startswith(label + "\n"))
            inspect = steps[index - 1]
            self.assertIn("scripts/security/check_artifacts.py", inspect)
            step_id = re.search(r"id: ([a-z-]+)", inspect)[1]
            self.assertIn(f"steps.{step_id}.outcome == 'success'", steps[index])
            if label == "Upload installed Linux JaCoCo receipt":
                self.assertIn('check_artifacts.py --diagnostics "$RUNNER_TEMP/desktop-installed-coverage"', inspect)
            if step_id == "linux-jacoco-package":
                self.assertIn('check_artifacts.py --diagnostics "$RUNNER_TEMP/desktop-jacoco-linux.tar"',
                              inspect.split("tar --hard-dereference")[1])

    def test_linux_package_retains_junit_and_execution_data_without_gradle_private_logs(self):
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text()
        step = workflow.split("id: linux-jacoco-package", 1)[1].split("run: |", 1)[1]
        script = step.split("python3 scripts/security/check_artifacts.py", 1)[0]
        script = script.replace("${{ steps.linux-test-completeness.outcome }}", "success")
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            required = {"desktop/build/jacoco/test.exec", "shared-routing-ui/build/jacoco/jvmTest.exec",
                        "desktop/build/classes/kotlin/main/One.class",
                        "shared-routing-ui/build/classes/kotlin/jvm/main/Two.class"}
            private = set()
            for directory in ("desktop/build/test-results/test", "shared-routing-ui/build/test-results/jvmTest"):
                required.update({f"{directory}/TEST-A.xml", f"{directory}/TEST-B.xml"})
                private.update({f"{directory}/binary/output.bin", f"{directory}/notes.xml"})
            for name in required | private:
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"fixture")
            env = dict(os.environ, RUNNER_TEMP=temp, GITHUB_RUN_ID="1", GITHUB_SHA="a" * 40)
            subprocess.run(["bash", "-c", script], cwd=root, env=env, check=True)
            with tarfile.open(root / "desktop-jacoco-linux.tar") as package:
                names = set(package.getnames())
            self.assertFalse(required - names)
            self.assertFalse(private & names)
            self.assertIn("desktop/build/jacoco/linux-completed.txt", names)

    def test_native_coverage_uploads_require_matching_scans(self):
        workflow = (ROOT / ".github/workflows/coverage-only.yml").read_text()
        steps = workflow.split("      - name: ")
        uploads = [i for i, step in enumerate(steps) if "uses: actions/upload-artifact@" in step]
        self.assertEqual(4, len(uploads))
        for index in uploads:
            previous = steps[index - 1]
            self.assertIn("scripts/security/check_artifacts.py --diagnostics", previous)
            step_id = re.search(r"id: ([a-z-]+)", previous)[1]
            self.assertIn(f"steps.{step_id}.outcome == 'success'", steps[index])
            for path in steps[index].split("path: |\n")[1].split("          if-no-files-found:")[0].splitlines():
                self.assertIn(path.strip().replace("${{ runner.temp }}", "$RUNNER_TEMP"), previous)

    def test_android_coverage_uploads_require_the_same_staging_directory_and_success(self):
        workflow = (ROOT / ".github/workflows/ci.yml").read_text()
        steps = workflow.split("      - name: ")
        uploads = [i for i, step in enumerate(steps) if step.startswith("Upload fresh coverage data\n")]
        self.assertTrue(uploads)
        for index in uploads:
            previous, upload = steps[index - 1], steps[index]
            marker = re.search(r"id: (stage-[a-z-]+)", previous)[1]
            self.assertIn("!cancelled()", previous)
            self.assertIn("scripts.coverage.android_shards stage ", previous)
            directory = re.search(r'"\$RUNNER_TEMP/([^"]+)"', previous)[1]
            self.assertIn(f"steps.{marker}.outcome == 'success'", upload)
            self.assertIn("path: $" + "{{ runner.temp }}/" + directory + "/", upload)

    def test_fptn_marker_belongs_to_the_same_directory_as_its_reports(self):
        workflow = (ROOT / ".github/workflows/coverage-only.yml").read_text()
        job = workflow.split("  native-fptn:\n")[1].split("  powershell:\n")[0]
        marker = re.search(r'> "([^"]+/coverage-origin.txt)"', job)[1]
        inspect = job.split("id: privacy-fptn")[1].split("      - name: Upload")[0]
        self.assertIn(f'"{marker}"', inspect)
        self.assertNotIn("--optional", inspect)

    def test_secondary_diagnostics_scan_every_published_file_and_summary(self):
        for file in ("desktop-deb-replay.yml", "soak.yml", "throughput-bench.yml"):
            workflow = (ROOT / ".github/workflows" / file).read_text()
            steps = workflow.split("      - name: ")
            publications = [i for i, step in enumerate(steps) if "uses: actions/upload-artifact@" in step
                            or step.startswith("Write job summary\n")]
            self.assertEqual({"desktop-deb-replay.yml": 1, "soak.yml": 2, "throughput-bench.yml": 3}[file],
                             len(publications))
            for index in publications:
                step = steps[index]
                marker = re.search(r"if: always\(\) && steps\.(privacy-[a-z-]+)\.outcome == 'success'", step)
                self.assertIsNotNone(marker, step.splitlines()[0])
                scan = next(block for block in steps[:index] if "id: " + marker[1] + "\n" in block)
                self.assertIn("if: always()", scan)
                self.assertIn("scripts/security/check_artifacts.py --diagnostics", scan)
                files = re.findall(r'cat (\S+) >> "\$GITHUB_STEP_SUMMARY"', step)
                if "path: " in step:
                    paths = step.split("path: ", 1)[1]
                    files = re.findall(r"^            (\S.*)$", paths, re.M) if paths.startswith("|") else [
                        paths.splitlines()[0]]
                self.assertTrue(files)
                for path in files:
                    self.assertIn(path.replace("$" + "{{ runner.temp }}", "$RUNNER_TEMP"), scan)

    def test_smoke_console_and_upload_require_diagnostics_inspection(self):
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text()
        launcher = workflow.split('smoke_log="$RUNNER_TEMP/ozero-deb-package-smoke.log"')[1].split(
            "grep -Fqx 'OZERO_LINUX_PACKAGE_SMOKE_OK'")[0]
        self.assertLess(launcher.index('check_artifacts.py --diagnostics "$smoke_log"'),
                        launcher.index('cat "$smoke_log"'))
        steps = workflow.split("      - name: ")
        upload = next(i for i, step in enumerate(steps) if step.startswith("Upload Linux Debian smoke diagnostics"))
        self.assertIn("steps.privacy-smoke.outcome == 'success'", steps[upload])
        self.assertIn("id: privacy-smoke", steps[upload - 1])
        self.assertIn("check_artifacts.py --diagnostics", steps[upload - 1])
        for pattern in ("ozero-deb-*.log", "installed-linux-*.log"):
            self.assertIn(f'"$RUNNER_TEMP/{pattern}"', steps[upload - 1])
