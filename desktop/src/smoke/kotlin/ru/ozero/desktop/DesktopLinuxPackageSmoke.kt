package ru.ozero.desktop

import java.io.PrintWriter
import java.io.StringWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import ru.ozero.desktop.engines.byedpi.LinuxByeDpiProcessLauncher
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease
import ru.ozero.desktop.vpn.linux.currentLinuxUid
import ru.ozero.shared.routingui.RoutingConfig

internal typealias SmokeBrokerClientFactory = (
    Path,
    Path,
    MutableList<List<String>>,
    AtomicReference<Process?>,
    CountDownLatch,
) -> LinuxHelperSessionBrokerClient

/** Installed-package smoke for runtime dispatch, failed-start completion, and diagnostic redaction. */
internal object DesktopLinuxPackageSmoke {
    fun run(
        installedPackageSmoke: Boolean = false,
        installedHelperSmoke: (DesktopLogStore) -> Unit = ::runInstalledHelperSessionSmoke,
    ) {
        System.out.println("OZERO_LINUX_PACKAGE_SMOKE_PHASE=started")
        System.out.flush()
        check(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux package smoke is available only on Linux"
        }
        runBlocking {
            withContext(Dispatchers.Main) { Unit }
            System.out.println("OZERO_LINUX_PACKAGE_SMOKE_PHASE=main-dispatcher-ready")
            System.out.flush()
            DesktopWarpPackageSmoke.verifyGeneratedIpv4OnlyProfile(linux = true)
            val directory = Files.createTempDirectory("ozero-package-smoke-")
            val store = DesktopLogStore(directory.resolve("desktop.log"))
            val failure = IllegalStateException("token=package-smoke-secret")
            val routingStore = DesktopRoutingPolicyStore(directory.resolve("routing.json"))
            routingStore.saveConfig(RoutingConfig())
            val runtime = DesktopPolicyRuntime(routingStore)
            withPackageCleanup(runtime::close, { directory.toFile().deleteRecursively() }) {
                try {
                    val outcome = runtime.startTargets(
                        targets = emptyList(),
                        bypassLan = false,
                        targetFactories = listOf(PolicyTunTargetFactory("package-smoke") { throw failure }),
                        activeEngineId = "package-smoke",
                    ).get(5, TimeUnit.SECONDS)
                    val failed = LinuxStartupDiagnostics.verifyOutcome(outcome, failure)
                    withContext(Dispatchers.Main) {
                        LinuxStartupDiagnostics.verifySnapshot(runtime.snapshot())
                    }

                    DesktopApplicationExceptionLogging.record(
                        store,
                        "Unhandled desktop runtime failure: ${failed.message}",
                        failure,
                    )
                    LinuxStartupDiagnostics.verifyJournal(store.readRecent())

                    if (installedPackageSmoke) {
                        System.out.println("OZERO_LINUX_PACKAGE_SMOKE_PHASE=installed-helper-started")
                        System.out.flush()
                        installedHelperSmoke(store)
                        System.out.println("OZERO_LINUX_PACKAGE_SMOKE_PHASE=installed-helper-complete")
                        System.out.flush()
                    }
                } catch (failure: Throwable) {
                    val logEntries = runCatching { store.readRecent() }.getOrDefault(emptyList())
                    System.out.println("OZERO_LINUX_PACKAGE_SMOKE_FAILURE: ${failureDiagnostic(failure, logEntries)}")
                    throw failure
                }
            }
        }
        println("OZERO_LINUX_PACKAGE_SMOKE_OK")
        System.out.flush()
        System.out.println("OZERO_LINUX_PACKAGE_SMOKE_PHASE=complete")
        System.out.flush()
    }

    internal suspend fun withPackageCleanup(
        closeRuntime: () -> Unit,
        deleteDirectory: () -> Boolean,
        exercise: suspend () -> Unit,
    ) {
        val failure = runCatching { exercise() }.exceptionOrNull()
        withSmokeCleanup(
            closeRuntime,
            { check(deleteDirectory()) { "Could not remove temporary package smoke directory" } },
        ) {
            if (failure != null) throw failure
        }
    }

    internal fun failureDiagnostic(failure: Throwable, logEntries: List<String>): String {
        val trace = StringWriter().also { writer -> failure.printStackTrace(PrintWriter(writer)) }.toString()
        val details = buildString {
            append(failure.javaClass.name)
            failure.message?.let { append(": ").append(it) }
            failure.cause?.let { cause ->
                append("\nCaused by: ").append(cause.javaClass.name)
                cause.message?.let { append(": ").append(it.take(512)) }
            }
            failure.suppressed.take(8).forEach { suppressed ->
                append("\nSuppressed: ").append(suppressed.javaClass.name)
                suppressed.message?.let { append(": ").append(it.take(512)) }
            }
            if (logEntries.isNotEmpty()) append("\n").append(logEntries.takeLast(48).joinToString("\n"))
            append("\n").append(trace)
        }
        return DesktopLogStore.sanitizeForDisplay(details).take(6_000)
    }

    internal fun hasRouteValidationDiagnostic(logEntries: List<String>): Boolean =
        logEntries.any { it.contains("Route plan schema is invalid") } &&
            logEntries.any { it.contains("validate_routes_request") }

    internal fun hasInstalledHelperRequestDiagnostic(logEntries: List<String>): Boolean =
        logEntries.any { INSTALLED_HELPER_REQUEST_DIAGNOSTIC.containsMatchIn(it) }

    internal fun hasInstalledHelperRequestStackDiagnostic(logEntries: List<String>): Boolean =
        hasInstalledHelperRequestDiagnostic(logEntries) &&
            logEntries.any { it.contains("validate_session_start_payload") }

    internal interface InstalledHelperSmokeDriver : AutoCloseable {
        fun stop(leaseId: String)
        fun verifyUnknownStopDidNotLaunch()
        fun start(leaseId: String, payload: JSONObject, timeoutMillis: Long = 15_000): LinuxHelperSessionLease
        fun cancelPendingSmokeStart(uid: Long): Boolean
        fun verifySingleProductionLaunch(helperPath: Path)
        fun startInvalidRequest(leaseId: String): Throwable?
        fun startInvalidRoutesRequest()
        fun verifyAuthorizationCleanup(uid: Long)
        fun verifyPkexecCancellation(helperPath: Path, uid: Long)
    }

    internal fun runInstalledHelperSessionSmoke(
        store: DesktopLogStore,
        driver: InstalledHelperSmokeDriver,
        uid: Long,
        helperPath: Path,
        warpReadinessSmoke: (DesktopLogStore) -> Unit = ::verifyWarpBrokerReadinessTimeoutFinishesConnect,
    ) {
        reportPhase("installed-helper-client-ready")
        driver.use {
            val unknownLeaseId = newLeaseId()
            driver.stop(unknownLeaseId)
            driver.stop(unknownLeaseId)
            driver.verifyUnknownStopDidNotLaunch()

            val first = driver.start(newLeaseId(), byeDpiRequest(uid))
            try {
                val second = driver.start(newLeaseId(), byeDpiRequest(uid))
                try {
                    val firstPid = requireLiveByeDpiLease(first)
                    check(requireLiveByeDpiLease(second) != firstPid)
                    first.stop()
                    driver.stop(first.leaseId)
                    second.stop()
                } finally {
                    second.ready.token?.fill(0)
                }
            } finally {
                first.ready.token?.fill(0)
            }
            reportPhase("installed-helper-leases-cleaned")

            check(driver.cancelPendingSmokeStart(uid)) {
                "Installed helper did not accept cancellation of a pending ByeDPI lease"
            }
            reportPhase("installed-helper-cancel-complete")
            driver.verifySingleProductionLaunch(helperPath)

            val rejectedLeaseId = newLeaseId()
            val rejectedStartFailure = driver.startInvalidRequest(rejectedLeaseId)
            check(rejectedStartFailure != null) {
                "Installed helper accepted an invalid engine start request"
            }
            driver.stop(rejectedLeaseId)
            driver.stop(rejectedLeaseId)
            driver.verifySingleProductionLaunch(helperPath)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            var logEntries = store.readRecent()
            while (System.nanoTime() < deadline && !hasInstalledHelperRequestStackDiagnostic(logEntries)) {
                Thread.sleep(25)
                logEntries = store.readRecent()
            }
            check(hasInstalledHelperRequestDiagnostic(logEntries)) {
                "Installed helper rejection details and request ID were not persisted"
            }
            check(logEntries.any { it.contains("validate_session_start_payload") }) {
                "Installed helper diagnostic stack was not persisted"
            }
            check(logEntries.none { it.contains("PKEXEC_UID=$uid") }) {
                "Helper diagnostics exposed the smoke caller identity"
            }
            reportPhase("installed-helper-invalid-request-logged")

            driver.startInvalidRoutesRequest()
            val routeValidationDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            logEntries = store.readRecent()
            while (System.nanoTime() < routeValidationDeadline && !hasRouteValidationDiagnostic(logEntries)) {
                Thread.sleep(25)
                logEntries = store.readRecent()
            }
            check(logEntries.any { it.contains("Route plan schema is invalid") }) {
                "Installed helper did not dispatch routes requests through production validation"
            }
            check(logEntries.any { it.contains("validate_routes_request") }) {
                "Installed helper route validation stack was not persisted"
            }
            reportPhase("installed-helper-route-validation-logged")
            driver.verifyAuthorizationCleanup(uid)
            driver.verifyPkexecCancellation(helperPath, uid)
            reportPhase("installed-pkexec-cancellation-cleanup-complete")
        }
        warpReadinessSmoke(store)
    }

    private fun runInstalledHelperSessionSmoke(store: DesktopLogStore) {
        val helperPath = "/usr/libexec/ozero/ozero-net-helper"
        check(Files.isExecutable(java.nio.file.Path.of(helperPath))) {
            "Installed Linux network helper is unavailable"
        }
        val uid = currentLinuxUid()
        val launches = AtomicInteger()
        val brokerCommands = mutableListOf<List<String>>()
        val client = LinuxHelperSessionBroker.createClient(
            helperPath = Path.of(helperPath),
            processLauncher = { command ->
                launches.incrementAndGet()
                brokerCommands += command
                ProcessBuilder("sudo", "-n", "env", "PKEXEC_UID=$uid", helperPath, "session").start()
            },
            startupTimeoutMillis = 15_000,
            defaultRequestTimeoutMillis = 15_000,
            shutdownTimeoutMillis = 15_000,
            diagnosticLogger = { message, failure ->
                DesktopConnectionDiagnostics.recordFailure(store, "Linux helper broker", message, failure)
            },
        )
        val driver = object : InstalledHelperSmokeDriver {
            override fun stop(leaseId: String) = client.stop(leaseId)
            override fun verifyUnknownStopDidNotLaunch() {
                BrokerSmokeChecks.verifyNoLaunch(launches.get(), brokerCommands)
            }
            override fun start(leaseId: String, payload: JSONObject, timeoutMillis: Long) =
                client.start(leaseId, payload, timeoutMillis)
            override fun cancelPendingSmokeStart(uid: Long) =
                this@DesktopLinuxPackageSmoke.cancelPendingSmokeStart(client, uid)
            override fun verifySingleProductionLaunch(helperPath: Path) {
                BrokerSmokeChecks.verifySingleLaunch(launches.get(), brokerCommands, helperPath)
            }
            override fun startInvalidRequest(leaseId: String) = runCatching {
                client.start(leaseId, JSONObject().put("version", 1).put("mode", "invalid"), 5_000)
            }.exceptionOrNull()
            override fun startInvalidRoutesRequest() {
                runCatching { client.start(newLeaseId(), JSONObject().put("version", 1).put("mode", "routes"), 5_000) }
            }
            override fun verifyAuthorizationCleanup(uid: Long) {
                verifyAuthorizationDeniedStopDoesNotRelaunchHelper(uid)
                reportPhase("authorization-denial-cleanup-complete")
                verifyAuthorizationTimeoutStopDoesNotRelaunchHelper(uid)
                reportPhase("authorization-timeout-cleanup-complete")
                verifyAuthorizationCancellationBeforeReadinessDoesNotRelaunchHelper(uid)
                reportPhase("authorization-cancellation-cleanup-complete")
            }
            override fun verifyPkexecCancellation(helperPath: Path, uid: Long) =
                verifyInstalledPkexecCommandCancellationDoesNotRelaunchHelper(helperPath, uid)
            override fun close() = client.close()
        }
        runInstalledHelperSessionSmoke(store, driver, uid, Path.of(helperPath))
    }

    internal fun verifyWarpBrokerReadinessTimeoutFinishesConnect(
        store: DesktopLogStore,
        brokerClientFactory: (
            Path,
            (List<String>) -> Process,
            (String, Throwable) -> Unit,
        ) -> LinuxHelperSessionBrokerClient = ::createWarpReadinessTimeoutBrokerClient,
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
            val profileIni = """
                [Interface]
                PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                Address = 10.64.0.2/32
                DNS = 1.1.1.1

                [Peer]
                PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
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

    private fun createWarpReadinessTimeoutBrokerClient(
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

    internal fun verifyAuthorizationDeniedStopDoesNotRelaunchHelper(
        uid: Long,
        launch: () -> Process = { ProcessBuilder("/bin/sh", "-c", "exit 126").start() },
    ) = verifyFailedAuthorization(uid, "Authorization denial", 2_000, 2_000, launch)

    internal fun verifyAuthorizationTimeoutStopDoesNotRelaunchHelper(uid: Long) =
        verifyFailedAuthorization(uid, "Authorization timeout", 100, 1_000) {
            ProcessBuilder("/bin/sh", "-c", "exec sleep 30").start()
        }

    private fun verifyFailedAuthorization(
        uid: Long,
        scenario: String,
        startupTimeoutMillis: Long,
        requestTimeoutMillis: Long,
        launch: () -> Process,
    ) {
        val launches = AtomicInteger()
        LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches.incrementAndGet()
                launch()
            },
            expectedUid = { uid },
            authorizationTimeoutMillis = startupTimeoutMillis,
            startupTimeoutMillis = startupTimeoutMillis,
            defaultRequestTimeoutMillis = requestTimeoutMillis,
            shutdownTimeoutMillis = requestTimeoutMillis,
        ).use { client ->
            val leaseId = newLeaseId()
            val failure = startCancellationProbe(client, leaseId, uid, requestTimeoutMillis).exceptionOrNull()
            check(failure is LinuxHelperBrokerException && failure.helperDidNotRun && failure.discardBroker) {
                "$scenario was not recognized as a helper that never ran"
            }
            repeat(2) { client.stop(leaseId) }
            check(launches.get() == 1) { "$scenario cleanup relaunched the privileged helper" }
        }
    }

    internal fun verifyAuthorizationCancellationBeforeReadinessDoesNotRelaunchHelper(uid: Long) {
        val launches = AtomicInteger()
        verifyPendingAuthorizationCancellation(
            uid,
            createClient = { process, launched ->
                LinuxHelperSessionBrokerClient(
                    launchBroker = {
                        launches.incrementAndGet()
                        ProcessBuilder("/bin/sh", "-c", "exec sleep 30").start().also {
                            process.set(it)
                            launched.countDown()
                        }
                    },
                    expectedUid = { uid },
                    startupTimeoutMillis = 10_000,
                    defaultRequestTimeoutMillis = 1_000,
                    shutdownTimeoutMillis = 1_000,
                )
            },
        ) {
            check(launches.get() == 1) { "Expected a single authorization broker launch" }
        }
    }

    internal fun verifyInstalledPkexecCommandCancellationDoesNotRelaunchHelper(
        helperPath: Path,
        uid: Long,
        launch: (ProcessBuilder) -> Process = { it.start() },
        clientFactory: SmokeBrokerClientFactory? = null,
    ) {
        fun runPrivilegedSmokeCommand(command: List<String>): String {
            val process = launch(ProcessBuilder(command).redirectErrorStream(true))
            check(process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                "Privileged package smoke command timed out: ${command.firstOrNull()}"
            }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            check(process.exitValue() == 0) {
                "Privileged package smoke command failed: ${command.firstOrNull()}: ${output.take(500)}"
            }
            return output
        }

        val sourceDirectory = Files.createTempDirectory("ozero-pkexec-smoke-")
        val sourceExecutable = sourceDirectory.resolve("pkexec")
        var helperDirectory: Path? = null
        withSmokeCleanup(
            {
                helperDirectory?.let { directory ->
                    runPrivilegedSmokeCommand(listOf("sudo", "-n", "rm", "-rf", "--", directory.toString()))
                }
            },
            { check(sourceDirectory.toFile().deleteRecursively()) { "Local pkexec smoke cleanup failed" } },
        ) {
            val createdHelperDirectory = Path.of(
                runPrivilegedSmokeCommand(
                    listOf("sudo", "-n", "mktemp", "-d", "--", "/tmp/ozero-pkexec-smoke.XXXXXX"),
                ).trim(),
            )
            check(
                createdHelperDirectory.parent == Path.of("/tmp") &&
                    createdHelperDirectory.fileName.toString().matches(Regex("ozero-pkexec-smoke[.][a-zA-Z0-9]+"))
            ) {
                "The privileged pkexec smoke directory was outside its temporary location"
            }
            helperDirectory = createdHelperDirectory
            val trustedFakePkexec = createdHelperDirectory.resolve("pkexec")
            Files.writeString(sourceExecutable, "#!/bin/sh\nexec /bin/sleep 30\n")
            runPrivilegedSmokeCommand(
                listOf(
                    "sudo",
                    "-n",
                    "install",
                    "-o",
                    "root",
                    "-g",
                    "root",
                    "-m",
                    "0755",
                    sourceExecutable.toString(),
                    trustedFakePkexec.toString(),
                ),
            )
            runPrivilegedSmokeCommand(listOf("sudo", "-n", "chmod", "0755", createdHelperDirectory.toString()))
            verifyPkexecCommandCancellationWithClientFactory(
                pkexecPath = trustedFakePkexec,
                clientFactory = clientFactory,
                helperPath = helperPath,
                uid = uid,
            )
        }
    }

    internal fun verifyPkexecCommandCancellationWithClientFactory(
        pkexecPath: Path,
        helperPath: Path,
        uid: Long,
        clientFactory: SmokeBrokerClientFactory? = null,
    ) {
        val commands = mutableListOf<List<String>>()
        verifyPendingAuthorizationCancellation(
            uid,
            createClient = { process, launched ->
                clientFactory?.invoke(pkexecPath, helperPath, commands, process, launched)
                    ?: LinuxHelperSessionBroker.createClient(
                        pkexecPath = pkexecPath,
                        helperPath = helperPath,
                        startupTimeoutMillis = 10_000,
                        defaultRequestTimeoutMillis = 1_000,
                        shutdownTimeoutMillis = 1_000,
                        processLauncher = { command ->
                            commands += command
                            ProcessBuilder(command).start().also {
                                process.set(it)
                                launched.countDown()
                            }
                        },
                    )
            },
        ) {
            check(commands.singleOrNull() == listOf(pkexecPath.toString(), helperPath.toString(), "session")) {
                "The installed broker did not launch pkexec with the installed helper session command"
            }
        }
    }

    private fun verifyPendingAuthorizationCancellation(
        uid: Long,
        createClient: (AtomicReference<Process?>, CountDownLatch) -> LinuxHelperSessionBrokerClient,
        verifyLaunch: () -> Unit,
    ) {
        val process = AtomicReference<Process?>()
        val launched = CountDownLatch(1)
        val startFailure = AtomicReference<Throwable?>()
        var client: LinuxHelperSessionBrokerClient? = null
        var start: Thread? = null
        withSmokeCleanup(
            { process.get()?.destroyForcibly() },
            { client?.close() },
            { start?.join(1_000) },
        ) {
            val broker = createClient(process, launched)
            client = broker
            val leaseId = newLeaseId()
            val worker = Thread {
                startCancellationProbe(broker, leaseId, uid, 1_000).onFailure(startFailure::set)
            }
            start = worker
            worker.isDaemon = true
            worker.start()
            check(launched.await(2, TimeUnit.SECONDS)) { "The authorization command was not launched" }
            verifyLaunch()
            check(broker.cancelPendingStartsAsync(setOf("byedpi"), 1_000)) {
                "Cancellation did not find the broker waiting for readiness"
            }
            worker.join(2_000)
            check(!worker.isAlive) { "Cancelling authorization did not finish the connecting operation" }
            BrokerSmokeChecks.verifyCancellation(startFailure.get(), process.get())
            repeat(2) { broker.stop(leaseId) }
            verifyLaunch()
        }
    }

    private fun startCancellationProbe(
        client: LinuxHelperSessionBrokerClient,
        leaseId: String,
        uid: Long,
        timeoutMillis: Long,
    ): Result<LinuxHelperSessionLease> = runCatching {
        client.start(leaseId, byeDpiRequest(uid), timeoutMillis).also { it.ready.token?.fill(0) }
    }

    internal fun cancelPendingSmokeStart(client: LinuxHelperSessionBrokerClient, uid: Long): Boolean {
        repeat(3) {
            if (cancelPendingSmokeStartRound(client, uid)) return true
        }
        return false
    }

    private fun cancelPendingSmokeStartRound(client: LinuxHelperSessionBrokerClient, uid: Long): Boolean {
        val count = 12
        val executor = Executors.newFixedThreadPool(count)
        val ready = CountDownLatch(count)
        val gate = CountDownLatch(1)
        val starts = (0 until count).map {
            executor.submit<Result<LinuxHelperSessionLease>> {
                ready.countDown()
                gate.await()
                startCancellationProbe(client, newLeaseId(), uid, 15_000)
            }
        }
        try {
            check(ready.await(5, TimeUnit.SECONDS)) { "Helper smoke workers did not become ready" }
            gate.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            var cancelled = false
            while (!cancelled && starts.any { !it.isDone } && System.nanoTime() < deadline) {
                cancelled = client.cancelPendingStarts(setOf("byedpi"), 15_000)
                if (!cancelled) Thread.sleep(2)
            }
            starts.forEach { future ->
                val outcome = future.get(20, TimeUnit.SECONDS)
                outcome.getOrNull()?.stop()
            }
            return cancelled
        } finally {
            gate.countDown()
            executor.shutdownNow()
        }
    }

    private fun requireLiveByeDpiLease(lease: LinuxHelperSessionLease): Long {
        val pid = checkNotNull(lease.ready.pid)
        check(pid > 0 && lease.ready.ready == "READY $pid" && !lease.exitSignal.isDone)
        check(lease.ready.port == null && lease.ready.token == null)
        return pid
    }

    private fun byeDpiRequest(uid: Long): JSONObject {
        require(uid > 0)
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        return JSONObject(LinuxByeDpiProcessLauncher.serializeRequest(port, emptyList()))
    }

    private fun newLeaseId(): String = UUID.randomUUID().toString()

    private fun reportPhase(phase: String) {
        System.out.println("OZERO_LINUX_PACKAGE_SMOKE_PHASE=$phase")
        System.out.flush()
    }

    private val INSTALLED_HELPER_REQUEST_DIAGNOSTIC = Regex(
        "Remote helper request(?: mode=[a-z0-9-]+)? " +
            "requestId=[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12} " +
            "failed: HelperError: Request mode is unsupported",
    )
}

internal object WarpReadinessDiagnostics {
    fun awaitState(
        snapshot: () -> DesktopWarpConnection.Snapshot,
        expected: DesktopWarpConnection.State,
        nanoTime: () -> Long = System::nanoTime,
    ): DesktopWarpConnection.Snapshot {
        val deadline = nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (nanoTime() < deadline) {
            val current = snapshot()
            if (!current.operationPending && current.state == expected) return current
            Thread.sleep(10)
        }
        error("The installed WARP connection did not finish its expected state transition")
    }

    fun verifyBrokerExit(process: Process?) {
        check(process?.waitFor(2, TimeUnit.SECONDS) == true) {
            "The timed-out broker process remained alive after the WARP startup adapter failed"
        }
    }

    fun cleanup(
        originalFailure: Throwable?,
        stop: () -> Boolean,
        client: AutoCloseable,
        brokerScope: AutoCloseable,
    ) {
        val failures = mutableListOf<Throwable>()
        runCatching {
            check(stop()) { "The WARP timeout smoke connection did not close" }
        }.onFailure(failures::add)
        runCatching { client.close() }.onFailure(failures::add)
        runCatching { brokerScope.close() }.onFailure(failures::add)
        finishReadinessCleanup(originalFailure, failures)
    }

    fun verifyReadinessFailure(failedSnapshot: DesktopWarpConnection.Snapshot) {
        check(failedSnapshot.errorMessage.orEmpty().isNotBlank()) {
            "The WARP connection did not retain a safe error after the broker readiness timeout"
        }
        check(!failedSnapshot.errorMessage.orEmpty().contains("Request dismissed", ignoreCase = true)) {
            "The WARP UI exposed an internal dismissed-authorization message"
        }
        check(failedSnapshot.diagnosticFailure?.message.orEmpty().contains("readiness timed out")) {
            val failure = failedSnapshot.diagnosticFailure
            "The WARP connection did not retain the broker readiness failure " +
                "(actual=${failure?.javaClass?.name}: ${failure?.message}; " +
                "cause=${failure?.cause?.javaClass?.name}: ${failure?.cause?.message}; " +
                "root=${failure?.cause?.cause?.javaClass?.name}: ${failure?.cause?.cause?.message})"
        }
        check(failedSnapshot.diagnosticFailure?.cause?.cause is TimeoutException) {
            "The WARP startup adapter did not preserve the broker readiness timeout cause"
        }
    }

    fun verifyReadinessLog(log: String) {
        check(log.contains("Linux helper session broker readiness timed out")) {
            "The precise broker timeout was not written to the diagnostics journal"
        }
        check(
            log.contains("java.util.concurrent.TimeoutException") &&
                log.contains("LinuxHelperSessionBrokerClient.ensureReady"),
        ) {
            "The broker timeout cause and stack trace were not written to the diagnostics journal"
        }
        check(!log.contains("Request dismissed", ignoreCase = true)) {
            "A redundant authorization request was logged after the broker timeout"
        }
    }

    fun finishReadinessCleanup(originalFailure: Throwable?, cleanupFailures: List<Throwable>) {
        if (originalFailure != null) {
            cleanupFailures.forEach { cleanupFailure ->
                if (cleanupFailure !== originalFailure) originalFailure.addSuppressed(cleanupFailure)
            }
        } else if (cleanupFailures.isNotEmpty()) {
            val cleanupFailure = IllegalStateException(
                "The WARP timeout smoke cleanup failed",
                cleanupFailures.first(),
            )
            cleanupFailures.drop(1).forEach(cleanupFailure::addSuppressed)
            throw cleanupFailure
        }
    }
}

internal object LinuxStartupDiagnostics {
    fun verifyOutcome(
        outcome: DesktopProxyConnection.StartOutcome,
        expected: Throwable,
    ): DesktopProxyConnection.StartOutcome.Failed {
        check(outcome is DesktopProxyConnection.StartOutcome.Failed)
        check(outcome.cleanupComplete) { "Failed startup left an active cleanup lease" }
        check(outcome.failure === expected) { "Failed startup lost the original diagnostic failure" }
        return outcome
    }

    fun verifySnapshot(snapshot: DesktopProxyConnection.Snapshot) {
        check(snapshot.state == ru.ozero.desktop.vpn.core.DesktopVpnController.State.STOPPED) {
            "Failed startup did not return to STOPPED"
        }
        check(!snapshot.operationPending) {
            "Connect remained pending after a failed startup"
        }
        check(!snapshot.errorMessage.isNullOrBlank()) {
            "Failed startup did not retain an error for the UI"
        }
        check(!snapshot.errorMessage.orEmpty().contains("package-smoke-secret")) {
            "Failed startup exposed a secret in the UI error"
        }
    }

    fun verifyJournal(entries: List<String>) {
        check(entries.any { it.contains("Unhandled desktop runtime failure:") }) {
            "Central diagnostics did not retain the runtime failure reason"
        }
        check(entries.any { it.contains("failure: java.lang.IllegalStateException") })
        check(entries.any { it.contains("at ru.ozero.desktop.DesktopLinuxPackageSmoke") })
        check(entries.none { it.contains("package-smoke-secret") })
    }
}

internal object BrokerSmokeChecks {
    fun verifyNoLaunch(count: Int, commands: List<List<String>>) {
        check(count == 0) { "Stopping an unknown lease launched the privileged helper" }
        check(commands.isEmpty()) { "Stopping an unknown lease invoked the production broker launcher" }
    }

    fun verifySingleLaunch(count: Int, commands: List<List<String>>, helper: Path) {
        check(count == 1) { "Expected one helper broker launch, got $count" }
        check(helper == Path.of("/usr/libexec/ozero/ozero-net-helper")) { "Unexpected installed helper path" }
        check(commands.singleOrNull() == listOf("/usr/libexec/ozero/ozero-auth-agent")) {
            "The production broker factory did not build the exact installed authentication agent command"
        }
    }

    fun verifyCancellation(failure: Throwable?, process: Process?) {
        check(failure is LinuxHelperBrokerException && failure.helperDidNotRun && failure.discardBroker) {
            "A cancelled authorization was not classified as an uncreated helper lease"
        }
        check(process != null && process.waitFor(2, TimeUnit.SECONDS)) {
            "The cancelled authorization broker did not terminate"
        }
    }
}
