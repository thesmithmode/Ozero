import pathlib
import unittest


ROOT = pathlib.Path(__file__).resolve().parents[2]
SERVICE_SOURCE = ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/vpn/windows/service"
INSTALLER = ROOT / "desktop/windows/install-network-service.ps1"
UPDATER = ROOT / "desktop/windows/update-network-service.ps1"
UNINSTALLER = ROOT / "desktop/windows/uninstall-network-service.ps1"
PACKAGE_MODULE = ROOT / "desktop/windows/NetworkServicePackage.psm1"
PACKAGE_STAGER = ROOT / "desktop/windows/Stage-ServicePackage.ps1"


class WindowsNetworkServiceContractTest(unittest.TestCase):
    def test_pipe_protocol_is_typed_bounded_and_has_no_command_fields(self):
        source = (SERVICE_SOURCE / "WindowsNetworkBrokerProtocol.kt").read_text(encoding="utf-8")
        self.assertIn("MAX_FRAME_BYTES = 64 * 1024", source)
        self.assertIn("data class Start", source)
        self.assertIn("data class StartWarp", source)
        self.assertIn("data class Stop", source)
        self.assertIn("data class PermitWarpFlow", source)
        self.assertIn("data class ReleaseWarpFlow", source)
        self.assertIn("readPlan(input)", source)
        self.assertNotIn("powershell", source.lower())
        self.assertNotIn("commandLine", source)
        self.assertNotIn("executablePath", source)
        self.assertIn("configIni", source)
        self.assertIn("tunnelInterfaceName", source)

    def test_service_authenticates_interactive_local_installed_client(self):
        source = (SERVICE_SOURCE / "WindowsNetworkServiceHost.kt").read_text(encoding="utf-8")
        self.assertIn("PIPE_REJECT_REMOTE_CLIENTS", source)
        self.assertIn("ImpersonateNamedPipeClient", source)
        self.assertIn("CheckTokenMembership", source)
        self.assertIn("ProcessIdToSessionId", source)
        self.assertIn("verifyInstalledUiProcess", source)
        self.assertIn("WTSGetActiveConsoleSessionId", source)
        self.assertIn("allowedCaller.userSid", source)
        self.assertNotIn("A;;GA;;;IU", source)

    def test_installed_healthcheck_is_authenticated_and_has_no_network_mutation(self):
        host = (SERVICE_SOURCE / "WindowsNetworkServiceHost.kt").read_text(encoding="utf-8")
        client = (SERVICE_SOURCE / "WindowsNetworkBrokerClient.kt").read_text(encoding="utf-8")
        main = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/Main.kt").read_text(encoding="utf-8")
        self.assertIn("Request.Health -> null", host)
        self.assertIn("fun healthCheck()", client)
        self.assertIn("--windows-network-service-healthcheck", main)

    def test_journal_precedes_mutation_and_has_dns_restore_path(self):
        source = (SERVICE_SOURCE / "WindowsNetworkLeaseService.kt").read_text(encoding="utf-8")
        journal = (SERVICE_SOURCE / "WindowsNetworkServiceJournal.kt").read_text(encoding="utf-8")
        self.assertLess(source.index("journal.persistPending"), source.index("configurator.activate"))
        self.assertIn("override fun recover(backend: WindowsDnsBackend)", journal)
        self.assertIn("ATOMIC_MOVE", journal)
        self.assertIn("clearAfterRestore", journal)
        self.assertIn("GetFileAttributesW", journal)
        self.assertIn("AclFileAttributeView", journal)
        self.assertIn("recordFailure", journal)

    def test_warp_runtime_is_service_owned_and_recoverable_without_profile_secret(self):
        lease = (SERVICE_SOURCE / "WindowsNetworkLeaseService.kt").read_text(encoding="utf-8")
        journal = (SERVICE_SOURCE / "WindowsNetworkServiceJournal.kt").read_text(encoding="utf-8")
        backend = (SERVICE_SOURCE / "WindowsWarpTunnelServiceBackend.kt").read_text(encoding="utf-8")
        connection = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/engines/warp/DesktopWarpConnection.kt").read_text(encoding="utf-8")
        provider = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/vpn/windows/WindowsAmneziaWarpSessionProvider.kt").read_text(encoding="utf-8")
        self.assertLess(lease.index("tunnelJournal.persistWarpPending"), lease.index("backend.install(configIni, tunnelName)"))
        self.assertIn("backend.recover(record.tunnelName)", journal)
        self.assertIn("tunnelName: String", backend)
        self.assertIn("startWarpSession", connection)
        self.assertNotIn("WindowsAmneziaWarpSessionProvider", connection)
        self.assertIn('resolve("WarpRuntime")', provider)
        self.assertIn('"/installtunnelservice"', provider)
        self.assertIn('"/uninstalltunnelservice"', provider)
        self.assertIn("fun recoverServiceTunnel", provider)
        self.assertNotIn("fun start(configIni", provider)
        self.assertNotIn("requireAdministrator", provider)
        self.assertIn("secureServiceDirectory(appRoot, create)", provider)
        self.assertIn("secureServiceDirectory(root, create)", provider)
        self.assertIn("FILE_ATTRIBUTE_REPARSE_POINT", provider)
        self.assertIn('"/reset"', provider)
        self.assertLess(lease.index("recoverWarpTunnel()"), lease.index("recoverNetworkState()"))

    def test_installed_warp_smoke_requires_unelevated_ui_and_starts_via_broker(self):
        smoke = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/DesktopWindowsPackageSmoke.kt").read_text(encoding="utf-8")
        connection = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/engines/warp/DesktopWarpConnection.kt").read_text(encoding="utf-8")
        self.assertIn("WindowsElevationStatus.UNELEVATED", smoke)
        self.assertIn("WindowsNetworkBrokerClient.shared.startWarpSession", connection)
        self.assertIn("OZERO_WINDOWS_PACKAGE_SMOKE_OK", smoke)
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        self.assertIn("Installed WARP smoke left an AmneziaWG tunnel service registered", workflow)
        self.assertIn("Installed WARP smoke left service-owned runtime files behind", workflow)

    def test_windows_package_workflow_checks_gradle_and_stages_compose_app_image(self):
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        self.assertIn("$env:MSYS_NO_PATHCONV = '1'", workflow)
        self.assertIn("cmd.exe /d /c gradlew.bat -p desktop test packageDistributionForCurrentOS", workflow)
        self.assertIn("if ($gradleExit -ne 0)", workflow)
        self.assertIn("^BUILD SUCCESSFUL in ", workflow)
        self.assertIn("$distribution = 'desktop/build/compose/binaries/main/app'", workflow)
        self.assertIn("desktop/build/compose/binaries/main/app/THIRD-PARTY-SOURCE.txt", workflow)
        self.assertIn("-DistributionRoot 'desktop/build/compose/binaries/main/app'", workflow)
        self.assertNotIn("-DistributionRoot 'desktop/build/compose/binaries/main/exe'", workflow)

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
        self.assertIn("dns-recovery.bin", uninstall)
        self.assertIn("warp-lease.bin", uninstall)
        self.assertIn("Refusing to remove service with unrecovered network state", uninstall)


if __name__ == "__main__":
    unittest.main()
