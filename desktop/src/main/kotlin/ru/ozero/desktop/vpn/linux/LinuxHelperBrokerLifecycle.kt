package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.startSelfParentBoundLinuxProcess

internal class LinuxHelperLeaseRecoveryRegistry {
    private val lock = Any()
    private val knownLeaseIds = linkedSetOf<String>()
    private val orphanedLeaseIds = linkedSetOf<String>()
    private val yieldingLeaseIds = linkedSetOf<String>()

    fun track(leaseId: String) = synchronized(lock) {
        knownLeaseIds += leaseId
    }

    fun brokerFailed(helperMayHaveOwnedLeases: Boolean) = synchronized(lock) {
        if (helperMayHaveOwnedLeases) orphanedLeaseIds.addAll(knownLeaseIds)
    }

    fun stopped(leaseId: String) = synchronized(lock) {
        knownLeaseIds.remove(leaseId)
        orphanedLeaseIds.remove(leaseId)
        yieldingLeaseIds.remove(leaseId)
    }

    fun yielded(leaseId: String) = synchronized(lock) {
        if (leaseId in knownLeaseIds) yieldingLeaseIds.add(leaseId) else false
    }

    fun isYielding(leaseId: String): Boolean = synchronized(lock) { leaseId in yieldingLeaseIds }

    fun stop(
        leaseId: String,
        timeoutMillis: Long,
        active: LinuxHelperSessionBrokerClient?,
        replacement: () -> LinuxHelperSessionBrokerClient,
    ) {
        require(timeoutMillis > 0)
        // A replacement's local lease map cannot confirm cleanup for the previous broker.
        val orphaned = synchronized(lock) { leaseId in orphanedLeaseIds }
        if (active == null || orphaned) {
            if (!contains(leaseId)) return
            validateLinuxHelperLeaseId(leaseId)
            replacement().stopOrphanedLease(leaseId, timeoutMillis, isYielding(leaseId))
        } else {
            active.stop(leaseId, timeoutMillis)
        }
        stopped(leaseId)
    }

    fun orphanedInCleanupOrder(): List<String> = synchronized(lock) {
        orphanedLeaseIds.toList().asReversed()
    }

    fun recoverOrphaned(recoverLease: (String) -> Unit) {
        orphanedInCleanupOrder().forEach { leaseId ->
            recoverLease(leaseId)
            stopped(leaseId)
        }
    }

    fun contains(leaseId: String): Boolean = synchronized(lock) {
        leaseId in knownLeaseIds
    }
}

/** A broker session resolves its private log path once, even when both callbacks write concurrently. */
internal class LinuxHelperBrokerLog(createStore: () -> DesktopLogStore = { DesktopLogStore() }) {
    private val store by lazy(createStore)

    fun failure(message: String, cause: Throwable) =
        DesktopConnectionDiagnostics.recordFailure(store, "Linux helper broker", message, cause)

    fun engine(level: DesktopLogStore.Level, component: String, message: String) =
        store.append(level, component, message)
}

/** Prefer the JVM's XWayland display for this child only. Never override an explicit GTK backend. */
internal fun configureAuthAgentDisplay(
    environment: MutableMap<String, String>,
    usesX11: () -> Boolean = {
        java.awt.Window.getWindows().any { it.isShowing && it.toolkit.javaClass.name == "sun.awt.X11.XToolkit" }
    },
) {
    if ("GDK_BACKEND" in environment || environment["WAYLAND_DISPLAY"].isNullOrBlank()) return
    if (!environment["DISPLAY"].isNullOrBlank() && usesX11()) {
        environment["GDK_BACKEND"] = "x11,wayland"
    }
}

internal object LinuxHelperSessionBroker {
    private const val PKEXEC = "/usr/bin/pkexec"
    private const val HELPER = "/usr/libexec/ozero/ozero-net-helper"
    private const val AUTH_AGENT = "/usr/libexec/ozero/ozero-auth-agent"

    private val lock = Any()
    private val packageSmokePermit = Semaphore(1, true)
    private val recoveryLock = Any()
    private val recoveryRegistry = LinuxHelperLeaseRecoveryRegistry()
    private val shutdownHookInstalled = AtomicBoolean(false)

    @Volatile
    private var client: LinuxHelperSessionBrokerClient? = null

    fun isAvailable(): Boolean = runCatching {
        requireTrustedExecutable(Path.of(PKEXEC))
        requireTrustedExecutable(Path.of(HELPER))
        requireTrustedExecutable(Path.of(AUTH_AGENT))
        true
    }.getOrDefault(false)

    fun karingPreflight(identity: Boolean = false): JSONObject = getClient().karingPreflight(identity)

    val dnsInspection = LinuxHelperDnsInspection { client }

    fun start(
        leaseId: String,
        payload: JSONObject,
        timeoutMillis: Long = 120_000,
        onCleanupFailed: (String) -> Unit = {},
    ): LinuxHelperSessionLease = startCancellable(leaseId, payload, timeoutMillis, null, onCleanupFailed)

    fun startCancellable(
        leaseId: String,
        payload: JSONObject,
        timeoutMillis: Long,
        cancelRequested: AtomicBoolean?,
        onCleanupFailed: (String) -> Unit,
    ): LinuxHelperSessionLease {
        validateLinuxHelperLeaseId(leaseId)
        require(timeoutMillis > 0)
        synchronized(recoveryLock) {
            checkStartCancellation(cancelRequested)
            recoveryRegistry.recoverOrphaned { orphanId -> stopOrphanedLease(orphanId, timeoutMillis) }
            recoveryRegistry.track(leaseId)
        }
        val active = getClient()
        return try {
            active.startCancellable(leaseId, payload, timeoutMillis, cancelRequested, onCleanupFailed)
        } catch (failure: LinuxHelperBrokerException) {
            if (failure.helperDidNotRun) {
                recoveryRegistry.stopped(leaseId)
                if (failure.discardBroker) discardClient(active)
            }
            throw failure
        }
    }

    val restartClassifier: (String, Long) -> LinuxHelperSessionLease = { leaseId, timeoutMillis ->
        // Recovery belongs to the existing privileged broker, never a fresh helper.
        val active = checkNotNull(client) { "The owned Linux helper is unavailable" }
        active.restartClassifier(leaseId, timeoutMillis)
    }

    val quiesceClassifier: (String, Long) -> Unit = { leaseId, timeoutMillis ->
        val active = checkNotNull(client) { "The owned Linux helper is unavailable" }
        active.quiesceClassifier(leaseId, timeoutMillis)
    }

    fun markYieldForActiveLeases() {
        client?.markYieldForActiveLeases()
    }

    fun stop(leaseId: String, timeoutMillis: Long = 120_000) {
        recoveryRegistry.stop(leaseId, timeoutMillis, client, ::getClient)
    }

    fun cancelPendingStarts(modes: Set<String>, timeoutMillis: Long = 120_000): Boolean =
        client?.cancelPendingStarts(modes, timeoutMillis) ?: false

    fun cancelPendingStartsAsync(modes: Set<String>, timeoutMillis: Long = 120_000): Boolean =
        client?.cancelPendingStartsAsync(modes, timeoutMillis) ?: false

    fun cancelPendingStartAsync(owner: AtomicBoolean, timeoutMillis: Long = 120_000): Boolean =
        client?.cancelPendingStartAsync(owner, timeoutMillis) ?: false

    internal fun installClientForPackageSmoke(smokeClient: LinuxHelperSessionBrokerClient): AutoCloseable {
        packageSmokePermit.acquireUninterruptibly()
        try {
            synchronized(lock) {
                check(client == null) { "A Linux helper session is already active during package smoke" }
                client = smokeClient
            }
        } catch (failure: Throwable) {
            packageSmokePermit.release()
            throw failure
        }
        val closed = AtomicBoolean(false)
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                try {
                    synchronized(lock) {
                        check(client == null || client === smokeClient) {
                            "The Linux helper session changed while package smoke was running"
                        }
                        client = null
                    }
                } finally {
                    packageSmokePermit.release()
                }
            }
        }
    }

    private fun getClient(): LinuxHelperSessionBrokerClient = synchronized(lock) {
        client ?: createClient(embeddedAuth = true).also { broker ->
            client = broker
            if (shutdownHookInstalled.compareAndSet(false, true)) {
                Runtime.getRuntime().addShutdownHook(
                    Thread({
                        client?.let { activeClient ->
                            runCatching { activeClient.close() }
                                .onFailure(activeClient::recordShutdownFailure)
                        }
                    }, "ozero-linux-helper-broker-shutdown"),
                )
            }
        }
    }

    internal fun createClient(
        embeddedAuth: Boolean = false,
        pkexecPath: Path = Path.of(PKEXEC),
        helperPath: Path = Path.of(HELPER),
        authorizationTimeoutMillis: Long = 120_000,
        startupTimeoutMillis: Long = 15_000,
        defaultRequestTimeoutMillis: Long = 120_000,
        shutdownTimeoutMillis: Long = 60_000,
        processLauncher: (List<String>) -> Process = { command ->
            val builder = ProcessBuilder(command)
            if (command.singleOrNull() == AUTH_AGENT) {
                configureAuthAgentDisplay(builder.environment())
                startSelfParentBoundLinuxProcess(builder)
            } else {
                builder.start()
            }
        },
        diagnosticLogger: ((String, Throwable) -> Unit)? = null,
        engineLogLogger: ((DesktopLogStore.Level, String, String) -> Unit)? = null,
    ): LinuxHelperSessionBrokerClient {
        val defaultLogs = LinuxHelperBrokerLog()
        lateinit var created: LinuxHelperSessionBrokerClient
        created = LinuxHelperSessionBrokerClient(
            launchBroker = {
                requireTrustedExecutable(pkexecPath)
                requireTrustedExecutable(helperPath)
                val agent = Path.of(AUTH_AGENT)
                val installedAgent = pkexecPath == Path.of(PKEXEC) && helperPath == Path.of(HELPER)
                if (installedAgent) {
                    try {
                        requireTrustedExecutable(agent)
                    } catch (failure: Exception) {
                        throw LinuxHelperBrokerException(
                            linuxHelperFailureText(AUTH_AGENT_SECURITY_FAILED, JSONObject()),
                            failure,
                            helperDidNotRun = true,
                            errorCode = AUTH_AGENT_SECURITY_FAILED,
                        )
                    }
                }
                if (installedAgent && embeddedAuth) {
                    LinuxEmbeddedAuthLauncher.launch(listOf(agent.toString())) { builder ->
                        configureAuthAgentDisplay(builder.environment())
                    }
                } else {
                    processLauncher(
                        if (installedAgent) {
                            listOf(agent.toString())
                        } else {
                            listOf(pkexecPath.toString(), helperPath.toString(), "session")
                        },
                    )
                }
            },
            authorizationTimeoutMillis = authorizationTimeoutMillis,
            startupTimeoutMillis = startupTimeoutMillis,
            defaultRequestTimeoutMillis = defaultRequestTimeoutMillis,
            shutdownTimeoutMillis = shutdownTimeoutMillis,
            diagnosticLogger = diagnosticLogger ?: defaultLogs::failure,
            engineLogLogger = engineLogLogger ?: defaultLogs::engine,
            recoverOrphanedLease = { leaseId, timeoutMillis ->
                discardClient(created)
                stopOrphanedLease(leaseId, timeoutMillis)
            },
            onLeaseStopped = { leaseId -> recoveryRegistry.stopped(leaseId) },
            onLeaseYielded = { leaseId -> recoveryRegistry.yielded(leaseId) },
            onBrokerFailure = { helperMayHaveOwnedLeases ->
                synchronized(lock) {
                    recoveryRegistry.brokerFailed(helperMayHaveOwnedLeases)
                    discardClient(created)
                }
            },
        )
        return created
    }

    private fun stopOrphanedLease(leaseId: String, timeoutMillis: Long) {
        validateLinuxHelperLeaseId(leaseId)
        val replacement = getClient()
        replacement.stopOrphanedLease(leaseId, timeoutMillis, recoveryRegistry.isYielding(leaseId))
        recoveryRegistry.stopped(leaseId)
    }

    private fun discardClient(expected: LinuxHelperSessionBrokerClient) {
        synchronized(lock) {
            if (client === expected) client = null
        }
    }

    internal fun requireTrustedExecutable(path: Path) {
        require(!Files.isSymbolicLink(path) && Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            "Installed Linux helper executable is unavailable or unsafe"
        }
        val uid = Files.getAttribute(path, "unix:uid", java.nio.file.LinkOption.NOFOLLOW_LINKS) as? Number
            ?: throw IOException("Could not verify Linux helper executable ownership")
        val permissions = Files.getPosixFilePermissions(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        require(
            uid.toInt() == 0 &&
                java.nio.file.attribute.PosixFilePermission.GROUP_WRITE !in permissions &&
                java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE !in permissions &&
                Files.isExecutable(path)
        ) { "Installed Linux helper executable is unavailable or unsafe" }
    }
}
