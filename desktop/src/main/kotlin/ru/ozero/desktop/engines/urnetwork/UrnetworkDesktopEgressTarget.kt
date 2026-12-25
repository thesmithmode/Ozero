package ru.ozero.desktop.engines.urnetwork

import java.io.IOException
import java.util.Locale
import java.util.concurrent.CompletableFuture
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.routing.RoutePlan

data class UrnetworkControlPlaneEndpoint(
    val hostname: String,
    val address: String,
) {
    val bypassRoute: String

    init {
        require(hostname == hostname.lowercase(Locale.ROOT) && hostname.length <= MAX_HOSTNAME_LENGTH)
        require(
            hostname.split('.').all { label ->
                label.isNotEmpty() &&
                    label.length <= MAX_LABEL_LENGTH &&
                    isAsciiAlphaNumeric(label.first()) &&
                    isAsciiAlphaNumeric(label.last()) &&
                    label.all { isAsciiAlphaNumeric(it) || it == '-' }
            }
        )
        val parsed = RouteInputs.ip(address)
        require(parsed.literal == address) { "Control-plane addresses must be canonical numeric IP literals" }
        bypassRoute = "${parsed.literal}/${parsed.prefixBits}"
    }

    private companion object {
        const val MAX_HOSTNAME_LENGTH = 253
        const val MAX_LABEL_LENGTH = 63

        fun isAsciiAlphaNumeric(value: Char): Boolean = value in 'a'..'z' || value in '0'..'9'
    }
}

internal val URNETWORK_TUN_ADDRESSES = java.util.List.of("10.88.0.2/32", "fd88::2/128")
internal const val URNETWORK_MTU = 1500

class UrnetworkDesktopEgressMetadata(
    interfaceName: String,
    addresses: List<String>,
    mtu: Int,
    controlPlaneEndpoints: List<UrnetworkControlPlaneEndpoint>,
    val parentHelperLeaseId: String? = null,
) {
    val interfaceName = interfaceName
    val addresses = addresses.toList()
    val mtu = mtu
    val controlPlaneEndpoints = controlPlaneEndpoints.toList()
    val bypassRoutes: List<String>

    init {
        require(interfaceName in SUPPORTED_INTERFACE_NAMES)
        require(mtu == URNETWORK_MTU)
        require(this.addresses == URNETWORK_TUN_ADDRESSES)
        require(controlPlaneEndpoints.isNotEmpty())
        require(
            parentHelperLeaseId == null ||
                runCatching {
                    java.util.UUID.fromString(parentHelperLeaseId).toString() == parentHelperLeaseId
                }.getOrDefault(false)
        )
        require(controlPlaneEndpoints.map { it.hostname }.containsAll(REQUIRED_CONTROL_PLANE_HOSTS))
        require(controlPlaneEndpoints.distinctBy { it.hostname to it.address }.size == controlPlaneEndpoints.size)
        bypassRoutes = controlPlaneEndpoints.map(UrnetworkControlPlaneEndpoint::bypassRoute).distinct().sorted()
        require(bypassRoutes.size <= RoutePlan.MAX_PLAN_ENTRIES)
    }

    companion object {
        private val SUPPORTED_INTERFACE_NAMES = setOf("ozero-urnet", "OzeroUrnet")
        private val REQUIRED_CONTROL_PLANE_HOSTS = setOf("api.bringyour.com", "connect.bringyour.com")
    }
}

internal interface UrnetworkDesktopRuntimeSession : AutoCloseable {
    fun isReady(): Boolean
    fun exitSignal(): CompletableFuture<Throwable>
    fun serviceSnapshot(query: String): UrnetworkDesktopServices? = null
}

internal class UrnetworkDesktopEgressTarget(
    val metadata: UrnetworkDesktopEgressMetadata,
    private val tunnel: PacketTunnelDevice,
    tunLease: AutoCloseable?,
    private val sessionFactory: (PacketTunnelDevice, AutoCloseable?) -> UrnetworkDesktopRuntimeSession,
) : AutoCloseable {
    enum class State { PREPARED, STARTING, READY, FAILED, STOPPING, STOPPED }

    private var state = State.PREPARED
    private var session: UrnetworkDesktopRuntimeSession? = null

    // The target owns the tunnel until the SDK session takes over, including on hosts without a helper lease.
    private var pendingStartupCleanup: AutoCloseable? =
        RetryableUrnetworkStartupCleanup(listOfNotNull(tunnel, tunLease))
    private var tunLease: AutoCloseable? = tunLease
    private val stateLock = Any()
    private var startupInProgress = false
    private val exit = CompletableFuture<Throwable>()

    val isReady: Boolean
        get() = synchronized(stateLock) { state == State.READY && session?.isReady() == true }

    val currentState: State
        get() = synchronized(stateLock) { state }

    fun exitSignal(): CompletableFuture<Throwable> = exit

    fun serviceSnapshot(query: String): UrnetworkDesktopServices? {
        val active = synchronized(stateLock) { session.takeIf { state == State.READY } } ?: return null
        val result = active.serviceSnapshot(query)
        return synchronized(stateLock) { result.takeIf { state == State.READY && session === active } }
    }

    fun start(installedClassifierBypassRoutes: Collection<String>, policyOwnsCleanup: Boolean = false) {
        require(installedClassifierBypassRoutes.containsAll(metadata.bypassRoutes)) {
            "The classifier route lease must protect every URnetwork control-plane endpoint"
        }
        synchronized(stateLock) {
            check(state == State.PREPARED) { "URnetwork egress target is not prepared" }
            state = State.STARTING
            startupInProgress = true
        }
        try {
            val activeSession = sessionFactory(tunnel, tunLease)
            synchronized(stateLock) {
                session = activeSession
                pendingStartupCleanup = null
                tunLease = null
                startupInProgress = false
                check(state == State.STARTING) { "URnetwork startup was cancelled" }
                check(activeSession.isReady()) { "URnetwork packet bridge is not ready" }
                state = State.READY
            }
            activeSession.exitSignal().whenComplete { failure, exception ->
                val cause = failure ?: exception
                if (cause != null) {
                    synchronized(stateLock) {
                        if (state == State.READY) state = State.FAILED
                    }
                    exit.complete(cause)
                }
            }
        } catch (failure: Throwable) {
            synchronized(stateLock) {
                startupInProgress = false
                state = State.FAILED
                val priorCleanup = (failure as? UrnetworkStartupCleanupException)?.pendingCleanup
                if (priorCleanup != null) {
                    pendingStartupCleanup = SequentialStartupCleanup(listOfNotNull(priorCleanup, pendingStartupCleanup))
                }
                // A policy TUN still depends on this lease. Only its runner can unwind
                // routes and the classifier device before closing the underlying egress.
                if (!policyOwnsCleanup) runCatching { closeOwned() }.onFailure(failure::addSuppressed)
            }
            exit.complete(failure)
            throw failure
        }
    }

    private fun closePendingStartup() {
        pendingStartupCleanup?.close()
        pendingStartupCleanup = null
        tunLease = null
    }

    private fun closeOwned() {
        session?.close()
        session = null
        closePendingStartup()
    }

    override fun close() {
        synchronized(stateLock) {
            if (state == State.STOPPED) return
            if (startupInProgress) {
                state = State.STOPPING
                throw IOException("URnetwork startup is still stopping; retry cleanup")
            }
            state = State.STOPPING
            try {
                closeOwned()
                state = State.STOPPED
            } catch (failure: Throwable) {
                state = State.FAILED
                throw IOException("URnetwork egress target cleanup is incomplete", failure)
            }
        }
    }
}
