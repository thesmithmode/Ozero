import base64
import os
import pathlib
import re
import shutil
import subprocess
import tempfile
import textwrap
import unittest


ROOT = pathlib.Path(__file__).resolve().parents[2]
SERVICE_SOURCE = ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/vpn/windows/service"
INSTALLER = ROOT / "desktop/windows/install-network-service.ps1"
UPDATER = ROOT / "desktop/windows/update-network-service.ps1"
UNINSTALLER = ROOT / "desktop/windows/uninstall-network-service.ps1"
PACKAGE_MODULE = ROOT / "desktop/windows/NetworkServicePackage.psm1"
PACKAGE_STAGER = ROOT / "desktop/windows/Stage-ServicePackage.ps1"


class WindowsNetworkServiceContractTest(unittest.TestCase):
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

    def test_windows_route_lookup_has_its_own_bounded_timeout(self):
        source = (SERVICE_SOURCE.parents[1] / "routing/WindowsRouteConfigurator.kt").read_text(encoding="utf-8")
        self.assertIn("COMMAND_TIMEOUT = Duration.ofSeconds(12)", source)
        self.assertIn("ROUTE_LOOKUP_TIMEOUT = Duration.ofSeconds(30)", source)
        self.assertEqual(1, source.count("timeout = ROUTE_LOOKUP_TIMEOUT"))
        start = source.index("override fun findRoute(")
        end = source.index("override fun findBridgeAdapter(", start)
        self.assertIn("timeout = ROUTE_LOOKUP_TIMEOUT", source[start:end])
        self.assertIn("awaitCompletion(process, timeout.seconds, TimeUnit.SECONDS)", source)

    def test_find_net_route_uses_route_record_not_source_address(self):
        powershell = shutil.which("pwsh")
        if powershell is None:
            self.skipTest("PowerShell is unavailable")
        routing = SERVICE_SOURCE.parents[1] / "routing/WindowsRouteConfigurator.kt"
        source = routing.read_text(encoding="utf-8").replace("__OZERO_DOLLAR__", "$")
        start = source.index("$route = $found.NetRoute")
        end = source.index("$upstreamAdapter = Get-NetAdapter", start)
        selector = textwrap.dedent(source[start:end])
        fixtures = (
            ("@($address, $expected)", True),
            ("[pscustomobject]@{NetRoute=$expected}", True),
            ("@($address)", False),
        )
        cases = []
        for index, (found, has_route) in enumerate(fixtures, 1):
            if has_route:
                check = f"""
                    {selector}
                    if ($route.DestinationPrefix -ne '0.0.0.0/0' -or $route.NextHop -ne '192.0.2.1') {{
                        throw 'Unexpected route record'
                    }}
                """
            else:
                check = f"""
                    $caught = $null
                    try {{
                        {selector}
                    }} catch {{
                        $caught = $_.Exception.Message
                    }}
                    if ($null -eq $caught -or $caught -notlike '*No upstream route found for endpoint*') {{
                        throw "Expected missing-route error, got: $caught"
                    }}
                """
            cases.append(f"""
                try {{ & {{
                    $ErrorActionPreference = 'Stop'
                    $address = [pscustomobject]@{{InterfaceIndex=5;IPAddress='192.0.2.10'}}
                    $expected = [pscustomobject]@{{
                        InterfaceIndex=5;DestinationPrefix='0.0.0.0/0';NextHop='192.0.2.1';RouteMetric=10
                    }}
                    $found = {found}
                    {check}
                }} }} catch {{ throw "Route case {index} failed: $_" }}
            """)
        result = subprocess.run(
            [powershell, "-NoProfile", "-NonInteractive", "-Command", "$ErrorActionPreference = 'Stop'\n" + "\n".join(cases)],
            capture_output=True,
            text=True,
            timeout=90,
        )
        self.assertEqual(0, result.returncode, result.stderr or result.stdout)

    def test_pipe_protocol_is_typed_bounded_and_has_no_command_fields(self):
        source = (SERVICE_SOURCE / "WindowsNetworkBrokerProtocol.kt").read_text(encoding="utf-8")
        self.assertIn("MAX_FRAME_BYTES = 64 * 1024", source)
        self.assertIn("data class Start", source)
        self.assertIn("data class StartWarp", source)
        self.assertIn("data class StartHev", source)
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

    def test_service_pipe_accept_observes_stop_and_restores_blocking_io(self):
        source = (SERVICE_SOURCE / "WindowsNetworkServiceHost.kt").read_text(encoding="utf-8")
        accept = source[source.index("internal fun awaitPipeClient"):source.index("internal fun activeConsoleCaller")]
        serve = source[source.index("internal fun serveOnePipe"):source.index("internal fun awaitPipeClient")]
        self.assertIn("PIPE_NOWAIT", source)
        self.assertIn("while (!stopRequested.get())", accept)
        self.assertIn("ERROR_PIPE_LISTENING -> Thread.sleep(50)", accept)
        self.assertIn("ERROR_PIPE_CONNECTED -> return true", accept)
        stop_check = serve.index("if (!pipeIo.awaitClient(pipe) || stopRequested.get()) return")
        restore_mode = serve.index("SetNamedPipeHandleState")
        authenticate = serve.index("pipeIo.authenticate(pipe, allowedCaller, authenticatedProcessId)")
        self.assertLess(stop_check, restore_mode)
        self.assertLess(restore_mode, authenticate)

    def test_packet_pipe_authenticates_native_process_before_accepting_owner(self):
        source = (SERVICE_SOURCE / "WindowsNetworkServiceHost.kt").read_text(encoding="utf-8")
        packet = source[source.index("private inner class PacketPipeSession"):source.index("internal fun serveOnePipe")]
        native_pid = packet.index("namedPipeClientProcessId(pipe)")
        owner_check = packet.index("pid == expected.processId")
        authenticate = packet.index("authenticateCaller(pipe, expected, pid)")
        self.assertLess(native_pid, owner_check)
        self.assertLess(owner_check, authenticate)

    def test_urnetwork_uses_service_owned_packet_tunnel_on_windows(self):
        adapter_path = ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/engines/urnetwork/UrnetworkDesktopHostAdapter.kt"
        source = adapter_path.read_text(encoding="utf-8")
        windows = source[source.index("internal fun openWindowsTunnel"):source.index("internal class UrnetworkWindowsServiceTunnel")]
        self.assertIn("WindowsNetworkBrokerClient.shared.startPacketSession", windows)
        self.assertIn("WindowsPacketTunnelKind.URNETWORK", windows)
        self.assertIn("platformLease = session.lease", windows)
        self.assertNotIn("WintunTunnelProvider", windows)
        self.assertNotIn("wintun.dll", windows.lower())

    def test_service_reads_only_bounded_frame_length_before_authenticating_each_request(self):
        host = (SERVICE_SOURCE / "WindowsNetworkServiceHost.kt").read_text(encoding="utf-8")
        protocol = (SERVICE_SOURCE / "WindowsNetworkBrokerProtocol.kt").read_text(encoding="utf-8")
        serve_method = host[host.index("internal fun serveOnePipe"):host.index("internal fun awaitPipeClient")]
        decoder = host[host.index("internal fun decodeRequestFrameBody"):host.index("fun run()")]
        request_loop_start = host.index("while (true) {", host.index("internal fun serveOnePipe"))
        request_loop = host[request_loop_start:host.index("val response = try")]
        self.assertIn("WindowsNetworkBrokerProtocol.readFrameLength(input)", request_loop)
        self.assertIn("pipeIo.authenticate(pipe, allowedCaller, authenticatedProcessId)", request_loop)
        self.assertIn("decodeRequestFrameBody(input, frameLength)", request_loop)
        self.assertLess(
            request_loop.index("readFrameLength(input)"),
            request_loop.index("pipeIo.authenticate(pipe, allowedCaller, authenticatedProcessId)"),
        )
        self.assertLess(
            request_loop.index("pipeIo.authenticate(pipe, allowedCaller, authenticatedProcessId)"),
            request_loop.index("decodeRequestFrameBody(input, frameLength)"),
        )
        self.assertIn("decodeRequestFrameBody(input, frameLength)", request_loop)
        self.assertRegex(
            decoder,
            r"decodeRequest\(\s*WindowsNetworkBrokerProtocol\.readFrameBody\(input, frameLength\)",
        )
        self.assertIn("length in 1..MAX_FRAME_BYTES", protocol)
        self.assertIn("if (caller == null) caller = authenticatedCaller", request_loop)
        self.assertIn("require(caller == authenticatedCaller)", request_loop)
        self.assertIn("fun readFrameLength(input: DataInputStream): Int", protocol)
        self.assertIn("length in 1..MAX_FRAME_BYTES", protocol)
        self.assertIn("fun readFrameBody(input: DataInputStream, length: Int): ByteArray", protocol)
        self.assertIn("internal fun requireWin32Success(stage: String, result: Int)", host)
        self.assertIn("Native.getLastError()", host)
        authentication = host[
            host.index("internal fun authenticateCaller"):host.index("private fun sidToString")
        ]
        self.assertIn("val authentication = runCatching {", authentication)
        revert = 'nativeCalls.advapiInt("RevertToSelf", emptyArray())'
        self.assertLess(authentication.index("runCatching {"), authentication.index(revert))
        self.assertLess(
            authentication.index(revert),
            authentication.index("authentication.getOrThrow()"),
        )
        self.assertIn("Runtime.getRuntime().halt(FATAL_IMPERSONATION_REVERT_EXIT_CODE)", authentication)
        self.assertLess(
            authentication.index(revert),
            authentication.index("Runtime.getRuntime().halt(FATAL_IMPERSONATION_REVERT_EXIT_CODE)"),
        )
        self.assertLess(
            authentication.index("Runtime.getRuntime().halt(FATAL_IMPERSONATION_REVERT_EXIT_CODE)"),
            authentication.index("authentication.getOrThrow()"),
        )
        self.assertNotIn("ImpersonationRevertFailure", host)
        loop_start = host.index("internal fun runServiceLoop")
        production = host[host.index("private fun runService()"):loop_start]
        binding = production[production.index("runServiceLoop("):]
        self.assertIn("directRegistry = installedWindowsDirectSmokeRegistry", production)
        release = (ROOT / "desktop/src/production/kotlin/ru/ozero/desktop/ReleasePackageChecks.kt").read_text(
            encoding="utf-8",
        )
        self.assertRegex(release, r"installedWindowsDirectSmokeRegistry\([\s\S]*?\):[^=]+ = null")
        self.assertRegex(
            binding,
            r"recoverHev\s*=\s*\{\s*classifierStager\.recover\(\)\s*"
            r"hevBackend\.recoverBeforeNetworkRestoration\(\)\s*\},",
        )
        self.assertIn("recoverWarp = { journal.recoverWarpTunnel(warpBackend) }", binding)
        self.assertIn("recoverNetwork = configurator::recoverServiceNetworkState", binding)
        self.assertIn("acceptClient = { serveOnePipe(leases, journal) }", binding)
        self.assertEqual(1, production.count("serveOnePipe("))

        startup_start = host.index("private fun recoverStartup(")
        stages_start = host.index("private fun recoverStartupStages(", startup_start)
        loop = host[loop_start:host.index("internal fun serviceStatus", loop_start)]
        running = loop.index("while (true) {\n                serviceStatus(SERVICE_RUNNING")
        startup_guard = re.search(
            r"\bval\s+startupRecovered\s*=\s*recoverStartup\s*\(\s*"
            r"leases\s*,\s*journal\s*,\s*recoverHev\s*,\s*recoverWarp\s*,\s*"
            r"recoverNetwork\s*,\s*retryDelay\s*,\s*::\s*serviceStatus\s*,?\s*\)\s*"
            r"if\s*\(\s*!\s*startupRecovered\s*\)\s*(?:\{\s*return\s*\}|return\b)",
            loop,
        )
        self.assertIsNotNone(startup_guard)
        self.assertLess(startup_guard.end(), running)
        startup = host[startup_start:stages_start]
        self.assertIn("recover = { recoverStartupStages(leases, journal, recoverHev, recoverWarp, recoverNetwork) }", startup)
        self.assertIn("ERROR_OPERATION_ABORTED", startup)
        self.assertIn("ERROR_EXCEPTION_IN_SERVICE", startup)
        self.assertIn("catch (failure: InterruptedException)", startup)
        self.assertIn("catch (failure: Throwable)", startup)
        self.assertIn("reportStartupFailure(journal, failure, ERROR_OPERATION_ABORTED, reportStatus)", startup)
        self.assertIn("reportStartupFailure(journal, failure, ERROR_EXCEPTION_IN_SERVICE, reportStatus)", startup)
        self.assertEqual(2, startup.count("return false"))
        self.assertLess(startup.index("return false"), startup.index("return true"))
        failure_report = host[host.index("private fun reportStartupFailure("):stages_start]
        self.assertIn("reportStatus(SERVICE_STOPPED, 0, 0, exitCode)", failure_report)
        recovery = host[stages_start:host.index("private fun runRecoveryStep", stages_start)]
        self.assertIn("leases.recoverBeforeAcceptingClients(", recovery)
        self.assertLess(recovery.index("recoverHevProcesses"), recovery.index("recoverWarpTunnel"))
        self.assertLess(recovery.index("recoverWarpTunnel"), recovery.index("recoverNetworkState"))
        for argument, stage, callback in (
            ("recoverHevProcesses", "HEV", "recoverHev"),
            ("recoverWarpTunnel", "WARP", "recoverWarp"),
            ("recoverNetworkState", "NETWORK", "recoverNetwork"),
        ):
            self.assertRegex(
                recovery,
                rf'{argument} = {{\s*runRecoveryStep\(\s*journal, "{stage}_RECOVERY_BEGIN", '
                rf'"{stage}_RECOVERY_COMPLETE", {callback},?\s*\)',
            )
        self.assertLess(running, loop.index("leases.retryDisconnectedOwnerCleanup()"))
        self.assertLess(loop.index("leases.retryDisconnectedOwnerCleanup()"), loop.index("acceptClient()"))
        lease = (SERVICE_SOURCE / "WindowsNetworkLeaseService.kt").read_text(encoding="utf-8")
        steps = lease[lease.index("recoverHevProcesses: () -> Unit"):lease.index("internal fun stopNetworkLease")]
        self.assertLess(steps.index("recoverHevProcesses()"), steps.index("recoverWarpTunnel()"))
        self.assertLess(steps.index("recoverWarpTunnel()"), steps.index("recoverNetworkState()"))
        self.assertLess(steps.index("recoverNetworkState()"), steps.index("clearRecovered()"))
        self.assertIn("releaseOwner = leases::releaseAfterPipeDisconnect", serve_method)
        release = lease[lease.index("override fun releaseAfterPipeDisconnect"):lease.index("val retryDisconnectedOwnerCleanup")]
        self.assertLess(release.index("markDisconnected(caller)"), release.index("stopNetworkLease()"))
        self.assertLess(release.index("classifierRegistry?.disconnect(caller)"), release.index("stopNetworkLease()"))
        self.assertLess(release.index("stopNetworkLease()"), release.index("retryDisconnected()"))
        self.assertIn("lease.owner == caller", release)
        self.assertIn("current == null", release)
        shutdown = lease[
            lease.index("internal fun WindowsNetworkLeaseService.stopForServiceShutdown"):
            lease.index("internal fun WindowsNetworkLeaseService.recoverBeforeAcceptingClients")
        ]
        self.assertLess(shutdown.index("stopNetworkLease()"), shutdown.index("packetRegistry?.shutdown()"))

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

    def test_open_thread_token_uses_pointer_sized_current_thread_handle(self):
        host = (SERVICE_SOURCE / "WindowsNetworkServiceHost.kt").read_text(encoding="utf-8")
        authentication = host[
            host.index("internal fun authenticateCaller"):host.index("private fun sidToString")
        ]
        self.assertIn('nativeCalls.kernelPointer("GetCurrentThread", emptyArray())', authentication)
        self.assertIn("arrayOf(currentThread, 0x0008, 1, tokenOut)", authentication)
        self.assertNotIn("Pointer.createConstant(-2)", authentication)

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
        host = (SERVICE_SOURCE / "WindowsNetworkServiceHost.kt").read_text(encoding="utf-8")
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
        client = (SERVICE_SOURCE / "WindowsNetworkBrokerClient.kt").read_text(encoding="utf-8")
        self.assertIn("SERVICE_QUERY_STATUS", client)
        self.assertIn("SERVICE_QUERY_CONFIG", client)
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

    def test_installed_healthcheck_is_authenticated_and_has_no_network_mutation(self):
        host = (SERVICE_SOURCE / "WindowsNetworkServiceHost.kt").read_text(encoding="utf-8")
        client = (SERVICE_SOURCE / "WindowsNetworkBrokerClient.kt").read_text(encoding="utf-8")
        main = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/Main.kt").read_text(encoding="utf-8")
        lease = (SERVICE_SOURCE / "WindowsNetworkLeaseService.kt").read_text(encoding="utf-8")
        health = re.search(r"is\s+WindowsNetworkBrokerProtocol\.Request\.Health\s*->\s*\{([^{}]*)\}", host)
        self.assertIsNotNone(health)
        self.assertRegex(
            health.group(1),
            r"\A\s*processExitCode\s*=\s*leases\.hevExitCode\s*\(\s*authenticatedCaller\s*,\s*request\.leaseId\s*\)\s*\Z",
        )
        self.assertIn("fun hevExitCode(caller: WindowsPipeCaller, leaseId: UUID)", lease)
        self.assertIn("caller.requireInteractiveLocal()", lease)
        self.assertIn("lease.owner == caller && lease.id == leaseId", lease)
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
        self.assertIn("WinCrypt.DATA_BLOB()", provider)
        self.assertNotIn("private class DataBlob", provider)
        self.assertIn("secureServiceDirectory(appRoot, create)", provider)
        self.assertIn("secureServiceDirectory(root, create)", provider)
        self.assertIn("FILE_ATTRIBUTE_REPARSE_POINT", provider)
        delete_tree = provider[provider.index("private fun deleteTree"):provider.index("private fun assertTunnelUnregistered")]
        self.assertIn('matches(Regex("ozero[A-Za-z0-9]{9}"))', delete_tree)
        self.assertNotIn('(?i)', delete_tree)
        self.assertIn("assertTunnelUnregistered = { assertTunnelUnregistered(tunnelName) }", provider)
        self.assertIn("FILE_ATTRIBUTE_READONLY", provider)
        self.assertIn("ERROR_SHARING_VIOLATION", provider)
        self.assertIn("registeredServices=${serviceNames.size} processExit=$processExit", provider)
        self.assertIn("cleanupRole=${it.role.name} cleanupReadonly=${it.isReadOnly} cleanupWin32Error=${it.errorCode}", provider)
        self.assertIn("OpenProcess", provider)
        self.assertIn("PROCESS_SYNCHRONIZE, 0, processId", provider)
        self.assertIn("SERVICE_PROCESS_EXIT_TIMEOUT_MILLIS = 5_000", provider)
        self.assertIn("WindowsAmneziaWarpProcessWait.awaitAll", provider)
        self.assertIn("timeoutNanos - (nowNanos() - startedAtNanos)", provider)
        self.assertIn("SERVICE_QUERY_CONFIG or SERVICE_QUERY_STATUS", provider)
        inspector_start = provider.index("internal object WindowsAmneziaWarpServiceProcessInspector")
        capture_start = provider.index("fun captureOwnedServiceProcess", inspector_start)
        capture_process = provider[capture_start:provider.index("private fun queryServiceBinaryPath", capture_start)]
        self.assertLess(capture_process.index("queryServiceBinaryPath(service)"), capture_process.index('"OpenProcess"'))
        self.assertLess(capture_process.index("calls.queryStatus(service)"), capture_process.index("calls.openProcess(processId)"))
        self.assertLess(capture_process.index("calls.openProcess(processId)"), capture_process.rindex("calls.queryStatus(service)"))
        self.assertIn("requireSameRunningProcess(processId, currentStatus)", capture_process)
        self.assertIn("requireSameRunningProcess", provider)
        self.assertIn("queryAmneziaWarpServiceStatus(service)", capture_process)
        self.assertNotIn("TerminateProcess", provider)
        runtime_start = provider.index("internal fun recoverRuntime(")
        production = provider[provider.index("internal fun recoverServiceTunnel"):runtime_start]
        binding = production[production.index("val operations = WindowsWarpRecoveryOperations("):]
        self.assertIn("query = WindowsAmneziaWarpServiceProcessInspector::queryWindowsServiceBinaryPath", binding)
        self.assertRegex(
            binding,
            r"prepareDirectory = \{ directory ->\s*restrictDirectoryAcl\(directory\)\s*"
            r"requireSecureDirectory\(root\)\s*requireSecureDirectory\(directory\)\s*\}",
        )
        self.assertIn("capture = WindowsAmneziaWarpServiceProcessInspector::captureOwnedServiceProcess", binding)
        self.assertRegex(
            binding,
            r'uninstall = \{ executable, name ->\s*'
            r'runCommand\(executable, executable.parent, "/uninstalltunnelservice", name\)\s*\}',
        )
        self.assertIn("deleteRuntime = { directory -> deleteTree(directory, root) }", binding)
        self.assertEqual(1, production.count("deleteTree("))
        self.assertIn("recoverRuntime(tunnelName, root, operations)", binding)

        recover = provider[runtime_start:provider.index("internal fun withRoutingTableDisabled", runtime_start)]
        uninstall = recover.index("operations.uninstall(executable, tunnelName)")
        wait = recover.index("WindowsAmneziaWarpProcessWait.awaitAll")
        verify_absent = recover.index("operations.query(it) == null")
        confirmed = recover.index('"AmneziaWG tunnel service remained installed after cleanup."')
        capture = recover.index("operations.capture(name, executable)")
        self.assertLess(recover.index("operations.prepareDirectory(directory)"), capture)
        self.assertLess(capture, uninstall)
        self.assertLess(uninstall, wait)
        self.assertLess(wait, verify_absent)
        self.assertLess(verify_absent, confirmed)
        self.assertLess(confirmed, recover.index("operations.deleteRuntime(directory)"))
        self.assertIn('"AmneziaWGTunnel\\$$tunnelName", "WireGuardTunnel\\$$tunnelName"', provider)
        self.assertIn("requireSecureDirectory(ancestor)", provider)
        self.assertIn("assertTunnelUnregistered = { assertTunnelUnregistered(tunnelName) }", delete_tree)
        self.assertNotIn("restrictDirectoryAcl", delete_tree)
        self.assertIn('"/reset"', provider)
        runtime_acl_start = provider.index("private fun restrictDirectoryAcl")
        runtime_acl_end = provider.index("private fun serviceRuntimeRoot(create")
        runtime_acl = provider[runtime_acl_start:runtime_acl_end]
        self.assertNotIn("whoami.exe", runtime_acl)
        self.assertIn('"*S-1-5-18:(OI)(CI)F"', runtime_acl)
        self.assertIn('"*S-1-5-32-544:(OI)(CI)F"', runtime_acl)
        self.assertNotIn("current Windows user", runtime_acl)
        self.assertIn("runtimeAclCommandArguments().forEach", runtime_acl)
        self.assertIn("runCaptured(icacls, listOf(directoryArgument) + arguments)", runtime_acl)
        self.assertLess(lease.index("recoverWarpTunnel()"), lease.index("recoverNetworkState()"))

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

    def test_installed_warp_smoke_requires_unelevated_ui_and_starts_via_broker(self):
        smoke = (ROOT / "desktop/src/smoke/kotlin/ru/ozero/desktop/DesktopWindowsPackageSmoke.kt").read_text(encoding="utf-8")
        connection = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/engines/warp/DesktopWarpConnection.kt").read_text(encoding="utf-8")
        self.assertIn("WindowsElevationStatus.UNELEVATED", smoke)
        self.assertIn("WindowsNetworkBrokerClient.shared.startWarpSession", connection)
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
        self.assertIn("repeat(2) { runScenario(scenario, routesBefore, reportStage) }", smoke)
        self.assertIn("WindowsPacketTunnelKind.URNETWORK", smoke)
        self.assertIn("WindowsPacketTunnelKind.FPTN", smoke)
        self.assertIn("fptn-packet-echo-verified", stages)

    def test_safe_stage_allowlist_regexes_are_valid_narrow_and_bounded(self):
        sanitizer = (ROOT / "desktop/tests/Get-SafeSmokeStages.ps1").read_text(encoding="utf-8")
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

        for line in (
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
                            "validation-launch-io", "validation-launch-access-denied",
                            "validation-launch-file-missing", "validation-launch-path-missing",
                            "validation-launch-invalid-executable", "validation-launch-elevation-required",
                            "validation-launch-win32-other", "validation-launch-other-io",
                            "validation-output-io", "validation-stdin-open-io", "validation-stdin-write-io",
                            "validation-stdin-close-io", "validation-wait-io",
                        )),
                        "package:direct-failed-validation-launch-io-private-secret",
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
        summary = result.stdout.strip()
        self.assertIn("health-rpc:wait-pipe-returned", summary)
        self.assertIn("package:warp-client-broker-scm-config-size-win32-5", summary)
        self.assertIn("package:warp-installed-cleanup-attempt-1-failed", summary)
        self.assertIn("package:warp-rollback-route-query-launch-failed-createprocess-error-5", summary)
        self.assertIn("package:warp-rollback-route-query-launch-failed-unknown", summary)
        for category in (
            "validation-launch-io", "validation-launch-access-denied", "validation-launch-file-missing",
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
        self.assertIn(
            "valoutcome=startupOutcomeProvider?.invoke(profile,bypassLan)?:startPlatformSession(profile,bypassLan,consentHandover=consentHandover,ipv6Enabled=ipv6Enabled,cancellation=cancellation,)",
            normalized_connection,
        )
        self.assertIn("startupOutcomeDecorator?.invoke(profile, bypassLan, outcome) ?: outcome", connection)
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
        self.assertIn('.orElse(false)', build[build.index('val desktopPackageSmokes'):build.index('val packageChecksSource')])
        self.assertRegex(release, r'internal fun installedWindowsWarpSmokePlan\([\s\S]*?RoutePlan\? = null')
        self.assertIn("WindowsWarpRollbackSmokePlan.build(config, tunnelName, bypassLan, egressOnly)", acceptance)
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

    def test_windows_hev_runtime_is_service_owned_and_ui_has_no_native_launch_path(self):
        provider = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/vpn/windows/WindowsHevPrivilegedProvider.kt").read_text(encoding="utf-8")
        backend = (SERVICE_SOURCE / "WindowsHevTunnelServiceBackend.kt").read_text(encoding="utf-8")
        job = (SERVICE_SOURCE / "WindowsHevJobProcess.kt").read_text(encoding="utf-8")
        controller = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/vpn/core/DesktopVpnController.kt").read_text(encoding="utf-8")
        self.assertIn("startHevSession", provider)
        self.assertNotIn("requireAdministrator", provider)
        self.assertNotIn("ProcessBuilder", provider)
        self.assertIn("WindowsHevJobProcess.start", backend)
        self.assertIn("CREATE_SUSPENDED", job)
        self.assertIn("AssignProcessToJobObject", job)
        self.assertIn("JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE", job)
        self.assertLess(job.index("CREATE_SUSPENDED"), job.index("AssignProcessToJobObject"))
        self.assertLess(job.index("AssignProcessToJobObject"), job.index("ResumeThread"))
        self.assertIn("destroyForcibly", backend)
        lease = (SERVICE_SOURCE / "WindowsNetworkLeaseService.kt").read_text(encoding="utf-8")
        self.assertLess(lease.index("recoverHevProcesses()"), lease.index("recoverWarpTunnel()"))
        self.assertLess(lease.index("recoverWarpTunnel()"), lease.index("recoverNetworkState()"))
        self.assertIn("startedTunnel.ownsRoutePlan", controller)
        self.assertIn("process-stop", (ROOT / "desktop/src/test/kotlin/ru/ozero/desktop/vpn/windows/service/WindowsNetworkLeaseServiceTest.kt").read_text(encoding="utf-8"))
        self.assertIn("Request.StartHev", (SERVICE_SOURCE / "WindowsNetworkBrokerProtocol.kt").read_text(encoding="utf-8"))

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
        self.assertEqual(workflow.count("desktop/build/compose/binaries/main/app/Ozero/THIRD-PARTY-SOURCE.txt"), 2)
        self.assertIn("-DistributionRoot 'desktop/build/compose/binaries/main/app/Ozero'", workflow)
        self.assertNotIn("-DistributionRoot 'desktop/build/compose/binaries/main/exe'", workflow)
        self.assertIn("Start-Process -FilePath $installerCopy", workflow)
        self.assertIn("@('/quiet', '/norestart')", workflow)
        self.assertIn("Get-OzeroMsiProducts", workflow)
        self.assertIn("$_.DisplayName -eq 'Ozero'", workflow)
        self.assertIn("@('/x', $productCode, '/qn', '/norestart')", workflow)
        self.assertNotIn("@('/uninstall')", workflow)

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


    def test_health_rpc_diagnostics_correlate_client_and_service_and_survive_timeout(self):
        client = (SERVICE_SOURCE / "WindowsNetworkBrokerClient.kt").read_text(encoding="utf-8")
        host = (SERVICE_SOURCE / "WindowsNetworkServiceHost.kt").read_text(encoding="utf-8")
        journal = (SERVICE_SOURCE / "WindowsNetworkServiceJournal.kt").read_text(encoding="utf-8")
        main = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/Main.kt").read_text(encoding="utf-8")
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")

        self.assertIn("request=$requestId clientPid=$clientProcessId client:$stage", main)
        self.assertIn('"wait-pipe-entered"', client)
        self.assertIn('"request-write-complete"', client)
        self.assertIn('"response-read-entered"', client)
        self.assertIn('"health-request-decoded"', host)
        self.assertIn('"pipe-create-entered"', host)
        self.assertIn('"blocking-mode-reset-entered"', host)
        self.assertIn('namedPipeClientProcessId(pipe)', host)
        self.assertIn('"client-process-identified"', host)
        self.assertIn('"request-handler-entered"', host)
        self.assertIn('"response-flush-complete"', host)
        self.assertIn('requestId=${requestId ?: "-"}', journal)
        self.assertIn("require(stage in HEALTH_RPC_STAGES)", journal)
        self.assertIn("MAX_HEALTH_RPC_TRACE_BYTES = 64 * 1024L", journal)
        trace_writer = journal[journal.index("fun recordHealthRpcTrace"):journal.index("fun recordStartupStage")]
        self.assertNotIn("failure.message", trace_writer)
        self.assertNotIn("requestBytes", trace_writer)
        trace = workflow[
            workflow.index("if ($healthcheckStagePath -and (Test-Path"):
            workflow.index("if ($serviceInstallAttempted -and $thumbprint -and (Get-Service")
        ]
        self.assertIn("Copy-Item", trace)
        self.assertIn("health-rpc.trace", trace)
        self.assertIn("startup-stage.txt", trace)
        self.assertIn("service-diagnostics.log", trace)
        self.assertIn("win32Error=$waitError", client)
        self.assertIn("DesktopCliCommand.WINDOWS_NETWORK_SERVICE_HEALTHCHECK -> checkHealth()", main)
        self.assertIn("exit: (Int) -> Nothing = { kotlin.system.exitProcess(it) }", main)
        healthcheck = main[main.index("private fun checkHealth()"):]
        failure_branch = healthcheck[
            healthcheck.index("catch (failure: Throwable)"):healthcheck.index('stage("health-rpc-returned")')
        ]
        self.assertIn("DesktopApplicationExceptionLogging.recordCaught", failure_branch)
        self.assertIn("exit(1)", failure_branch)
        self.assertIn("name: Upload Windows health RPC diagnostics", workflow)
        self.assertIn("if: always()", workflow)
        self.assertIn("-TimeoutSeconds 30", workflow)


if __name__ == "__main__":
    unittest.main()

