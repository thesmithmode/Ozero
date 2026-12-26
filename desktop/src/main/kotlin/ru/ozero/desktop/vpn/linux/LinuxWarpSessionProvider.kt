package ru.ozero.desktop.vpn.linux

import org.json.JSONObject
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicBoolean

/** Owns a root-supervised AmneziaWG userspace tunnel through the installed network helper. */
internal interface LinuxWarpSessionStarting {
    fun takePendingCleanupSession(): AutoCloseable?

    fun start(
        configIni: String,
        routePlan: RoutePlan,
        dnsServers: List<String>,
    ): LinuxWarpSessionProvider.LinuxWarpSession

    fun startWithCandidates(
        configIni: String,
        routePlan: RoutePlan,
        dnsServers: List<String>,
        peerEndpoints: List<String>,
    ): LinuxWarpSessionProvider.LinuxWarpSession = start(configIni, routePlan, dnsServers)
}

internal class LinuxWarpSessionProvider(
    private val startLease: (String, JSONObject, Long, (String) -> Unit) -> LinuxHelperSessionLease,
    private val stopLease: (String, Long) -> Unit,
) : LinuxWarpSessionStarting {
    constructor() : this(LinuxHelperSessionBroker::start, LinuxHelperSessionBroker::stop)

    constructor(cancelRequested: AtomicBoolean) : this(
        startLease = { id, payload, timeout, cleanup ->
            LinuxHelperSessionBroker.startCancellable(id, payload, timeout, cancelRequested, cleanup)
        },
        stopLease = LinuxHelperSessionBroker::stop,
    )

    private val pendingCleanupLock = Any()
    private val pendingCleanupLeaseIds = linkedSetOf<String>()

    override fun takePendingCleanupSession(): AutoCloseable? {
        val leaseIds = synchronized(pendingCleanupLock) { pendingCleanupLeaseIds.toList() }
        if (leaseIds.isEmpty()) return null
        return AutoCloseable { retryPendingCleanup(leaseIds) }
    }

    fun cancelPendingStart(): Boolean = runCatching {
        LinuxHelperSessionBroker.cancelPendingStartsAsync(setOf("warp"), CANCEL_TIMEOUT_MILLIS)
    }.getOrDefault(false)

    override fun start(configIni: String, routePlan: RoutePlan, dnsServers: List<String>): LinuxWarpSession =
        startWithCandidates(configIni, routePlan, dnsServers, emptyList())

    override fun startWithCandidates(
        configIni: String,
        routePlan: RoutePlan,
        dnsServers: List<String>,
        peerEndpoints: List<String>,
    ): LinuxWarpSession {
        require(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux WARP runtime can run only on Linux."
        }
        validateLinuxHelperInterfaceName(routePlan.interfaceName)
        require(routePlan.fwmark == REQUIRED_FWMARK) { "Linux WARP requires the reserved socket mark." }
        require(configIni.isNotBlank() && configIni.length <= MAX_CONFIG_CHARS) {
            "The WARP runtime profile exceeds its size limit."
        }
        require(dnsServers.isNotEmpty() && dnsServers.size <= MAX_DNS_SERVERS) {
            "The WARP profile must contain supported DNS servers."
        }

        val leaseId = UUID.randomUUID().toString()
        var lease: LinuxHelperSessionLease? = null
        try {
            lease = startLease(
                leaseId,
                serializeRequest(configIni, routePlan, dnsServers, peerEndpoints),
                START_TIMEOUT_SECONDS * 1_000,
                ::retainPendingCleanup,
            )
            if (!lease.ready.isPlainReady) {
                lease.ready.token?.fill(0)
                throw IOException("Linux WARP helper returned invalid readiness metadata.")
            }
            if (lease.exitSignal.isDone) throw IOException("Linux WARP helper exited after startup.")
            return LinuxWarpSession(lease)
        } catch (failure: Throwable) {
            lease?.let { activeLease ->
                runCatching { activeLease.stop(CANCEL_TIMEOUT_MILLIS) }.onFailure { cleanupFailure ->
                    retainPendingCleanup(leaseId)
                    failure.addSuppressed(cleanupFailure)
                }
            }
            if (failure is InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Interrupted while starting the Linux WARP runtime.", failure)
            }
            if (failure is IOException) throw failure
            throw IOException("The Linux WARP runtime could not be started.", failure)
        }
    }

    private fun serializeRequest(
        configIni: String,
        plan: RoutePlan,
        dnsServers: List<String>,
        peerEndpoints: List<String>,
    ): JSONObject =
        JSONObject()
            .put("version", PROTOCOL_VERSION)
            .put("mode", "warp")
            .put("runtimeCommit", LINUX_SOURCE_COMMIT)
            .put("interfaceName", plan.interfaceName)
            .put("addresses", jsonArray(plan.addresses))
            .put("mtu", plan.mtu)
            .put("fwmark", REQUIRED_FWMARK)
            .put("tunnelRoutes", jsonArray(plan.tunnelRoutes))
            .put("bypassRoutes", jsonArray(plan.bypassRoutes))
            .put("egressOnly", plan.egressOnly)
            .put("consentHandover", plan.consentHandover)
            .also { request ->
                plan.handoverIdentity?.let { identity ->
                    request.put(
                        "handoverIdentity",
                        org.json.JSONObject()
                            .put("interfaceName", identity.interfaceName)
                            .put("interfaceIndex", identity.interfaceIndex)
                            .put("manager", identity.manager),
                    )
                }
            }
            .put("dnsServers", jsonArray(dnsServers))
            .put("profile", configIni)
            .also { request ->
                if (peerEndpoints.isNotEmpty()) request.put("peerEndpoints", jsonArray(peerEndpoints))
            }
            .also { request -> plan.policyGroupId?.let { request.put("policyGroupId", it) } }

    private fun jsonArray(values: List<String>): org.json.JSONArray =
        org.json.JSONArray().also { array -> values.forEach(array::put) }

    private fun retainPendingCleanup(leaseId: String) {
        synchronized(pendingCleanupLock) { pendingCleanupLeaseIds += leaseId }
    }

    private fun retryPendingCleanup(leaseIds: List<String>) {
        var firstFailure: Exception? = null
        leaseIds.forEach { leaseId ->
            try {
                stopLease(leaseId, CANCEL_TIMEOUT_MILLIS)
                synchronized(pendingCleanupLock) { pendingCleanupLeaseIds.remove(leaseId) }
            } catch (failure: Exception) {
                if (failure.cause is InterruptedException) Thread.currentThread().interrupt()
                if (firstFailure == null) firstFailure = failure else firstFailure!!.addSuppressed(failure)
            }
        }
        firstFailure?.let { throw IOException("Could not stop all pending Linux WARP leases.", it) }
    }

    class LinuxWarpSession internal constructor(
        private val lease: LinuxHelperSessionLease,
    ) : AutoCloseable {
        private var closed = false
        val helperLeaseId: String = lease.leaseId
        val onExit: CompletionStage<Int> = lease.exitSignal

        fun observeExit(action: (Int?, Throwable?) -> Unit) = observeLinuxHelperExit(lease.exitSignal, action)

        /** The helper reports READY only after a live AmneziaWG peer handshake. */
        val peerHandshakeConfirmed: Boolean = true

        fun isAlive(): Boolean = !lease.exitSignal.isDone

        @Synchronized
        override fun close() {
            if (closed) return
            try {
                lease.stop(CANCEL_TIMEOUT_MILLIS)
                closed = true
            } catch (failure: LinuxHelperBrokerException) {
                if (failure.cause is InterruptedException) Thread.currentThread().interrupt()
                throw IOException("Could not stop the Linux WARP lease.", failure)
            }
        }
    }

    private companion object {
        const val PROTOCOL_VERSION = 1
        const val REQUIRED_FWMARK = 438
        const val LINUX_SOURCE_COMMIT = "08fe3d33bbb116be09a6183d02609311b8b0c9e8"
        const val MAX_CONFIG_CHARS = 65_536
        const val MAX_DNS_SERVERS = 8
        const val START_TIMEOUT_SECONDS = 120L
        const val CANCEL_TIMEOUT_MILLIS = 120_000L
    }
}
