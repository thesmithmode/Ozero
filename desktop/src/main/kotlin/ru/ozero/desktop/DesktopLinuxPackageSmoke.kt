package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease

/** Installed-package smoke for runtime dispatch, failed-start completion, and diagnostic redaction. */
internal object DesktopLinuxPackageSmoke {
    fun run(
        installedPackageSmoke: Boolean = false,
        installedHelperSmoke: (DesktopLogStore) -> Unit = ::runInstalledHelperSessionSmoke,
    ) {
        check(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux package smoke is available only on Linux"
        }
        runBlocking {
            withContext(Dispatchers.Main) { Unit }
            DesktopWarpPackageSmoke.verifyGeneratedIpv4OnlyProfile(linux = true)
            val directory = Files.createTempDirectory("ozero-package-smoke-")
            val failure = IllegalStateException("token=package-smoke-secret")
            val runtime = DesktopPolicyRuntime(DesktopRoutingPolicyStore(directory.resolve("routing.json")))
            try {
                val outcome = runtime.startTargets(
                    targets = emptyList(),
                    bypassLan = false,
                    targetFactories = listOf(PolicyTunTargetFactory("package-smoke") { throw failure }),
                    activeEngineId = "package-smoke",
                ).get(5, TimeUnit.SECONDS)
                check(outcome is DesktopProxyConnection.StartOutcome.Failed)
                val startupFailure = requireNotNull(outcome.failure)
                check(startupFailure === failure)
                withContext(Dispatchers.Main) {
                    val snapshot = runtime.snapshot()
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

                val store = DesktopLogStore(directory.resolve("desktop.log"))
                DesktopApplicationExceptionLogging.record(
                    store,
                    "Unhandled desktop runtime failure: ${outcome.message}",
                    startupFailure,
                )
                val entries = store.readRecent()
                check(entries.any { it.contains("Unhandled desktop runtime failure:") }) {
                    "Central diagnostics did not retain the runtime failure reason"
                }
                check(entries.any { it.contains("failure: java.lang.IllegalStateException") })
                check(entries.any { it.contains("at ru.ozero.desktop.DesktopLinuxPackageSmoke") })
                check(entries.none { it.contains("package-smoke-secret") })

                if (installedPackageSmoke) installedHelperSmoke(store)
            } finally {
                runtime.close()
                directory.toFile().deleteRecursively()
            }
        }
        println("OZERO_LINUX_PACKAGE_SMOKE_OK")
    }

    private fun runInstalledHelperSessionSmoke(store: DesktopLogStore) {
        val helperPath = "/usr/libexec/ozero/ozero-net-helper"
        check(Files.isExecutable(java.nio.file.Path.of(helperPath))) {
            "Installed Linux network helper is unavailable"
        }
        val uid = (Files.getAttribute(java.nio.file.Path.of(System.getProperty("user.home")), "unix:uid") as Number)
            .toLong()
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
        try {
            val unknownLeaseId = newLeaseId()
            client.stop(unknownLeaseId)
            client.stop(unknownLeaseId)
            check(launches.get() == 0) {
                "Repeated Stop for a lease that was never acquired launched the privileged helper"
            }
            check(brokerCommands.isEmpty()) {
                "Stopping an unknown lease invoked the production broker launcher"
            }

            val first = client.start(newLeaseId(), tgwssRequest(uid))
            val second = client.start(newLeaseId(), tgwssRequest(uid))
            check(first.ready.port in 1..65_535 && first.ready.token?.size == 32)
            check(second.ready.port in 1..65_535 && second.ready.token?.size == 32)
            first.ready.token?.fill(0)
            second.ready.token?.fill(0)
            first.stop()
            client.stop(first.leaseId)
            second.stop()

            check(cancelPendingSmokeStart(client, uid)) {
                "Installed helper did not accept cancellation of a pending TGWSS lease"
            }
            check(launches.get() == 1) { "Network operations launched more than one helper broker" }
            check(brokerCommands.singleOrNull() == listOf("/usr/bin/pkexec", helperPath, "session")) {
                "The production broker factory did not build the exact installed pkexec session command"
            }

            val rejectedLeaseId = newLeaseId()
            val rejectedStartFailure = runCatching {
                client.start(rejectedLeaseId, JSONObject().put("version", 1).put("mode", "invalid"), 5_000)
            }.exceptionOrNull()
            check(rejectedStartFailure != null) {
                "Installed helper accepted an invalid engine start request"
            }
            client.stop(rejectedLeaseId)
            client.stop(rejectedLeaseId)
            check(launches.get() == 1) {
                "A failed installed-helper start or repeated stop launched another privileged helper"
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            var logEntries = store.readRecent()
            while (System.nanoTime() < deadline &&
                logEntries.none {
                    it.contains("Remote helper request failed: HelperError")
                }
            ) {
                Thread.sleep(25)
                logEntries = store.readRecent()
            }
            check(logEntries.any { it.contains("Remote helper request failed: HelperError") }) {
                "Installed helper diagnostic details were not persisted"
            }
            check(logEntries.any { it.contains("validate_session_start_payload") }) {
                "Installed helper diagnostic stack was not persisted"
            }
            check(logEntries.none { it.contains("PKEXEC_UID=$uid") }) {
                "Helper diagnostics exposed the smoke caller identity"
            }

            runCatching {
                client.start(
                    newLeaseId(),
                    JSONObject().put("version", 1).put("mode", "routes"),
                    5_000,
                )
            }
            val routeValidationDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            logEntries = store.readRecent()
            while (System.nanoTime() < routeValidationDeadline &&
                logEntries.none {
                    it.contains("Route plan schema is invalid")
                }
            ) {
                Thread.sleep(25)
                logEntries = store.readRecent()
            }
            check(logEntries.any { it.contains("Route plan schema is invalid") }) {
                "Installed helper did not dispatch routes requests through production validation"
            }
            check(logEntries.any { it.contains("validate_routes_request") }) {
                "Installed helper route validation stack was not persisted"
            }
            verifyAuthorizationDeniedStopDoesNotRelaunchHelper(uid)
            verifyAuthorizationTimeoutStopDoesNotRelaunchHelper(uid)
            verifyAuthorizationCancellationBeforeReadinessDoesNotRelaunchHelper(uid)
            verifyInstalledPkexecCommandCancellationDoesNotRelaunchHelper(Path.of(helperPath), uid)
        } finally {
            client.close()
        }
    }

    internal fun verifyAuthorizationDeniedStopDoesNotRelaunchHelper(uid: Long) {
        val launches = AtomicInteger()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches.incrementAndGet()
                ProcessBuilder("/bin/sh", "-c", "exit 126").start()
            },
            expectedUid = { uid },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
        )
        try {
            val leaseId = newLeaseId()
            val failure = runCatching {
                client.start(leaseId, tgwssRequest(uid), 2_000)
            }.exceptionOrNull()
            check(failure is LinuxHelperBrokerException && failure.helperDidNotRun) {
                "Authorization denial was not recognized as a helper that never ran"
            }

            client.stop(leaseId)
            client.stop(leaseId)
            check(launches.get() == 1) {
                "Stopping an authorization-denied start relaunched the privileged helper"
            }
        } finally {
            client.close()
        }
    }

    internal fun verifyAuthorizationTimeoutStopDoesNotRelaunchHelper(uid: Long) {
        val launches = AtomicInteger()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches.incrementAndGet()
                ProcessBuilder("/bin/sh", "-c", "exec sleep 30").start()
            },
            expectedUid = { uid },
            startupTimeoutMillis = 100,
            defaultRequestTimeoutMillis = 1_000,
            shutdownTimeoutMillis = 1_000,
        )
        try {
            val leaseId = newLeaseId()
            val failure = runCatching {
                client.start(leaseId, tgwssRequest(uid), 1_000)
            }.exceptionOrNull()
            check(failure is LinuxHelperBrokerException && failure.helperDidNotRun) {
                "A broker readiness timeout was not recognized as a lease that never started"
            }

            client.stop(leaseId)
            check(launches.get() == 1) {
                "Stopping a broker readiness timeout relaunched the privileged helper"
            }
        } finally {
            runCatching { client.close() }
        }
    }

    internal fun verifyAuthorizationCancellationBeforeReadinessDoesNotRelaunchHelper(uid: Long) {
        val launches = AtomicInteger()
        val launchStarted = CountDownLatch(1)
        val process = AtomicReference<Process?>()
        val startFailure = AtomicReference<Throwable?>()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches.incrementAndGet()
                ProcessBuilder("/bin/sh", "-c", "exec sleep 30").start().also {
                    process.set(it)
                    launchStarted.countDown()
                }
            },
            expectedUid = { uid },
            startupTimeoutMillis = 10_000,
            defaultRequestTimeoutMillis = 1_000,
            shutdownTimeoutMillis = 1_000,
        )
        val leaseId = newLeaseId()
        val start = Thread {
            runCatching { client.start(leaseId, tgwssRequest(uid), 1_000) }
                .onFailure(startFailure::set)
        }.apply {
            isDaemon = true
            start()
        }
        try {
            check(launchStarted.await(2, TimeUnit.SECONDS)) { "The pending authorization broker was not launched" }
            check(client.cancelPendingStartsAsync(setOf("tgwss-underlay"), 1_000)) {
                "Cancellation did not find the broker waiting for readiness"
            }
            start.join(2_000)
            check(!start.isAlive) { "Cancelling authorization did not finish the connecting operation" }
            check(startFailure.get() is LinuxHelperBrokerException) {
                "Cancelling authorization did not return a broker failure to the pending start"
            }
            val failure = startFailure.get() as LinuxHelperBrokerException
            check(failure.helperDidNotRun && failure.discardBroker) {
                "A cancelled authorization was not classified as an uncreated helper lease"
            }
            check(process.get()?.waitFor(2, TimeUnit.SECONDS) == true) {
                "The cancelled authorization broker remained alive"
            }

            client.stop(leaseId)
            client.stop(leaseId)
            check(launches.get() == 1) {
                "Stopping a cancelled authorization relaunched the privileged helper"
            }
        } finally {
            process.get()?.destroyForcibly()
            runCatching { client.close() }
            start.join(1_000)
        }
    }

    internal fun verifyInstalledPkexecCommandCancellationDoesNotRelaunchHelper(helperPath: Path, uid: Long) {
        val sourceDirectory = Files.createTempDirectory("ozero-pkexec-smoke-")
        val sourceExecutable = sourceDirectory.resolve("pkexec")
        val commands = mutableListOf<List<String>>()
        val process = AtomicReference<Process?>()
        val brokerLaunched = CountDownLatch(1)
        val startFailure = AtomicReference<Throwable?>()
        var helperDirectory: Path? = null
        var client: LinuxHelperSessionBrokerClient? = null
        var start: Thread? = null
        try {
            val createdHelperDirectory = Path.of(
                runPrivilegedSmokeCommand(
                    listOf("sudo", "-n", "mktemp", "-d", "--", "/tmp/ozero-pkexec-smoke.XXXXXX"),
                ).trim(),
            )
            check(createdHelperDirectory.toString().startsWith("/tmp/ozero-pkexec-smoke.")) {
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

            val installedClient = LinuxHelperSessionBroker.createClient(
                pkexecPath = trustedFakePkexec,
                helperPath = helperPath,
                startupTimeoutMillis = 10_000,
                defaultRequestTimeoutMillis = 1_000,
                shutdownTimeoutMillis = 1_000,
                processLauncher = { command ->
                    commands += command
                    ProcessBuilder(command).start().also {
                        process.set(it)
                        brokerLaunched.countDown()
                    }
                },
            )
            client = installedClient
            val leaseId = newLeaseId()
            val startThread = Thread {
                runCatching { installedClient.start(leaseId, tgwssRequest(uid), 1_000) }
                    .onFailure(startFailure::set)
            }.apply {
                isDaemon = true
                start()
            }
            start = startThread
            check(brokerLaunched.await(2, TimeUnit.SECONDS)) { "The installed pkexec command was not launched" }
            check(commands.singleOrNull() == listOf(trustedFakePkexec.toString(), helperPath.toString(), "session")) {
                "The installed broker did not launch pkexec with the installed helper session command"
            }
            check(installedClient.cancelPendingStartsAsync(setOf("tgwss-underlay"), 1_000)) {
                "Cancellation did not find the production pkexec command waiting for readiness"
            }
            startThread.join(2_000)
            check(!startThread.isAlive) {
                "Cancelling the installed pkexec command did not finish the connecting operation"
            }
            val failure = startFailure.get() as? LinuxHelperBrokerException
            check(failure?.helperDidNotRun == true && failure.discardBroker) {
                "The cancelled installed pkexec command was not classified as an uncreated helper lease"
            }
            check(process.get()?.waitFor(2, TimeUnit.SECONDS) == true) {
                "The fake pkexec process remained alive after cancellation"
            }
            installedClient.stop(leaseId)
            installedClient.stop(leaseId)
            check(commands.size == 1) { "Repeated Stop relaunched the installed pkexec command" }
        } finally {
            process.get()?.destroyForcibly()
            client?.let { runCatching { it.close() } }
            start?.join(1_000)
            helperDirectory?.let { directory ->
                runPrivilegedSmokeCommand(listOf("sudo", "-n", "rm", "-rf", "--", directory.toString()))
            }
            sourceDirectory.toFile().deleteRecursively()
        }
    }

    private fun runPrivilegedSmokeCommand(command: List<String>): String {
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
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

    private fun cancelPendingSmokeStart(client: LinuxHelperSessionBrokerClient, uid: Long): Boolean {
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
                runCatching { client.start(newLeaseId(), tgwssRequest(uid), 15_000) }
            }
        }
        try {
            check(ready.await(5, TimeUnit.SECONDS)) { "Helper smoke workers did not become ready" }
            gate.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            var cancelled = false
            while (!cancelled && starts.any { !it.isDone } && System.nanoTime() < deadline) {
                cancelled = client.cancelPendingStarts(setOf("tgwss-underlay"), 15_000)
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

    private fun tgwssRequest(uid: Long): JSONObject = JSONObject()
        .put("version", 1)
        .put("mode", "tgwss-underlay")
        .put("ownerUid", uid)
        .put("socketMark", 438)

    private fun newLeaseId(): String = UUID.randomUUID().toString()
}
