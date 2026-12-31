import pathlib
import re
import shutil
import subprocess


ROOT = pathlib.Path(__file__).resolve().parents[2]
SERVICE_SOURCE = ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/vpn/windows/service"
INSTALLER = ROOT / "desktop/windows/install-network-service.ps1"
UPDATER = ROOT / "desktop/windows/update-network-service.ps1"
UNINSTALLER = ROOT / "desktop/windows/uninstall-network-service.ps1"
PACKAGE_MODULE = ROOT / "desktop/windows/NetworkServicePackage.psm1"
PACKAGE_STAGER = ROOT / "desktop/windows/Stage-ServicePackage.ps1"


class WindowsServicePackageChecks:
    def test_bootstrapper_registry_and_owned_cleanup_policy(self):
        powershell = shutil.which("pwsh")
        if powershell is None:
            self.skipTest("PowerShell is unavailable")
        script = ROOT / "desktop/tests/powershell-coverage/bootstrap-cases.ps1"
        result = subprocess.run(
            [powershell, "-NoProfile", "-File", str(script)],
            cwd=ROOT, capture_output=True, text=True, timeout=90,
        )
        self.assertEqual(0, result.returncode, result.stderr or result.stdout)
        self.assertIn("Bootstrapper policy tests passed", result.stdout)

    def test_native_bootstrapper_pins_release_and_checks_real_service_in_smoke(self):
        native = (ROOT / "desktop/windows/OzeroBootstrapper.cpp").read_text(encoding="utf-8")
        builder = (ROOT / "desktop/windows/Build-ServiceBootstrapper.ps1").read_text(encoding="utf-8")
        runner = (ROOT / "desktop/windows/Invoke-ServiceBootstrap.ps1").read_text(encoding="utf-8")
        smoke = (ROOT / "desktop/windows/Test-ServiceBootstrapper.ps1").read_text(encoding="utf-8")
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        self.assertIn("SetDefaultDllDirectories(LOAD_LIBRARY_SEARCH_SYSTEM32)", native)
        self.assertIn("WinVerifyTrust", native)
        self.assertIn("CERT_SHA1_HASH_PROP_ID", native)
        self.assertIn("OZERO_SCRIPT_HASH", native)
        self.assertIn("CREATE_UNICODE_ENVIRONMENT", native)
        environment = native[native.index("std::wstring environment;"):native.index("if (!CreateProcessW(")]
        self.assertIn('environmentItem(environment, L"PATH", system);', environment)
        self.assertIn('environmentItem(environment, L"PATHEXT", L".EXE");', environment)
        self.assertEqual(environment.count('L"PATHEXT"'), 1)
        self.assertNotIn("GetEnvironmentVariable", environment)
        self.assertIn("OZERO_MANIFEST_HASH", native)
        self.assertIn("MOVEFILE_DELAY_UNTIL_REBOOT", native)
        self.assertIn("ERROR_SUCCESS_REBOOT_REQUIRED", native)
        self.assertIn("OzeroPendingRemoval", runner)
        self.assertIn("Directory]::Move($setupRoot, $backupRoot)", runner)
        self.assertIn("-KeepBackup", runner)
        self.assertIn("OzeroServiceApp", runner)
        self.assertIn("OZERO_UNINSTALL_HASH", native)
        self.assertIn("OZERO_MODULE_HASH", native)
        self.assertIn("readBootstrapStage", native)
        self.assertIn("Win32 error ", native)
        self.assertIn("Child PowerShell exited with code ", native)
        self.assertIn("Global\\\\OzeroServiceSetup-operation-v1", native)
        self.assertIn("/DEPENDENTLOADFLAG:0x800", builder)
        self.assertIn("Set-AuthenticodeSignature", builder)
        self.assertIn("[switch]$Install", builder)
        self.assertIn("-Verb RunAs -Wait -PassThru", builder)
        self.assertLess(builder.index("The generated service setup did not pass publisher signature verification"), builder.index("if ($Install)"))
        self.assertIn("ozero-windows-service-package-unsigned", workflow)
        stager = PACKAGE_STAGER.read_text(encoding="utf-8")
        self.assertIn("README-ServicePackage.md", stager)
        self.assertIn("Test-OzeroPackage", runner)
        self.assertIn("Assert-Publisher $To", runner)
        self.assertLess(runner.index("Installer component does not match the signed release"), runner.index("Import-Module"))
        self.assertIn("Modified bootstrap script was not rejected", smoke)
        self.assertIn("Modified package manifest was not rejected", smoke)
        self.assertIn("A different validly signed sidecar was not rejected", smoke)
        self.assertIn("A later MSI installation changed or collided", smoke)
        self.assertIn("Remove-Item -LiteralPath $root, $updateRoot, $failureRoot", smoke)
        self.assertIn("$remove.ExitCode -ne 3010", smoke)
        self.assertIn("Start-Process -FilePath $bootstrapper -ArgumentList '--install'", smoke)
        self.assertIn("Start-Process -FilePath $installedExe -ArgumentList '--uninstall'", smoke)
        self.assertIn("Bootstrapper did not start the network service", smoke)
        self.assertIn("-RedirectStandardError $stderrPath", smoke)
        self.assertIn("bootstrap-stage.txt", runner)
        self.assertIn("Set-BootstrapStage 'service-install-started'", runner)
        self.assertIn("desktop/windows/Test-ServiceBootstrapper.ps1", workflow)
        self.assertIn("Exercise installed Windows network service lifecycle after EXE", workflow)

    def test_installer_rejects_untrusted_runtime_and_journal_tree_acls(self):
        module = PACKAGE_MODULE.read_text(encoding="utf-8")
        installer = INSTALLER.read_text(encoding="utf-8")
        updater = UPDATER.read_text(encoding="utf-8")
        uninstaller = UNINSTALLER.read_text(encoding="utf-8")
        safe_item = module[module.index("function Assert-OzeroSafeItem"):module.index("function Assert-OzeroSafeTree")]
        safe_tree = module[module.index("function Assert-OzeroSafeTree"):module.index("function Set-OzeroInstallAcl")]
        self.assertIn("ReparsePoint", safe_item)
        self.assertIn("GetOwner([Security.Principal.SecurityIdentifier])", safe_item)
        self.assertIn("Untrusted write access", safe_item)
        self.assertIn("0x500D0156", safe_item)
        self.assertLess(safe_tree.index("Assert-OzeroSafeItem"), safe_tree.index("Get-ChildItem"))
        self.assertLess(installer.index("Assert-OzeroSafeTree -Root $dataRoot"), installer.index("$runtimeMarker ="))
        self.assertLess(installer.index("Assert-OzeroSafeTree -Root $installDir"), installer.index("Test-OzeroPackage `"))
        self.assertLess(updater.index("Assert-OzeroSafeTree -Root $dataRoot"), updater.index("$msiMarker ="))
        self.assertLess(uninstaller.index("Assert-OzeroSafeTree -Root $dataRoot"), uninstaller.index("Get-Content"))
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        self.assertIn("desktop/windows/Test-ServiceAclSafety.ps1", workflow)

    def test_installer_and_updater_enable_scm_restart_for_process_failures(self):
        installer = INSTALLER.read_text(encoding="utf-8")
        updater = UPDATER.read_text(encoding="utf-8")
        starts = ((installer, "sc.exe start OzeroNetworkBroker"), (updater, "Start-Service -Name 'OzeroNetworkBroker'"))
        for script, start_marker in starts:
            self.assertIn(
                "sc.exe failure OzeroNetworkBroker reset= 86400 "
                "actions= restart/5000/restart/5000/restart/30000",
                script,
            )
            self.assertIn("Could not configure automatic network-state recovery", script)
            self.assertLess(script.index("sc.exe failure OzeroNetworkBroker"), script.index(start_marker))

    def test_installer_reports_timed_out_transition_and_actual_service_binary(self):
        module = PACKAGE_MODULE.read_text(encoding="utf-8")
        installer = INSTALLER.read_text(encoding="utf-8")
        updater = UPDATER.read_text(encoding="utf-8")
        uninstaller = UNINSTALLER.read_text(encoding="utf-8")
        self.assertNotRegex(module, r"\b[0-9]+_[0-9]+\b")
        self.assertIn("Win32_Service", module)
        self.assertIn("Win32_Process", module)
        self.assertIn("ProcessId = $service.ProcessId", module)
        self.assertIn("ImagePath = $service.PathName", module)
        self.assertIn("ProcessImagePath = if ($process) { $process.ExecutablePath }", module)
        self.assertIn("Service transition $initialStatus -> $ExpectedStatus timed out", module)
        self.assertIn("OzeroNetworkBroker is configured with", module)
        self.assertIn("function Stop-OzeroService", module)
        self.assertIn("jcmd.exe", module)
        self.assertIn("WaitForExit(10000)", module)
        self.assertIn("service-diagnostics.log", module)
        self.assertIn("startup-stage.txt", module)
        host = (SERVICE_SOURCE / "WindowsNetworkStartupRecovery.kt").read_text(encoding="utf-8")
        journal = (SERVICE_SOURCE / "WindowsNetworkServiceJournal.kt").read_text(encoding="utf-8")
        self.assertIn('"HEV_RECOVERY_BEGIN"', host)
        self.assertIn('"WARP_RECOVERY_BEGIN"', host)
        self.assertIn('"NETWORK_RECOVERY_BEGIN"', host)
        self.assertIn("requireProtectedPath(startupStageFile)", journal)
        self.assertIn("Wait-OzeroServiceTransition", installer)
        self.assertIn("-ExpectedImagePath $serviceExe", installer)
        self.assertIn("-TimeoutSeconds 60", installer)
        self.assertIn("Stop-OzeroService -Name 'OzeroNetworkBroker'", installer)
        self.assertIn("Wait-OzeroServiceTransition", updater)
        self.assertIn("Get-OzeroMsiProductCode", updater)
        self.assertLess(updater.index("MSI registration exists"), updater.index("Move-Item -LiteralPath $target"))
        self.assertIn("installed-msi-owner.txt", installer)
        self.assertIn("-ExpectedImagePath (Join-Path $target 'Ozero.exe')", updater)
        self.assertIn("Stop-OzeroService -Name 'OzeroNetworkBroker'", uninstaller)
        self.assertIn("Stop-OzeroService -Name 'OzeroNetworkBroker'", installer)

    def test_installed_service_grants_only_read_queries_for_client_identity_check(self):
        installer = INSTALLER.read_text(encoding="utf-8")
        updater = UPDATER.read_text(encoding="utf-8")
        limited_token = (ROOT / "desktop/tests/Invoke-LimitedTokenProcess.ps1").read_text(encoding="utf-8")
        self.assertIn("(A;;0x5;;;AU)", installer)
        self.assertIn("(A;;0x5;;;AU)", updater)
        api = (SERVICE_SOURCE / "WindowsBrokerNativeApi.kt").read_text(encoding="utf-8")
        self.assertIn("SERVICE_QUERY_STATUS", api)
        self.assertIn("SERVICE_QUERY_CONFIG", api)
        self.assertIn("arrayOf(manager, WString(SERVICE_NAME), SERVICE_QUERY_CONFIG or SERVICE_QUERY_STATUS)", api)
        self.assertIn('new SecurityIdentifier("S-1-5-11")', limited_token)
        self.assertNotIn("(A;;0xF;;;AU)", installer + updater)

    def test_first_install_rolls_back_only_service_and_package_it_created(self):
        installer = INSTALLER.read_text(encoding="utf-8")
        existing_service_check = installer.index("$existing = Get-Service -Name 'OzeroNetworkBroker'")
        package_creation = installer.index("New-Item -ItemType Directory -Path $installDir")
        self.assertLess(existing_service_check, package_creation)
        self.assertIn("The Ozero network service already exists. Preserve it and use the signed updater.", installer)
        self.assertIn("-ManifestPath (Join-Path $packageRoot 'package.sha256')", installer)
        self.assertIn("installed-runtime-owner.txt", installer)
        self.assertIn("$installDirectoryCreated = $true", installer)
        self.assertLess(installer.index("Installation root cannot be a reparse point."), installer.index("Copy-Item -Destination $installDir"))
        self.assertIn("A service-owned runtime marker already exists.", installer)
        self.assertIn("Remove-Item -LiteralPath $runtimeMarker -Force", installer)
        self.assertGreater(installer.rindex("Test-OzeroPackage"), installer.index("Set-OzeroInstallAcl"))
        self.assertIn("$serviceCreated = $false", installer)
        self.assertLess(installer.index("$serviceCreated = $true"), installer.index("sc.exe sdset OzeroNetworkBroker"))
        self.assertIn("New-Service -Name 'OzeroNetworkBroker' -BinaryPathName $serviceImagePath", installer)
        self.assertLess(installer.index("$registeredService = Get-CimInstance"), installer.index("sc.exe start OzeroNetworkBroker"))
        self.assertIn("$registeredService.StartName -notin @('LocalSystem', 'NT AUTHORITY\\SYSTEM')", installer)
        rollback = installer[installer.index("} catch {"):]
        self.assertLess(rollback.index("if ($serviceCreated)"), rollback.index("sc.exe delete OzeroNetworkBroker"))
        self.assertIn("catch {\n            throw \"Installation failed and the newly created service could not be stopped", rollback)
        self.assertLess(rollback.index("sc.exe delete OzeroNetworkBroker"), rollback.index("$serviceDeleteDeadline"))
        self.assertLess(rollback.index("$serviceDeleteDeadline"), rollback.index("Remove-Item -LiteralPath $installDir"))
        self.assertIn("$queryExitCode -eq 1060", rollback)
        self.assertIn("$queryExitCode -ne 1072", rollback)
        self.assertIn("AddSeconds(15)", rollback)
        self.assertIn("package files were preserved", rollback)
        self.assertNotIn("Remove-Item -LiteralPath $dataDir", rollback)

    def test_warp_windows_manifest_stager_and_consumer_fields_match(self):
        stager = (ROOT / "desktop/scripts/native/warp/stage-windows.ps1").read_text(encoding="utf-8")
        parser = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/vpn/windows/WindowsAmneziaWarpManifest.kt").read_text(encoding="utf-8")
        generated_fields = re.findall(
            r"^\s+([a-z0-9_]+)\s*=",
            stager.split("    @{", maxsplit=1)[1].split("} | ConvertTo-Json", maxsplit=1)[0],
            re.MULTILINE,
        )
        parser_fields = re.findall(
            r'"([a-z0-9_]+)"',
            parser.split("private val manifestFields = setOf(", maxsplit=1)[1].split(")", maxsplit=1)[0],
        )

        self.assertEqual(generated_fields, parser_fields)
        self.assertIn("JSONObject(text)", parser)

    def test_hev_runtime_acl_reset_and_restriction_are_separate_and_strict(self):
        backend = (SERVICE_SOURCE / "WindowsHevTunnelServiceBackend.kt").read_text(encoding="utf-8")
        acl_start = backend.index("private fun restrictDirectoryAcl")
        acl_end = backend.index("private fun requireSecureDirectory")
        acl = backend[acl_start:acl_end]
        self.assertIn('"Could not reset HEV service runtime ACL", listOf("/reset")', acl)
        self.assertIn('"/inheritance:r"', acl)
        self.assertIn('"/grant:r"', acl)
        self.assertIn('"*S-1-5-18:(OI)(CI)F"', acl)
        self.assertIn('"*S-1-5-32-544:(OI)(CI)F"', acl)
        self.assertIn('"HEV service runtime ACL verification failed", listOf("/verify")', acl)
        reset_call = acl.index('"/reset"')
        inheritance_call = acl.index('"/inheritance:r"')
        self.assertNotIn('"/reset"', acl[inheritance_call:])
        self.assertLess(reset_call, inheritance_call)

    def test_windows_package_workflow_checks_gradle_and_stages_compose_app_image(self):
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        build = (ROOT / "desktop/build.gradle.kts").read_text(encoding="utf-8")
        self.assertIn("$env:MSYS_NO_PATHCONV = '1'", workflow)
        self.assertIn("cmd.exe /d /c gradlew.bat -p desktop packageDistributionForCurrentOS", workflow)
        self.assertIn("gradlew.bat', '-p', 'desktop', 'test'", workflow)
        self.assertIn("if ($gradleExit -ne 0)", workflow)
        self.assertIn("^BUILD SUCCESSFUL in ", workflow)
        self.assertIn("$distribution = 'desktop/build/compose/binaries/main/app/Ozero'", workflow)
        self.assertIn("Get-ChildItem -LiteralPath $distribution -Force -Recurse", workflow)
        self.assertIn('if (name == "packageDistributionForCurrentOS") {\n        finalizedBy("createDistributable")', build)
        self.assertIn("-DistributionRoot 'desktop/build/compose/binaries/main/app/Ozero'", workflow)
        self.assertNotIn("-DistributionRoot 'desktop/build/compose/binaries/main/exe'", workflow)
        self.assertIn("Start-Process -FilePath $installerCopy", workflow)
        self.assertIn("@('/quiet', '/norestart')", workflow)
        self.assertIn("Get-OzeroMsiProducts", workflow)
        self.assertIn("$_.DisplayName -eq 'Ozero'", workflow)
        self.assertIn("@('/x', $productCode, '/qn', '/norestart')", workflow)
        self.assertNotIn("@('/uninstall')", workflow)

    def test_windows_package_scans_exact_staged_inputs_before_both_uploads(self):
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        job = workflow.split("\n  windows-package:\n", 1)[1].split("\n  windows-exe:\n", 1)[0]
        steps = job.split("\n      - name: ")
        names = [step.splitlines()[0] for step in steps]
        stage = names.index("Stage third-party source directions with Windows executable")
        scan = names.index("Inspect final Windows upload inputs for credentials")
        self.assertLess(stage, scan)
        self.assertEqual(names[scan + 1:], [
            "Upload Windows executable", "Upload installable Windows service package tree",
        ])
        exe = "desktop/build/compose/binaries/main/exe/*.exe"
        notice = "desktop/build/compose/binaries/main/app/Ozero/THIRD-PARTY-SOURCE.txt"
        service = "desktop/build/windows-service-package"
        copy = f"run: Copy-Item -LiteralPath 'desktop/src/main/resources/THIRD-PARTY-SOURCE.txt' -Destination '{notice}'"
        inspect = f'run: python scripts/security/check_artifacts.py "{exe}" {notice} {service}'
        self.assertEqual([line.strip() for line in workflow.splitlines() if notice in line], [copy, inspect, notice])
        self.assertIn(copy, steps[stage])
        self.assertEqual(steps[scan].splitlines()[1:], [f"        {inspect}"])
        for upload, artifact, paths in (
            (steps[scan + 1], "ozero-windows-exe", f"|\n            {exe}\n            {notice}"),
            (steps[scan + 2], "ozero-windows-service-package-unsigned", f"{service}/**"),
        ):
            self.assertIn("\n        uses: actions/upload-artifact@", upload)
            self.assertNotIn("\n        if:", upload)
            self.assertNotIn("continue-on-error:", upload)
            self.assertIn(f"\n          name: {artifact}\n          path: {paths}\n          if-no-files-found: error", upload)

    def test_admin_scripts_pin_signed_binary_and_block_uninstall_with_recovery_state(self):
        for path in (INSTALLER, UPDATER):
            contents = path.read_text(encoding="utf-8")
            self.assertIn("ExpectedThumbprint", contents)
            self.assertIn("ExpectedPackageManifestSha256", contents)
            self.assertIn("Test-OzeroPackage", contents)
            self.assertIn("OzeroNetworkBroker", contents)
            self.assertLess(contents.index("Assert-PinnedSignature"), contents.index("Import-Module"))
        if path == INSTALLER:
            self.assertIn("sc.exe sdset", contents)
            self.assertIn("BA", contents)
        verifier = PACKAGE_MODULE.read_text(encoding="utf-8")
        self.assertIn("Get-AuthenticodeSignature", verifier)
        self.assertIn("Get-FileHash", verifier)
        self.assertIn("Set-OzeroInstallAcl", verifier)
        stage = PACKAGE_STAGER.read_text(encoding="utf-8")
        self.assertIn("app runtime tree", stage)
        self.assertIn("New-PackageManifest.ps1", stage)
        uninstall = UNINSTALLER.read_text(encoding="utf-8")
        self.assertIn("Get-AuthenticodeSignature", uninstall)
        self.assertIn("network-lease.bin", uninstall)
        self.assertIn("installed-runtime-owner.txt", uninstall)
        self.assertIn("if ($serviceOwnsRuntime -and (Test-Path -LiteralPath $installDir))", uninstall)
        self.assertIn("dns-recovery.bin", uninstall)
        self.assertIn("warp-lease.bin", uninstall)
        self.assertIn("HevRuntime", uninstall)
        self.assertIn("Refusing to remove service with unrecovered network state", uninstall)

    def test_uninstaller_verifies_its_sibling_module_before_import_and_service_access(self):
        uninstall = UNINSTALLER.read_text(encoding="utf-8")
        sibling = "(Join-Path $PSScriptRoot 'NetworkServicePackage.psm1')"
        checks = [
            "Get-AuthenticodeSignature -LiteralPath $Path",
            "$signature.Status -ne 'Valid'",
            "$signature.SignerCertificate.Thumbprint -ne $ExpectedThumbprint.ToUpperInvariant()",
            "Assert-PinnedSignature $PSCommandPath",
            f"Assert-PinnedSignature {sibling}",
            f"Import-Module {sibling} -Force",
            "Get-Service -Name 'OzeroNetworkBroker'",
            "Stop-OzeroService -Name 'OzeroNetworkBroker'",
            "Refusing to remove service with unrecovered network state",
            "sc.exe delete OzeroNetworkBroker",
            "Remove-Item -LiteralPath $installDir",
        ]
        positions = [uninstall.index(check) for check in checks]
        self.assertEqual(positions, sorted(positions))
        self.assertEqual(uninstall.count("Import-Module"), 1)
        stage = PACKAGE_STAGER.read_text(encoding="utf-8")
        for file in (UNINSTALLER, PACKAGE_MODULE):
            self.assertIn(f"Copy-Item -LiteralPath (Join-Path $PSScriptRoot '{file.name}') -Destination $OutputRoot", stage)

    def test_installed_runtime_root_is_traversable_by_the_limited_ui_user(self):
        verifier = PACKAGE_MODULE.read_text(encoding="utf-8")
        acl_setup = verifier.split("function Set-OzeroInstallAcl", maxsplit=1)[1].split(
            "function Set-OzeroServiceDataAcl", maxsplit=1
        )[0]
        tree_grant = "& icacls.exe $InstallDirectory /grant:r `"
        self.assertIn(tree_grant, acl_setup)
        inheritable_rights = "'*S-1-5-18:(OI)(CI)(F)' '*S-1-5-32-544:(OI)(CI)(F)' '*S-1-5-4:(OI)(CI)(RX)' /T /C"
        self.assertIn(inheritable_rights, acl_setup)
        inheritance_reset = "& icacls.exe $InstallDirectory /inheritance:r | Out-Null"
        self.assertIn(inheritance_reset, acl_setup)
        self.assertLess(acl_setup.index(tree_grant), acl_setup.index(inheritance_reset))
        self.assertLess(
            acl_setup.index(inheritance_reset),
            acl_setup.index("/setowner '*S-1-5-18'"),
        )
