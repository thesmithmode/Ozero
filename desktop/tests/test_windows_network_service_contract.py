import pathlib
import re
import shutil
import subprocess
import textwrap
import unittest

if __package__:
    from .windows_service_package_contract import WindowsServicePackageChecks
    from .windows_service_smoke_contract import WindowsServiceSmokeChecks, WindowsServiceWarpSmokeChecks
else:
    from windows_service_package_contract import WindowsServicePackageChecks
    from windows_service_smoke_contract import WindowsServiceSmokeChecks, WindowsServiceWarpSmokeChecks


ROOT = pathlib.Path(__file__).resolve().parents[2]
SERVICE_SOURCE = ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/vpn/windows/service"


class WindowsNetworkServiceContractTest(unittest.TestCase):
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
        caller = (SERVICE_SOURCE / "WindowsNetworkServiceCaller.kt").read_text(encoding="utf-8")
        self.assertIn("PIPE_REJECT_REMOTE_CLIENTS", source)
        self.assertIn("ImpersonateNamedPipeClient", caller)
        self.assertIn("CheckTokenMembership", caller)
        self.assertIn("ProcessIdToSessionId", caller)
        self.assertIn("verifyInstalledUiProcess", caller)
        self.assertIn("WTSGetActiveConsoleSessionId", caller)
        self.assertIn("allowedCaller.userSid", caller)
        self.assertNotIn("A;;GA;;;IU", source)

    def test_service_pipe_accept_observes_stop_and_restores_blocking_io(self):
        source = (SERVICE_SOURCE / "WindowsNetworkServiceHost.kt").read_text(encoding="utf-8")
        connection = (SERVICE_SOURCE / "WindowsNetworkServiceConnection.kt").read_text(encoding="utf-8")
        accept = connection[connection.index("internal fun WinApi.awaitPipeClient"):]
        serve = connection[connection.index("internal fun WinApi.serveOnePipe"):connection.index("internal fun WinApi.awaitPipeClient")]
        self.assertIn("PIPE_NOWAIT", source)
        self.assertIn("while (!stopRequested.get())", accept)
        self.assertIn("ERROR_PIPE_LISTENING -> Thread.sleep(50)", accept)
        self.assertIn("ERROR_PIPE_CONNECTED -> return true", accept)
        self.assertIn("serveConnected(pipe, allowedCaller)", serve)
        self.assertIn("readRequests(pipe, allowedCaller, authenticatedProcessId, input, output)", serve)
        self.assertIn("WindowsNetworkServiceConnection(this, leases, journal).serve()", serve)
        self.assertLess(serve.index("serveConnected(pipe, allowedCaller)"), serve.index("WindowsNetworkPipeCleanup.close("))
        stop_check = serve.index("if (!pipeIo.awaitClient(pipe) || api.stopRequested.get()) return")
        restore_mode = serve.index("SetNamedPipeHandleState")
        authenticate = serve.index("pipeIo.authenticate(pipe, allowedCaller, authenticatedProcessId)")
        self.assertLess(stop_check, restore_mode)
        self.assertLess(restore_mode, authenticate)
        self.assertLess(restore_mode, serve.index("readRequests(pipe, allowedCaller, authenticatedProcessId, input, output)"))

    def test_packet_pipe_authenticates_native_process_before_accepting_owner(self):
        source = (SERVICE_SOURCE / "WindowsPacketPipeNativeSession.kt").read_text(encoding="utf-8")
        packet = source[source.index("internal class WindowsPacketPipeNativeSession"):]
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
        connection = (SERVICE_SOURCE / "WindowsNetworkServiceConnection.kt").read_text(encoding="utf-8")
        protocol = (SERVICE_SOURCE / "WindowsNetworkBrokerProtocol.kt").read_text(encoding="utf-8")
        decoder = host[host.index("internal fun decodeRequestFrameBody"):host.index("fun run()")]
        request_loop_start = connection.index("while (true) {", connection.index("internal fun WinApi.serveOnePipe"))
        request_loop = connection[request_loop_start:connection.index("val response = try")]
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
        self.assertLess(request_loop.index("decodeRequestFrameBody(input, frameLength)"), request_loop.index("respond(pipe, output, authenticatedCaller, request)"))
        self.assertIn("fun readFrameLength(input: DataInputStream): Int", protocol)
        self.assertIn("length in 1..MAX_FRAME_BYTES", protocol)
        self.assertIn("fun readFrameBody(input: DataInputStream, length: Int): ByteArray", protocol)
        self.assertIn("internal fun requireWin32Success(stage: String, result: Int)", host)
        self.assertIn("Native.getLastError()", host)
        caller = (SERVICE_SOURCE / "WindowsNetworkServiceCaller.kt").read_text(encoding="utf-8")
        authentication = caller[
            caller.index("internal fun WinApi.authenticateCaller"):caller.index("private fun WinApi.sidToString")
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
        self.assertNotIn("ImpersonationRevertFailure", caller)

    def test_service_recovers_before_accepting_clients(self):
        host = (SERVICE_SOURCE / "WindowsNetworkServiceHost.kt").read_text(encoding="utf-8")
        recovery_source = (SERVICE_SOURCE / "WindowsNetworkStartupRecovery.kt").read_text(encoding="utf-8")
        runtime = (SERVICE_SOURCE / "WindowsNetworkServiceRuntime.kt").read_text(encoding="utf-8")
        loop_start = host.index("internal fun runServiceLoop")
        self.assertIn("startWindowsNetworkService()", host[host.index("private fun runService()"):loop_start])
        production = runtime[runtime.index("internal fun WinApi.startWindowsNetworkService()"):runtime.index("private fun WinApi.createPacketRegistry")]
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

        startup_start = recovery_source.index("internal fun recoverStartup(")
        stages_start = recovery_source.index("private fun recoverStartupStages(", startup_start)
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
        startup = recovery_source[startup_start:stages_start]
        self.assertIn("recover = { recoverStartupStages(leases, journal, recoverHev, recoverWarp, recoverNetwork) }", startup)
        self.assertIn("ERROR_OPERATION_ABORTED", startup)
        self.assertIn("ERROR_EXCEPTION_IN_SERVICE", startup)
        self.assertIn("catch (failure: InterruptedException)", startup)
        self.assertIn("catch (failure: Throwable)", startup)
        self.assertIn("reportStartupFailure(journal, failure, ERROR_OPERATION_ABORTED, reportStatus)", startup)
        self.assertIn("reportStartupFailure(journal, failure, ERROR_EXCEPTION_IN_SERVICE, reportStatus)", startup)
        self.assertEqual(2, startup.count("return false"))
        self.assertLess(startup.index("return false"), startup.index("return true"))
        failure_report = recovery_source[recovery_source.index("private fun reportStartupFailure("):stages_start]
        self.assertIn("reportStatus(SERVICE_STOPPED, 0, 0, exitCode)", failure_report)
        recovery = recovery_source[stages_start:recovery_source.index("private fun runRecoveryStep", stages_start)]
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

    def test_service_releases_disconnected_owners_and_orders_shutdown(self):
        host = (SERVICE_SOURCE / "WindowsNetworkServiceConnection.kt").read_text(encoding="utf-8")
        serve_method = host[host.index("internal fun WinApi.serveOnePipe"):host.index("internal fun WinApi.awaitPipeClient")]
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

    def test_open_thread_token_uses_pointer_sized_current_thread_handle(self):
        caller = (SERVICE_SOURCE / "WindowsNetworkServiceCaller.kt").read_text(encoding="utf-8")
        authentication = caller[
            caller.index("internal fun WinApi.authenticateCaller"):caller.index("private fun WinApi.sidToString")
        ]
        self.assertIn('nativeCalls.kernelPointer("GetCurrentThread", emptyArray())', authentication)
        self.assertIn("arrayOf(currentThread, 0x0008, 1, tokenOut)", authentication)
        self.assertNotIn("Pointer.createConstant(-2)", authentication)

    def test_installed_healthcheck_is_authenticated_and_has_no_network_mutation(self):
        host = (SERVICE_SOURCE / "WindowsBrokerRequestHandler.kt").read_text(encoding="utf-8")
        client = (SERVICE_SOURCE / "WindowsNetworkBrokerClient.kt").read_text(encoding="utf-8")
        main = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/Main.kt").read_text(encoding="utf-8")
        lease = (SERVICE_SOURCE / "WindowsNetworkLeaseService.kt").read_text(encoding="utf-8")
        health = re.search(r"is\s+WindowsNetworkBrokerProtocol\.Request\.Health\s*->\s*\{([^{}]*)\}", host)
        self.assertIsNotNone(health)
        self.assertRegex(
            health.group(1),
            r"\A\s*result\.processExitCode\s*=\s*leases\.hevExitCode\s*\(\s*authenticatedCaller\s*,\s*request\.leaseId\s*\)\s*\Z",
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
        starter = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/engines/warp/DesktopWarpPlatformStarter.kt").read_text(encoding="utf-8")
        selector = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/engines/warp/DesktopWarpStartupSelector.kt").read_text(encoding="utf-8")
        provider = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/vpn/windows/WindowsAmneziaWarpSessionProvider.kt").read_text(encoding="utf-8")
        self.assertLess(lease.index("tunnelJournal.persistWarpPending"), lease.index("backend.install(configIni, tunnelName)"))
        self.assertIn("backend.recover(record.tunnelName)", journal)
        self.assertIn("tunnelName: String", backend)
        self.assertIn("DesktopWarpPlatformStarter(", connection)
        self.assertIn("DesktopWarpStartupSelector(\n        platformStarter,", connection)
        self.assertIn("startupSelector.start(", connection)
        self.assertIn("platformStarter.start(", selector)
        self.assertIn("WindowsNetworkBrokerClient.shared.startWarpSession", starter)
        self.assertNotIn("WindowsAmneziaWarpSessionProvider", connection)
        self.assertNotIn("WindowsAmneziaWarpSessionProvider", starter)
        self.assertNotIn("WindowsAmneziaWarpSessionProvider", selector)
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

    def test_warp_recovery_confirms_removal_before_deleting_runtime(self):
        lease = (SERVICE_SOURCE / "WindowsNetworkLeaseService.kt").read_text(encoding="utf-8")
        provider = (ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/vpn/windows/WindowsAmneziaWarpSessionProvider.kt").read_text(encoding="utf-8")
        delete_tree = provider[provider.index("private fun deleteTree"):provider.index("private fun assertTunnelUnregistered")]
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

    def test_health_rpc_diagnostics_correlate_client_and_service_and_survive_timeout(self):
        client = (SERVICE_SOURCE / "WindowsBrokerPipeConnection.kt").read_text(encoding="utf-8")
        host = (SERVICE_SOURCE / "WindowsNetworkServiceConnection.kt").read_text(encoding="utf-8")
        native_host = (SERVICE_SOURCE / "WindowsNetworkServiceHost.kt").read_text(encoding="utf-8")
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
        self.assertIn('namedPipeClientProcessId(pipe)', native_host)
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


# Keep the concrete suites in the module selected by the Windows CI job.
class WindowsServicePackageContractTest(WindowsServicePackageChecks, unittest.TestCase):
    pass


class WindowsServiceSmokeContractTest(WindowsServiceSmokeChecks, unittest.TestCase):
    pass


class WindowsServiceWarpSmokeContractTest(WindowsServiceWarpSmokeChecks, unittest.TestCase):
    pass


if __name__ == "__main__":
    unittest.main()

