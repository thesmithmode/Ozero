import os
import pathlib
import re
import shutil
import subprocess
import tempfile


ROOT = pathlib.Path(__file__).resolve().parents[2]
SERVICE_SOURCE = ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/vpn/windows/service"


class WindowsServiceSmokeChecks:
    def test_windows_package_runs_default_dacl_diagnostics_contract(self):
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        job = workflow.split("\n  windows-package:\n", 1)[1].split("\n  windows-", 1)[0]
        test = ("desktop.tests.test_windows_network_service_contract."
                "WindowsServiceSmokeContractTest."
                "test_default_dacl_diagnostics_are_bounded_and_do_not_disclose_sids")
        self.assertEqual(workflow.count(test), 1)
        self.assertIn("runs-on: windows-2022", job)
        step = job.split("      - name: Test limited-token diagnostics\n", 1)[1].split("\n      - ", 1)[0]
        self.assertLess(job.index("actions/setup-python@"), job.index("      - name: Test limited-token diagnostics"))
        self.assertIn("working-directory: ${{ github.workspace }}", step)
        self.assertIn("shell: pwsh", step)
        self.assertIn("Get-Command pwsh -ErrorAction Stop", step)
        self.assertIn("python -m unittest " + test + " -v", step)
        self.assertNotIn("continue-on-error", step)
        self.assertNotRegex(step, r"(?m)^\s+if:")

    def test_default_dacl_diagnostics_are_bounded_and_do_not_disclose_sids(self):
        if os.name != "nt" or not shutil.which("pwsh"):
            self.skipTest("Windows PowerShell is required")
        helper = str(ROOT / "desktop/tests/Invoke-LimitedTokenProcess.ps1").replace("'", "''")
        command = f"""
$text = Get-Content -LiteralPath '{helper}' -Raw
$source = [regex]::Match($text, "(?s)\\`$source = @'\\r?\\n(.*?)\\r?\\n'@").Groups[1].Value
Add-Type -TypeDefinition $source
$userSid = [System.Security.Principal.SecurityIdentifier]::new('S-1-5-21-1-2-3-1001')
$privateAcl = [Ozero.Ci.RestrictedTokenProcess]::PrivateObjectAcl($userSid)
if ($privateAcl.Count -ne 1 -or $privateAcl[0].SecurityIdentifier -ne $userSid -or
    $privateAcl[0].AceQualifier -ne 'AccessAllowed' -or $privateAcl[0].AccessMask -ne 0x10000000 -or
    $privateAcl[0].AceFlags -ne 'None') {{
    throw 'The limited runner must create private objects for its own user only'
}}
$cases = @(
    @('D:(A;;GA;;;S-1-5-21-1-2-3-1001)', 'user-allow-present'),
    @('D:(A;;GA;;;SY)', 'user-allow-absent'),
    @('D:(D;;GA;;;S-1-5-21-1-2-3-1001)', 'user-allow-absent')
)
foreach ($case in $cases) {{
    $descriptor = [System.Security.AccessControl.RawSecurityDescriptor]::new($case[0])
    $actual = [Ozero.Ci.RestrictedTokenProcess]::DescribeDefaultDacl($descriptor.DiscretionaryAcl, $userSid)
    if ($actual -cne $case[1]) {{ throw 'Unexpected DACL diagnostic category' }}
}}
if ([Ozero.Ci.RestrictedTokenProcess]::DescribeDefaultDacl($null, $userSid) -cne 'null') {{
    throw 'Unexpected null DACL category'
}}
"""
        result = subprocess.run([shutil.which("pwsh"), "-NoProfile", "-NonInteractive", "-Command", command],
                                check=False, capture_output=True, text=True, timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_installed_warp_smoke_requires_unelevated_ui_and_starts_via_broker(self):
        smoke = (ROOT / "desktop/src/smoke/kotlin/ru/ozero/desktop/DesktopWindowsPackageSmoke.kt").read_text(encoding="utf-8")
        connection = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/engines/warp/DesktopWarpConnection.kt").read_text(encoding="utf-8")
        starter = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/engines/warp/DesktopWarpPlatformStarter.kt").read_text(encoding="utf-8")
        selector = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/engines/warp/DesktopWarpStartupSelector.kt").read_text(encoding="utf-8")
        self.assertIn("WindowsElevationStatus.UNELEVATED", smoke)
        self.assertIn("DesktopWarpPlatformStarter(", connection)
        self.assertIn("DesktopWarpStartupSelector(\n        platformStarter,", connection)
        self.assertIn("startupSelector.start(", connection)
        self.assertIn("platformStarter.start(", selector)
        self.assertIn("WindowsNetworkBrokerClient.shared.startWarpSession", starter)
        self.assertIn("OZERO_WINDOWS_PACKAGE_SMOKE_OK", smoke)
        self.assertIn('"package:broker-health-check-started"', smoke)
        self.assertIn('"package:broker-health-verified"', smoke)
        self.assertIn('"package:broker-health-$stage"', smoke)
        self.assertIn('"package:generated-warp-started"', smoke)
        self.assertIn('"package:health-check-started"', smoke)
        self.assertIn('"package:warp-rollback-started"', smoke)
        self.assertIn('"package:hev-started"', smoke)
        warp_smoke = (ROOT / "desktop/src/smoke/kotlin/ru/ozero/desktop/DesktopWarpPackageSmoke.kt").read_text(encoding="utf-8")
        self.assertIn('"package:generated-warp-runtime-started"', warp_smoke)
        self.assertIn('"package:generated-warp-runtime-active"', warp_smoke)
        self.assertIn('"package:generated-warp-runtime-stop-started"', warp_smoke)
        self.assertIn('"package:generated-warp-runtime-stop-completed"', warp_smoke)
        self.assertIn('"package:$stagePrefix-cleanup-attempt-1-started"', warp_smoke)
        self.assertIn('"package:$stagePrefix-cleanup-attempt-2-started"', warp_smoke)
        self.assertIn("firstStopFailure?.cause !is DefinitiveWindowsBrokerStopRejection", warp_smoke)
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        self.assertIn("'service-diagnostics.log' = 'service-diagnostics.log'", workflow)
        self.assertIn("Installed WARP smoke left an AmneziaWG tunnel service registered", workflow)
        self.assertIn("Installed WARP smoke left service-owned runtime files behind", workflow)
        limited_token_helper = (ROOT / "desktop/tests/Invoke-LimitedTokenProcess.ps1").read_text(encoding="utf-8")
        self.assertIn("WaitForExit($TimeoutSeconds * 1000)", limited_token_helper)
        self.assertIn('RecordStage("process-created pid=" + processInfo.dwProcessId)', limited_token_helper)
        self.assertIn('RecordStage("process-resumed")', limited_token_helper)
        self.assertIn('RecordStage("process-wait-timeout")', limited_token_helper)
        self.assertIn("WaitForExit(15000)", limited_token_helper)
        self.assertIn("taskkill.exe') /PID $process.Id /T /F", limited_token_helper)
        self.assertIn("-TimeoutSeconds 300", workflow)
        main = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/Main.kt").read_text(encoding="utf-8")
        self.assertIn('recordWindowsHealthcheckStage("main-entered")', main)
        self.assertIn("stage: (String) -> Unit = ::recordWindowsHealthcheckStage", main)
        self.assertIn('stage("health-rpc-entered")', main)
        self.assertIn('stage("health-rpc-returned")', main)
        self.assertIn("$env:OZERO_WINDOWS_HEALTHCHECK_STAGE = $healthcheckStagePath", workflow)
        self.assertIn("$userTempDirectory = Join-Path $env:LOCALAPPDATA 'Temp'", workflow)
        self.assertIn("Join-Path $userTempDirectory 'ozero-healthcheck-stages.txt'", workflow)
        self.assertIn("Join-Path $userTempDirectory 'ozero-installed-warp-smoke-result.txt'", workflow)
        self.assertIn("-TimeoutSeconds 30", workflow)
        self.assertIn("WindowsNetworkBrokerClient.shared.startHevSession", smoke)
        self.assertIn("udpMode = false", smoke)
        self.assertIn("Installed HEV smoke left service-owned runtime files behind", workflow)

    def test_limited_token_failures_use_the_bounded_safe_stage_allowlist(self):
        helper = (ROOT / "desktop/tests/Invoke-LimitedTokenProcess.ps1").read_text(encoding="utf-8")
        sanitizer = (ROOT / "desktop/tests/Get-SafeSmokeStages.ps1").read_text(encoding="utf-8")
        self.assertIn("Get-SafeSmokeStages.ps1", helper)
        self.assertIn("Get-SafeSmokeStages -Path $stagePath", helper)
        self.assertIn("limited-token Ozero smoke exited with code $($process.ExitCode). Stages: $stages", helper)
        self.assertIn("if ($safeStages.Count -gt 40) { $safeStages.RemoveAt(0) }", sanitizer)
        self.assertIn("stage summary unavailable", sanitizer)
        self.assertIn("health-rpc-entered", sanitizer)
        self.assertIn("service-identity-process", sanitizer)
        self.assertIn("generated-warp-runtime-stop-started", sanitizer)
        for stage in ("ok", "access-denied", "other-error", "invalid-handles", "close-failed", "unavailable"):
            self.assertIn(f"'pipe-probe-{stage}'", sanitizer)
        smoke_source = (
            ROOT / "desktop/src/smoke/kotlin/ru/ozero/desktop/DesktopWindowsPackageSmoke.kt"
        ).read_text(encoding="utf-8")
        self.assertIn("WindowsPipeProbe.report(reportStage)", smoke_source)
        self.assertLess(
            smoke_source.index("WindowsPipeProbe.report(reportStage)"),
            smoke_source.index("InstalledWindowsDirectSmoke.run(reportStage)"),
        )
        self.assertIn("warp-(installed|synthetic)-cleanup-attempt-[12]", sanitizer)
        self.assertIn("scm-config", sanitizer)
        self.assertNotIn("Get-Content -LiteralPath $stagePath -Raw", helper)

    def test_installed_packet_smoke_requires_both_kinds_and_two_restored_exchanges(self):
        helper = (ROOT / "desktop/tests/Invoke-LimitedTokenProcess.ps1").read_text(encoding="utf-8")
        stages = (ROOT / "desktop/tests/Get-SafeSmokeStages.ps1").read_text(encoding="utf-8")
        smoke = (ROOT / "desktop/src/smoke/kotlin/ru/ozero/desktop/InstalledWindowsPacketSmoke.kt").read_text(
            encoding="utf-8",
        )
        self.assertIn("Assert-PacketSmokeStages -Path $env:OZERO_WINDOWS_HEALTHCHECK_STAGE", helper)
        self.assertIn("foreach ($kind in @('urnetwork', 'fptn'))", stages)
        self.assertIn("@('device-ready', 'echo-verified', 'routes-restored')", stages)
        self.assertIn(".Count -ne 2", stages)
        self.assertIn("$pipeProbeStages.Count -ne 1", stages)
        self.assertIn("repeat(2) { runScenario(scenario, routesBefore, reportStage) }", smoke)
        self.assertIn("WindowsPacketTunnelKind.URNETWORK", smoke)
        self.assertIn("WindowsPacketTunnelKind.FPTN", smoke)
        self.assertIn("fptn-packet-echo-verified", stages)

    def test_pipe_probe_stage_requires_one_exact_known_result(self):
        powershell = shutil.which("pwsh")
        if powershell is None:
            self.skipTest("PowerShell is unavailable")
        script = str(ROOT / "desktop/tests/Get-SafeSmokeStages.ps1").replace("'", "''")
        stages = [
            f"package:{kind}-packet-{stage}"
            for kind in ("urnetwork", "fptn")
            for stage in ("device-ready", "echo-verified", "routes-restored")
            for _ in range(2)
        ] + [
            f"package:{stage}"
            for stage in ("direct-policy-active", "direct-https-dns-verified", "direct-routes-restored")
        ]
        categories = ("ok", "access-denied", "other-error", "invalid-handles", "close-failed", "unavailable")
        cases = [([f"package:pipe-probe-{category}"], True) for category in categories]
        cases += [([], False), (["package:pipe-probe-ok"] * 2, False),
                  (["package:pipe-probe-ok-private"], False)]
        with tempfile.TemporaryDirectory() as directory:
            fixture = pathlib.Path(directory) / "stages.txt"
            for extra, expected in cases:
                with self.subTest(extra=extra):
                    fixture.write_text("\n".join(stages + extra), encoding="utf-8")
                    safe_fixture = str(fixture).replace("'", "''")
                    result = subprocess.run(
                        [powershell, "-NoLogo", "-NoProfile", "-NonInteractive", "-Command",
                         f"$ErrorActionPreference = 'Stop'; . '{script}'; Assert-PacketSmokeStages -Path '{safe_fixture}'"],
                        check=False, capture_output=True, text=True, timeout=30,
                    )
                    self.assertEqual(result.returncode == 0, expected, result.stderr)

    def _stage_matcher(self, sanitizer):
        declared_patterns = re.findall(
            r"^\s*\$([A-Za-z]+Pattern) = '([^']+)'$",
            sanitizer,
            re.MULTILINE,
        )
        self.assertGreaterEqual(len(declared_patterns), 7)
        compiled_line_patterns = {name: re.compile(pattern) for name, pattern in declared_patterns}
        package_patterns_match = re.search(r"\$packagePatterns = @\((.*?)^\s*\)", sanitizer, re.DOTALL | re.MULTILINE)
        package_stages_match = re.search(r"\$packageStages = @\((.*?)^\s*\)", sanitizer, re.DOTALL | re.MULTILINE)
        self.assertIsNotNone(package_patterns_match)
        self.assertIsNotNone(package_stages_match)
        package_patterns = [
            re.compile(pattern)
            for pattern in re.findall(r"^\s*'([^']+)'[,]?$", package_patterns_match.group(1), re.MULTILINE)
        ]
        package_stages = set(re.findall(r"'([^']+)'", package_stages_match.group(1)))
        self.assertGreaterEqual(len(package_patterns), 8)

        def accepted(line):
            package_match = compiled_line_patterns["packageLinePattern"].fullmatch(line)
            if package_match:
                stage = package_match.group(1)
                return stage in package_stages or any(pattern.fullmatch(stage) for pattern in package_patterns)
            if compiled_line_patterns["packageFailurePattern"].fullmatch(line):
                return True
            if compiled_line_patterns["mainLinePattern"].fullmatch(line):
                return True
            if compiled_line_patterns["healthEnteredPattern"].fullmatch(line):
                return True
            if compiled_line_patterns["healthReturnedPattern"].fullmatch(line):
                return True
            return False

        return accepted

    def test_safe_stage_allowlist_regexes_are_valid_narrow_and_bounded(self):
        sanitizer = (ROOT / "desktop/tests/Get-SafeSmokeStages.ps1").read_text(encoding="utf-8")
        accepted = self._stage_matcher(sanitizer)

        for line in (
            "package:pipe-early-inherited-pipe-probe-access-denied",
            "package:pipe-late-noninherited-pipe-probe-ok",
            "package:pipe-probe-ok",
            "package:pipe-probe-access-denied",
            "package:pipe-private-pipe-probe-ok",
            "package:generated-warp-runtime-stop-started",
            "package:warp-installed-result-ACTIVE",
            "package:warp-rollback-failure-ROUTE_CONFIGURATION",
            "package:warp-installed-cleanup-attempt-1-failed",
            "package:warp-rollback-route-query-launch-failed-createprocess-error-5",
            "package:warp-rollback-route-query-launch-failed-createpipe-error-4294967295",
            "package:warp-rollback-route-query-launch-failed-unknown",
            "package:warp-client-broker-scm-config-size-win32-5",
            "package:broker-health-broker-scm-open-failed-win32-5",
            "package:failed type=IllegalStateException",
            "package:hev-upstream-client-accepted",
            "package:hev-upstream-socks-methods-received",
            "package:hev-upstream-socks-no-auth-response-sent",
            "package:hev-upstream-client-idle-closed",
            "package:hev-upstream-socks-command-connect",
            "package:hev-upstream-socks-command-unsupported",
            "package:hev-upstream-socks-connect-received",
            "package:hev-upstream-socks-connect-destination-verified",
            "package:hev-upstream-socks-connect-reply-sent",
            "package:hev-upstream-client-failed-SocketException",
            "package:hev-upstream-socks-connect-accepted",
            "package:hev-upstream-http-request-received",
            "package:hev-upstream-http-response-sent",
            "package:hev-http-request-sent",
            "package:hev-http-response-headers-received",
            "main-entered",
        ):
            self.assertTrue(accepted(line), line)
        for line in (
            "package:pipe-early-inherited-pipe-probe-ok-private-secret",
            "package:pipe-probe-access-denied-private-secret",
            "package:pipe-private-pipe-probe-ok-private-secret",
            r"C:\Users" r"\runner\secret.txt",
            "https://private.example/profile?token=secret",
            "package:../../secret.txt",
            "package:warp-installed-failure-SECRET_PATH",
            "package:warp-rollback-failure-ROUTE_CONFIGURATION_PRIVATE",
            "package:warp-installed-unrecognized-event",
            "package:warp-rollback-route-query-launch-failed-createprocess-error-4294967296",
            "package:warp-rollback-route-query-launch-failed-createprocess-error-12345678901",
            "package:warp-rollback-route-query-launch-failed-createprocess-error-5-C:\\Users" "\\runner\\secret.exe",
            "package:warp-rollback-route-query-launch-failed-createprocess-error-5-private-text",
            "package:failed type=IllegalStateException; read secret",
        ):
            self.assertFalse(accepted(line), line)
        for field in ("profile-readable", "cwd-readable", "java-available", "fallback-selected",
                      "child-available", "attempted", "started", "stdin-closed", "output-present",
                      "exited", "exit-ok", "cleanup-verified", "unavailable"):
            for value in ("true", "false"):
                self.assertTrue(accepted(f"package:direct-child-probe-{field}-{value}"))
        for line in ("package:direct-child-probe-unknown-true",
                     "package:direct-child-probe-exit-ok-true-private-secret",
                     "package:direct-child-probe-profile-readable-private-secret"):
            self.assertFalse(accepted(line), line)
        self.assertIn("$safeStages.Add($safeStage)", sanitizer)
        self.assertIn("if ($safeStages.Count -gt 40) { $safeStages.RemoveAt(0) }", sanitizer)
        self.assertLess(sanitizer.index("$safeStages.Add($safeStage)"), sanitizer.index("if ($safeStages.Count -gt 40)"))
        self.assertNotIn("continue", sanitizer)

    def test_safe_stage_filter_rejects_untrusted_inputs_and_keeps_known_diagnostics(self):
        powershell = shutil.which("pwsh")
        if powershell is None:
            self.skipTest("PowerShell is unavailable")
        sanitizer = ROOT / "desktop/tests/Get-SafeSmokeStages.ps1"
        stage_file = "12345678-1234-1234-1234-123456789abc"
        with tempfile.TemporaryDirectory() as temp_directory:
            fixture = pathlib.Path(temp_directory) / "stages.txt"
            fixture.write_text(
                "\n".join(
                    (
                        "main-entered",
                        f"health-rpc-entered request={stage_file} clientPid=42",
                        f"request={stage_file} clientPid=42 client:wait-pipe-returned succeeded=false win32Error=5",
                        "package:warp-client-broker-scm-config-size-win32-5",
                        "package:generated-warp-runtime-stop-started",
                        "package:warp-rollback-route-query-launch-failed-createprocess-error-5",
                        "package:warp-rollback-route-query-launch-failed-unknown",
                        "package:warp-installed-cleanup-attempt-1-failed",
                        *(f"package:direct-failed-{category}" for category in (
                            "validation-launch-io", "validation-launch-pipe", "validation-launch-access-denied",
                            "validation-launch-pipe-access-denied", "validation-launch-pipe-invalid-handle",
                            "validation-launch-pipe-memory", "validation-launch-pipe-invalid-parameter",
                            "validation-launch-pipe-resources", "validation-launch-pipe-other",
                            "validation-launch-file-missing", "validation-launch-path-missing",
                            "validation-launch-invalid-executable", "validation-launch-elevation-required",
                            "validation-launch-win32-other", "validation-launch-other-io",
                            "validation-output-io", "validation-stdin-open-io", "validation-stdin-write-io",
                            "validation-stdin-close-io", "validation-wait-io",
                        )),
                        "package:direct-failed-validation-launch-io-private-secret",
                        "package:direct-failed-validation-launch-pipe-invalid-parameter-private-secret",
                        "package:direct-child-probe-profile-readable-true",
                        "package:direct-child-probe-started-false",
                        "package:direct-child-probe-exit-ok-true",
                        "package:direct-child-probe-exit-ok-true-private-secret",
                        "package:direct-child-probe-unknown-true",
                        "package:failed type=IllegalStateException",
                        r"C:\\Users" r"\\runner\\secret.txt",
                        "https://private.example/profile?token=secret",
                    ),
                ),
                encoding="utf-8",
            )
            safe_script = str(sanitizer).replace("'", "''")
            safe_fixture = str(fixture).replace("'", "''")
            module_directory = pathlib.Path(temp_directory) / "modules"
            module_directory.mkdir()
            environment = os.environ.copy()
            environment["PSModulePath"] = str(module_directory)
            result = subprocess.run(
                [
                    powershell,
                    "-NoLogo",
                    "-NoProfile",
                    "-NonInteractive",
                    "-Command",
                    f". '{safe_script}'; Get-SafeSmokeStages -Path '{safe_fixture}'",
                ],
                check=False,
                capture_output=True,
                env=environment,
                text=True,
                timeout=30,
            )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assert_safe_stage_summary(result.stdout.strip())
        self.assertIn("package:direct-child-probe-profile-readable-true", result.stdout)
        self.assertIn("package:direct-child-probe-started-false", result.stdout)
        self.assertIn("package:direct-child-probe-exit-ok-true", result.stdout)
        self.assertNotIn("package:direct-child-probe-unknown-true", result.stdout)

    def test_safe_stage_filter_keeps_early_pipe_results_after_later_stages(self):
        powershell = shutil.which("pwsh")
        if powershell is None:
            self.skipTest("PowerShell is unavailable")
        script = str(ROOT / "desktop/tests/Get-SafeSmokeStages.ps1").replace("'", "''")
        with tempfile.TemporaryDirectory() as directory:
            fixture = pathlib.Path(directory) / "stages.txt"
            fixture.write_text("\n".join([
                "package:pipe-early-inherited-pipe-probe-access-denied",
                "package:pipe-early-noninherited-pipe-probe-ok",
                "package:pipe-private-pipe-probe-ok",
                "package:pipe-early-token-dacl-user-allow-absent",
                "package:pipe-runner-token-dacl-user-allow-present",
                "package:pipe-restricted-token-dacl-user-allow-absent",
                *(["package:hev-started"] * 50),
                "package:pipe-late-inherited-pipe-probe-access-denied",
                "package:pipe-early-token-dacl-user-allow-absent-private-secret",
                "package:pipe-runner-token-dacl-user-allow-present-private-secret",
            ]), encoding="utf-8")
            path = str(fixture).replace("'", "''")
            result = subprocess.run(
                [powershell, "-NoLogo", "-NoProfile", "-NonInteractive", "-Command",
                 f". '{script}'; Get-SafeSmokeStages -Path '{path}'"],
                check=False, capture_output=True, text=True, timeout=30,
            )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("package:pipe-early-inherited-pipe-probe-access-denied", result.stdout)
        self.assertIn("package:pipe-early-noninherited-pipe-probe-ok", result.stdout)
        self.assertIn("package:pipe-private-pipe-probe-ok", result.stdout)
        self.assertIn("package:pipe-early-token-dacl-user-allow-absent", result.stdout)
        self.assertIn("package:pipe-runner-token-dacl-user-allow-present", result.stdout)
        self.assertIn("package:pipe-restricted-token-dacl-user-allow-absent", result.stdout)
        self.assertNotIn("private-secret", result.stdout)
        self.assertIn("package:pipe-late-inherited-pipe-probe-access-denied", result.stdout)

    def test_safe_stage_filter_bounds_total_history_and_rejects_forged_early_results(self):
        powershell = shutil.which("pwsh")
        if powershell is None:
            self.skipTest("PowerShell is unavailable")
        script = str(ROOT / "desktop/tests/Get-SafeSmokeStages.ps1").replace("'", "''")
        early = [
            "package:pipe-early-inherited-pipe-probe-access-denied",
            "package:pipe-early-noninherited-pipe-probe-ok",
        ]
        late = "package:pipe-late-inherited-pipe-probe-access-denied"
        for count in range(3):
            with self.subTest(early_count=count), tempfile.TemporaryDirectory() as directory:
                fixture = pathlib.Path(directory) / "stages.txt"
                fixture.write_text("\n".join([
                    *(["package:pipe-early-inherited-pipe-probe-ok"] if count else []),
                    *early[:count],
                    "main-entered",
                    *(["package:hev-started"] * 50),
                    late,
                    "package:pipe-early-inherited-pipe-probe-ok-private-secret",
                    "package:pipe-early-inherited-pipe-probe-private-secret",
                ]), encoding="utf-8")
                path = str(fixture).replace("'", "''")
                result = subprocess.run(
                    [powershell, "-NoLogo", "-NoProfile", "-NonInteractive", "-Command",
                     f". '{script}'; Get-SafeSmokeStages -Path '{path}'"],
                    check=False, capture_output=True, text=True, timeout=30,
                )
                self.assertEqual(result.returncode, 0, result.stderr)
                stages = result.stdout.strip().split(", ")
                self.assertEqual(stages, early[:count] + ["package:hev-started"] * (39 - count) + [late])

    def assert_safe_stage_summary(self, summary):
        self.assertIn("health-rpc:wait-pipe-returned", summary)
        self.assertIn("package:warp-client-broker-scm-config-size-win32-5", summary)
        self.assertIn("package:warp-installed-cleanup-attempt-1-failed", summary)
        self.assertIn("package:warp-rollback-route-query-launch-failed-createprocess-error-5", summary)
        self.assertIn("package:warp-rollback-route-query-launch-failed-unknown", summary)
        for category in (
            "validation-launch-io", "validation-launch-pipe", "validation-launch-access-denied",
            "validation-launch-pipe-access-denied", "validation-launch-pipe-invalid-handle",
            "validation-launch-pipe-memory", "validation-launch-pipe-invalid-parameter",
            "validation-launch-pipe-resources", "validation-launch-pipe-other",
            "validation-launch-file-missing",
            "validation-launch-path-missing", "validation-launch-invalid-executable",
            "validation-launch-elevation-required", "validation-launch-win32-other", "validation-launch-other-io",
            "validation-output-io", "validation-stdin-open-io", "validation-stdin-write-io",
            "validation-stdin-close-io", "validation-wait-io",
        ):
            self.assertIn(f"package:direct-failed-{category}", summary.split(", "))
        self.assertIn("package:failed type=IllegalStateException", summary)
        self.assertNotIn("secret", summary)
        self.assertNotIn("https://", summary)

    def test_installed_windows_hev_smoke_proves_http_dns_reconnect_and_route_restore(self):
        smoke = (ROOT / "desktop/src/smoke/kotlin/ru/ozero/desktop/DesktopWindowsPackageSmoke.kt").read_text(
            encoding="utf-8",
        )
        self.assertIn("verifyInstalledHevTraffic(reportStage)", smoke)
        self.assertIn("repeat(cycles)", smoke)
        self.assertIn("= ::requestInstalledHttpMarker,", smoke)
        self.assertIn("val response = http(", smoke)
        self.assertIn("dns: (String) -> Unit = InstalledDnsProbe::verify", smoke)
        self.assertIn("snapshot: (Set<String>) -> List<String> = { routeSnapshot(it) }", smoke)
        self.assertIn('{ reportStage("package:hev-http-connected") }', smoke)
        self.assertIn('{ stage -> reportStage("package:hev-$stage") }', smoke)
        self.assertIn("dns(destination)", smoke)
        self.assertIn("val observedPrefixes = setOf(prefix, bypassPrefix)", smoke)
        self.assertIn("bypassRoutes = listOf(bypassPrefix)", smoke)
        self.assertIn("check(observedPrefixes.all", smoke)
        self.assertIn("snapshot(observedPrefixes) == routesBefore", smoke)
        self.assertIn('reportStage("package:hev-reconnect-verified")', smoke)

    def test_windows_installed_smoke_launches_with_verified_same_user_limited_token(self):
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        smoke_helper = (ROOT / "desktop/tests/Invoke-LimitedTokenProcess.ps1").read_text(encoding="utf-8")
        signing_start = workflow.index("$signedFiles = @(")
        signing_setup = workflow[signing_start:workflow.index("New-PackageManifest.ps1", signing_start)]
        installed_smoke = workflow[
            workflow.index("function Invoke-InstalledOzeroCommand"):workflow.index("try {", workflow.index("function Invoke-InstalledOzeroCommand"))
        ]
        self.assertIn("if ($item.IsReadOnly) { $item.IsReadOnly = $false }", signing_setup)
        self.assertLess(signing_setup.index("$item.IsReadOnly = $false"), signing_setup.index("Set-AuthenticodeSignature"))
        self.assertIn("Invoke-LimitedTokenProcess.ps1", installed_smoke)
        self.assertNotIn("Start-Process", installed_smoke)
        self.assertIn("CreateRestrictedToken", smoke_helper)
        self.assertIn("LUA_TOKEN", smoke_helper)
        self.assertIn("DISABLE_MAX_PRIVILEGE", smoke_helper)
        self.assertIn("TokenElevation", smoke_helper)
        self.assertIn("TokenUser", smoke_helper)
        self.assertIn("TokenSessionId", smoke_helper)
        self.assertIn("WTSGetActiveConsoleSessionId", smoke_helper)
        self.assertIn("CheckTokenMembership", smoke_helper)
        self.assertIn("elevation.TokenIsElevated != 0", smoke_helper)
        self.assertIn("ReadUserSid(token), expectedSid", smoke_helper)
        self.assertIn("ReadSessionId(token) != expectedSession", smoke_helper)
        administrator_check = smoke_helper[
            smoke_helper.index("private static Boolean IsAdministrator"):
            smoke_helper.index("private static void ThrowLastError")
        ]
        self.assertIn("DuplicateToken(token, SecurityImpersonation, out impersonationToken)", administrator_check)
        self.assertIn("CheckTokenMembership(impersonationToken, adminSid, out member)", administrator_check)
        self.assertIn("CloseHandle(impersonationToken)", administrator_check)
        self.assertIn("TokenAdjustDefault = 0x0080", smoke_helper)
        self.assertIn("TokenAssignPrimary | TokenAdjustDefault, out parentToken", smoke_helper)
        self.assertIn("OpenProcessToken(processInfo.hProcess, TokenQuery | TokenDuplicate, out childToken)", smoke_helper)
        self.assertIn("CreateRestrictedToken(", smoke_helper)
        self.assertIn("DISABLE_MAX_PRIVILEGE | LUA_TOKEN", smoke_helper)
        self.assertIn("CreateProcessAsUserW", smoke_helper)
        self.assertIn("CREATE_SUSPENDED", smoke_helper)
        self.assertIn("ResumeThread", smoke_helper)
        self.assertIn("$userTempDirectory = Join-Path $localAppData 'Temp'", smoke_helper)
        self.assertIn("$env:TEMP = $userTempDirectory", smoke_helper)
        self.assertIn("$env:TMP = $userTempDirectory", smoke_helper)
        self.assertIn("$env:TMPDIR = $userTempDirectory", smoke_helper)
        self.assertIn("$env:TEMP = $previousTemp", smoke_helper)
        self.assertIn("WaitForExit($TimeoutSeconds * 1000)", smoke_helper)
        self.assertIn("taskkill.exe", smoke_helper)

    def test_limited_token_helper_can_run_twice_in_one_powershell_session(self):
        smoke_helper = (ROOT / "desktop/tests/Invoke-LimitedTokenProcess.ps1").read_text(encoding="utf-8")
        self.assertRegex(
            smoke_helper,
            r"if \(\$null -eq \('Ozero\.Ci\.RestrictedTokenProcess' -as \[type\]\)\)\s*\{\s*"
            r"Add-Type -TypeDefinition \$source -Language CSharp\s*\}",
        )
        self.assertEqual(smoke_helper.count("Add-Type -TypeDefinition $source -Language CSharp"), 1)


class WindowsServiceWarpSmokeChecks:
    def test_installed_warp_smoke_injects_post_lease_failure_and_proves_exact_route_restore(self):
        smoke_path = ROOT / "desktop/src/smoke/kotlin/ru/ozero/desktop/DesktopWindowsPackageSmoke.kt"
        smoke = smoke_path.read_text(encoding="utf-8")
        self.assertIn("verifyInstalledWarpFailureRollback(reportStage)", smoke)
        self.assertIn("internal fun verifyInstalledWarpFailureRollback(", smoke)
        self.assertIn("snapshot: (Set<String>) -> List<String> = { routeSnapshot(it, reportStage) }", smoke)
        self.assertIn("serviceExists: (String) -> Boolean = { warpTunnelServiceExists(it) }", smoke)
        self.assertIn("startup: ((DesktopWarpProfile, Boolean) -> DesktopWarpConnection.StartupOutcome)? = null", smoke)
        self.assertIn("startupOutcomeProvider = startup", smoke)
        self.assertIn("startupOutcomeDecorator = { _, _, outcome ->", smoke)
        connection = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/engines/warp/DesktopWarpConnection.kt").read_text(encoding="utf-8")
        normalized_connection = re.sub(r"\s+", "", connection)
        selector = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/engines/warp/DesktopWarpStartupSelector.kt").read_text(encoding="utf-8")
        normalized_selector = re.sub(r"\s+", "", selector)
        self.assertIn(
            "startupSelector.start(profile,bypassLan,egressOnly,consentHandover,ipv6Enabled,policyGroupId,handoverIdentity,cancellation,)",
            normalized_connection,
        )
        self.assertIn(
            "valoutcome=startupOutcomeProvider?.invoke(profile,bypassLan)?:platformStarter.start(profile,bypassLan,consentHandover=consentHandover,ipv6Enabled=ipv6Enabled,cancellation=cancellation,)startupOutcomeDecorator?.invoke(profile,bypassLan,outcome)?:outcome",
            normalized_selector,
        )
        self.assertIn("pendingCleanup = outcome.session", smoke)
        self.assertIn("failureInjectedAfterLease = true", smoke)
        self.assertIn("check(routesBefore.isEmpty())", smoke)
        self.assertIn("routesDuringLease != routesBefore", smoke)
        self.assertIn('it.startsWith("${WindowsWarpRollbackSmokePlan.TUNNEL_ROUTE}|")', smoke)
        self.assertIn("snapshot(prefixes) == routesBefore", smoke)
        self.assertIn("connection.stopAndClose()", smoke)
        self.assertIn("check(serviceExists(tunnelName))", smoke)
        self.assertIn("check(!serviceExists(tunnelName))", smoke)
        self.assertNotIn("Files.isDirectory(warpRuntimeRoot()", smoke)
        self.assertNotIn("Files.exists(warpRuntimeRoot()", smoke)
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        self.assertIn("$warpRuntime = Join-Path $env:ProgramData 'Ozero/WarpRuntime'", workflow)
        self.assertIn("Installed WARP smoke left service-owned runtime files behind", workflow)
        plan = (ROOT / "desktop/src/smoke/kotlin/ru/ozero/desktop/WindowsWarpRollbackSmokePlan.kt").read_text(
            encoding="utf-8",
        )
        self.assertIn('const val TUNNEL_ROUTE = "192.0.2.77/32"', plan)
        self.assertIn('const val PEER_ROUTE = "198.51.100.1/32"', plan)
        self.assertIn("AllowedIPs = $TUNNEL_ROUTE", plan)
        self.assertIn("Address = 192.0.2.9/32", plan)
        self.assertIn("DNS = 192.0.2.53", plan)
        self.assertIn("Endpoint = 198.51.100.1:2408", plan)
        self.assertIn('addresses = listOf("192.0.2.9/32")', plan)
        self.assertIn("fwmark = null", plan)
        self.assertIn("tunnelRoutes = listOf(TUNNEL_ROUTE)", plan)
        self.assertIn("bypassRoutes = listOf(PEER_ROUTE)", plan)
        self.assertIn("if (bypassLan || egressOnly || config != expectedConfig) return null", plan)
        self.assertIn("WindowsWarpRollbackSmokePlan.build(", smoke)
        self.assertIn("requireIsolatedRollbackPlan(routePlan)", smoke)
        self.assertIn("WindowsNetworkBrokerClient.shared.startWarpSession(", smoke)
        self.assertIn("DesktopWarpConnection.StartupOutcome.Started(session, session.interfaceName)", smoke)
        for source in (plan, smoke):
            self.assertNotIn("AllowedIPs = 0.0.0.0/0", source)
            self.assertNotIn("AllowedIPs = ::/0", source)
        self.assertNotIn("https://", plan)

    def test_isolated_warp_smoke_plan_is_compiled_only_into_acceptance_builds(self):
        build = (ROOT / "desktop/build.gradle.kts").read_text(encoding="utf-8")
        release = (ROOT / "desktop/src/production/kotlin/ru/ozero/desktop/ReleasePackageChecks.kt").read_text(
            encoding="utf-8",
        )
        acceptance = (ROOT / "desktop/src/smoke/kotlin/ru/ozero/desktop/InstalledPackageChecks.kt").read_text(
            encoding="utf-8",
        )
        backend = (SERVICE_SOURCE / "WindowsWarpTunnelServiceBackend.kt").read_text(encoding="utf-8")
        self.assertIn('if (desktopPackageSmokes) "src/smoke/kotlin" else "src/production/kotlin"', build)
        self.assertIn('kotlin.srcDir(packageChecksSource)', build)
        self.assertIn('if (desktopPackageSmokes) resources.srcDir(layout.buildDirectory.dir("generated/windows-warp-smoke-binding"))', build)
        self.assertIn('.orElse(false)', build[build.index('val desktopPackageSmokes'):build.index('val packageChecksSource')])
        self.assertRegex(release, r'internal fun installedWindowsWarpSmokePlan\([\s\S]*?RoutePlan\? = null')
        self.assertIn("WindowsWarpRollbackSmokePlan.buildBound(config, tunnelName, bypassLan, egressOnly)", acceptance)
        self.assertIn("boundPlan(config, tunnelName, bypassLan, egressOnly, binding)", plan_source := (
            ROOT / "desktop/src/smoke/kotlin/ru/ozero/desktop/WindowsWarpRollbackSmokePlan.kt"
        ).read_text(encoding="utf-8"))
        self.assertIn("if (packageBinding == null) return null", plan_source)
        self.assertIn("if (identity.commitment() != packageBinding) return null", plan_source)
        self.assertNotIn("WindowsWarpRollbackSmokePlan", release)
        self.assertNotIn("System.getenv", release)
        self.assertIn("smokePlan(config, tunnelName, bypassLan, egressOnly)?.let { return it }", backend)
        self.assertIn("DesktopWarpRoutePlanFactory.create(", backend)
        self.assertIn("linux = false", backend)

    def test_installed_warp_rollback_reports_only_fixed_phases(self):
        smoke = (ROOT / "desktop/src/smoke/kotlin/ru/ozero/desktop/DesktopWindowsPackageSmoke.kt").read_text(
            encoding="utf-8",
        )
        sanitizer = (ROOT / "desktop/tests/Get-SafeSmokeStages.ps1").read_text(encoding="utf-8")
        phases = (
            "profile-and-route-plan", "initial-route-snapshot", "start-and-inject-failure",
            "active-lease-route-snapshot", "stop-failed-start-lease", "stopped-state-check",
            "restored-route-snapshot", "tunnel-service-absence", "final-cleanup-failed",
        )
        for phase in phases:
            self.assertIn(f'("{phase}")', smoke)
            self.assertIn(phase, sanitizer)
        self.assertIn('reportStage("package:warp-rollback-phase-${phase.stage}")', smoke)
        self.assertIn('package:warp-rollback-route-query-result-validated', smoke)
        self.assertIn("^warp-rollback-phase-(profile-and-route-plan|initial-route-snapshot|start-and-inject-failure|active-lease-route-snapshot|stop-failed-start-lease|stopped-state-check|restored-route-snapshot|tunnel-service-absence|final-cleanup-failed)$", sanitizer)
        self.assertIn("InstalledWarpRollbackPhase.FINAL_CLEANUP_FAILED", smoke)
        self.assertNotIn("InstalledWarpRollbackPhase.FINAL_CLEANUP,", smoke)
        self.assertIn("runCatching { reportStage(", smoke)
        self.assertIn(
            "^warp-rollback-failure-(NONE|ROUTE_CONFIGURATION|SECURITY|ILLEGAL_ARGUMENT|ILLEGAL_STATE|"
            "IO|UNSUPPORTED|NATIVE_LINKAGE|OTHER)$",
            sanitizer,
        )
        for stage in ("production-start-failed", "service-verification-failed", "failure-injected"):
            self.assertIn(f'"package:warp-rollback-{stage}"', smoke)
            self.assertIn(f"'warp-rollback-{stage}'", sanitizer)

    def test_installed_warp_smoke_uses_distinct_typed_route_and_service_observer_operations(self):
        smoke_path = ROOT / "desktop/src/smoke/kotlin/ru/ozero/desktop/DesktopWindowsPackageSmoke.kt"
        smoke = smoke_path.read_text(encoding="utf-8")
        route_query = smoke[
            smoke.index("internal fun routeSnapshot"):smoke.index("internal fun warpTunnelServiceExists")
        ]
        service_query = smoke[
            smoke.index("internal fun warpTunnelServiceExists"):smoke.index("private fun requestObserverSnapshot(")
        ]

        self.assertIn('requestObserverSnapshot("ROUTES", prefixes.sorted(), reportStage)', route_query)
        self.assertRegex(
            service_query,
            r'if \(observerDirectory == null\) \{\s*requestObserverSnapshot\("SERVICES", names\)\s*\}'
            r'\s*else \{\s*requestObserverSnapshotAt\(observerDirectory, "SERVICES", names\)\s*\}',
        )
        self.assertNotIn('"ROUTES", WindowsAmneziaWarpServiceIdentity', service_query)
        self.assertIn('operationName == "ROUTES"', smoke)
        self.assertIn('operation.takeIf { it == "ROUTES" || it == "SERVICES" }', smoke)
        self.assertIn('if (operationName == "ROUTES")', smoke)
        self.assertIn('fields[0] in values', smoke)

    def test_installed_warp_smoke_uses_bounded_validated_elevated_observer(self):
        smoke = (ROOT / "desktop/src/smoke/kotlin/ru/ozero/desktop/DesktopWindowsPackageSmoke.kt").read_text(
            encoding="utf-8",
        )
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        observer_script = (ROOT / "desktop/tests/Invoke-WindowsRouteObserver.ps1").read_text(encoding="utf-8")
        self.assertIn('requestObserverSnapshot("ROUTES", prefixes.sorted(), reportStage)', smoke)
        self.assertRegex(
            smoke,
            r'if \(observerDirectory == null\) \{\s*requestObserverSnapshot\("SERVICES", names\)\s*\}'
            r'\s*else \{\s*requestObserverSnapshotAt\(observerDirectory, "SERVICES", names\)\s*\}',
        )
        self.assertIn('TimeUnit.SECONDS.toNanos(20)', smoke)
        self.assertIn('Files.move(requestTemp, request, ATOMIC_MOVE)', smoke)
        self.assertIn('fields.size == ROUTE_FIELD_COUNT', smoke)
        self.assertIn('fields[0] in values', smoke)
        self.assertIn('OZERO_WINDOWS_ROUTE_OBSERVER_DIRECTORY', smoke)
        self.assertIn("Start-Job -ArgumentList $routeObserverScript, $routeObserverDirectory", workflow)
        self.assertIn("Join-Path $env:ProgramData ('Ozero-RouteObserver-'", workflow)
        self.assertIn("$acl.SetOwner($administratorsSid)", workflow)
        self.assertIn("::CreateFiles", workflow)
        self.assertNotIn("FileSystemRights]::None", workflow)
        self.assertIn("$PSBoundParameters.ContainsKey('RunnerFileRights')", workflow)
        self.assertIn("-RunnerFileRights ([Security.AccessControl.FileSystemRights]::Modify)", workflow)
        self.assertNotIn(".Clone()", workflow)
        self.assertIn("SetAccessRuleProtection($true, $false)", workflow)
        self.assertIn("Get-NetRoute -PolicyStore ActiveStore -ErrorAction Stop", observer_script)
        self.assertIn("$_.DestinationPrefix, $_.InterfaceIndex, $_.NextHop, $_.RouteMetric, $_.Protocol, $_.State", observer_script)
        self.assertIn("System32/sc.exe') query $name", observer_script)
        self.assertIn("$serviceQueryCode -ne 1060", observer_script)
        self.assertIn("Stop-Job -Job $routeObserverJob", workflow)
        self.assertIn("Remove-Job -Job $routeObserverJob -Force", workflow)

    def test_installed_service_observer_accepts_runtime_service_names_only(self):
        windows_source = SERVICE_SOURCE.parent
        provider = (windows_source / "WindowsAmneziaWarpSessionProvider.kt").read_text(encoding="utf-8")
        smoke = (ROOT / "desktop/src/smoke/kotlin/ru/ozero/desktop/DesktopWindowsPackageSmoke.kt").read_text(encoding="utf-8")
        observer = (ROOT / "desktop/tests/Invoke-WindowsRouteObserver.ps1").read_text(encoding="utf-8")
        alias = "ozero0123abcde"
        prefixes = re.findall(r'"([A-Za-z]+)\\\$\$tunnelName"', provider)
        self.assertEqual(len(prefixes), 2)
        self.assertIn("WindowsAmneziaWarpServiceIdentity.supports(value)", smoke)
        validator = provider.split("fun supports(name: String): Boolean", 1)[1].split("\n    }", 1)[0]
        accepted = re.search(r"in setOf\(([^)]+)\)", validator).group(1)
        client_prefixes = re.findall(r'"([A-Za-z]+)"', accepted)
        self.assertCountEqual(prefixes, client_prefixes)
        suffix = re.search(r'matches\(Regex\("(ozero[^"]+)"', validator).group(1)
        client = re.compile(r"(?:" + "|".join(client_prefixes) + r")\$" + suffix)
        server = re.compile(re.search(r"-notmatch '(\^\([A-Za-z|]+\)\\\$ozero[^']+)'", observer).group(1), re.I)
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        cleanup = re.compile(re.search(r"\.Name -match '(\^\([A-Za-z|]+\)\\\$ozero[^']+)'", workflow).group(1), re.I)
        for pattern in (client, server, cleanup):
            for prefix in prefixes:
                self.assertIsNotNone(pattern.fullmatch(f"{prefix}${alias}"))
            for name in (f"AmneziaWG${alias}", f"OtherService${alias}", f"{prefixes[0]}${alias}0"):
                self.assertIsNone(pattern.fullmatch(name))

    def test_installed_route_observer_scopes_and_validates_route_rows(self):
        smoke = (ROOT / "desktop/src/smoke/kotlin/ru/ozero/desktop/DesktopWindowsPackageSmoke.kt").read_text(
            encoding="utf-8",
        )
        route_snapshot = smoke[smoke.index("internal fun routeSnapshot"):smoke.index("internal fun warpTunnelServiceExists")]
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        observer_script = (ROOT / "desktop/tests/Invoke-WindowsRouteObserver.ps1").read_text(encoding="utf-8")
        self.assertIn("$lines[1] -notin @('ROUTES', 'SERVICES')", observer_script)
        self.assertIn("Invoke-WindowsRouteObserver.ps1", workflow)
        self.assertIn("Get-NetRoute -PolicyStore ActiveStore -ErrorAction Stop", observer_script)
        self.assertIn("$values -contains $_.DestinationPrefix", observer_script)
        self.assertIn("$_.DestinationPrefix, $_.InterfaceIndex, $_.NextHop, $_.RouteMetric, $_.Protocol, $_.State", observer_script)
        self.assertIn("$fields.Count -ne 6", observer_script)
        self.assertIn("[IO.FileAttributes]::ReparsePoint", observer_script)
        self.assertIn("$responseAcl.SetOwner([Security.Principal.SecurityIdentifier]::new('S-1-5-32-544'))", observer_script)
        self.assertIn("fields[0] in values", smoke)
        self.assertIn("fields[1].toIntOrNull()?.let { it > 0 } == true", smoke)
        self.assertIn("fields[3].toIntOrNull()?.let { it >= 0 } == true", smoke)
        self.assertIn("check(routesBefore.isEmpty())", smoke)
        self.assertIn("route-query-result-validated", smoke)

    def test_installed_route_observer_processes_mocked_routes_as_six_field_rows(self):
        powershell = shutil.which("pwsh")
        if powershell is None:
            self.skipTest("PowerShell is unavailable")
        observer = ROOT / "desktop/tests/Invoke-WindowsRouteObserver.ps1"
        with tempfile.TemporaryDirectory() as temp_directory:
            root = pathlib.Path(temp_directory)
            (root / "requests").mkdir()
            (root / "responses").mkdir()

            def invoke_observer(mock_route, error=False):
                nonce = "f53f132f-6725-48a5-b591-1c08e7dbb10f"
                request = root / "requests" / f"{nonce}.request"
                response = root / "responses" / f"{nonce}.response"
                response.unlink(missing_ok=True)
                request.write_text(
                    f"{nonce}\nROUTES\n192.0.2.77/32\n192.0.2.78/32\n",
                    encoding="ascii",
                )
                literal = "throw 'Synthetic route query failure'" if error else f"@({mock_route})"
                command = (
                    f"function Get-NetRoute {{ param($PolicyStore, $ErrorAction); {literal} }}; "
                    f"& '{observer}' -Directory '{root}' -Once"
                )
                environment = os.environ.copy()
                environment.update({
                    "XDG_CACHE_HOME": str(root / "cache"),
                    "XDG_CONFIG_HOME": str(root / "config"),
                    "XDG_DATA_HOME": str(root / "data"),
                })
                result = subprocess.run(
                    [powershell, "-NoLogo", "-NoProfile", "-Command", command],
                    env=environment,
                    capture_output=True,
                    text=True,
                    check=False,
                    timeout=15,
                )
                self.assertEqual(0, result.returncode, result.stderr)
                return response.read_text(encoding="ascii").splitlines()

            route = "[pscustomobject]@{ DestinationPrefix='192.0.2.77/32'; InterfaceIndex=42; NextHop='198.51.100.1'; RouteMetric=17; Protocol='NetMgmt'; State='Alive' }"
            self.assertEqual(
                ["OK|f53f132f-6725-48a5-b591-1c08e7dbb10f", "192.0.2.77/32|42|198.51.100.1|17|NetMgmt|Alive"],
                invoke_observer(route),
            )
            self.assertEqual(["ERROR|f53f132f-6725-48a5-b591-1c08e7dbb10f"], invoke_observer(route, error=True))
