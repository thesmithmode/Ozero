package ru.ozero.desktop

import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient
import ru.ozero.desktop.vpn.linux.currentLinuxUid

internal object DesktopLinuxWarpReadinessSmoke {
    fun verify(
        store: DesktopLogStore,
        brokerClientFactory: (Path, (List<String>) -> Process, (String, Throwable) -> Unit) ->
            LinuxHelperSessionBrokerClient,
    ) {
        val helperPath = Path.of("/usr/libexec/ozero/ozero-net-helper")
        val launches = AtomicInteger()
        val commands = mutableListOf<List<String>>()
        val process = AtomicReference<Process?>()
        val uid = currentLinuxUid()
        val processLauncher: (List<String>) -> Process = { command ->
            launches.incrementAndGet()
            commands += command
            val brokerCommand = """
                printf '{"event":"authorized","version":1,"uid":%s}\n' "${'$'}1"
                exec sleep 30
            """.trimIndent()
            ProcessBuilder("/bin/sh", "-c", brokerCommand, "ozero-broker-smoke", uid.toString())
                .start()
                .also(process::set)
        }
        val diagnosticLogger: (String, Throwable) -> Unit = { message, failure ->
            DesktopConnectionDiagnostics.recordFailure(store, "Linux helper broker", message, failure)
        }
        val client = brokerClientFactory(helperPath, processLauncher, diagnosticLogger)
        val brokerScope = LinuxHelperSessionBroker.installClientForPackageSmoke(client)
        val connection = DesktopWarpConnection()
        var primaryFailure: Throwable? = null
        try {
            val fixtureKey = Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
            val profileIni = """
                [Interface]
                PrivateKey = $fixtureKey
                Address = 10.64.0.2/32
                DNS = 1.1.1.1

                [Peer]
                PublicKey = $fixtureKey
                AllowedIPs = 0.0.0.0/0
                Endpoint = 198.51.100.1:2408
            """.trimIndent()
            val profile = when (val result = DesktopWarpProfile.parse(profileIni)) {
                is DesktopWarpProfileResult.Parsed -> result.profile
                else -> error("The WARP readiness timeout smoke profile did not parse")
            }
            val outcome = connection.connect(profile, "Installed WARP broker readiness timeout")
                .get(5, TimeUnit.SECONDS)
            check(outcome == DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete) {
                "The WARP connection did not finish after the broker failed before readiness"
            }
            val failed = WarpReadinessDiagnostics.awaitState(connection::snapshot, DesktopWarpConnection.State.FAILED)
            WarpReadinessDiagnostics.verifyReadinessFailure(failed)

            connection.disconnect()
            WarpReadinessDiagnostics.awaitState(connection::snapshot, DesktopWarpConnection.State.STOPPED)
            BrokerSmokeChecks.verifySingleLaunch(launches.get(), commands, helperPath)
            WarpReadinessDiagnostics.verifyBrokerExit(process.get())
            WarpReadinessDiagnostics.verifyReadinessLog(store.readRecent().joinToString("\n"))
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            WarpReadinessDiagnostics.cleanup(primaryFailure, connection::stopAndClose, client, brokerScope)
        }
    }

    fun createBrokerClient(
        helperPath: Path,
        processLauncher: (List<String>) -> Process,
        diagnosticLogger: (String, Throwable) -> Unit,
    ): LinuxHelperSessionBrokerClient = LinuxHelperSessionBroker.createClient(
        helperPath = helperPath,
        startupTimeoutMillis = 100,
        defaultRequestTimeoutMillis = 1_000,
        shutdownTimeoutMillis = 1_000,
        processLauncher = processLauncher,
        diagnosticLogger = diagnosticLogger,
    )
}
