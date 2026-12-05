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
        require(addresses == URNETWORK_TUN_ADDRESSES)
        val canonicalAddresses = addresses.map { RouteInputs.addressPrefix(it).prefix }
        require(addresses == canonicalAddresses) { "Tunnel addresses must be canonical CIDR literals" }
        require(canonicalAddresses.distinct().size == canonicalAddresses.size)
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
        private val URNETWORK_TUN_ADDRESSES = listOf("10.88.0.2/32", "fd88::2/128")
        private const val URNETWORK_MTU = 1500
    }
}

internal interface UrnetworkDesktopRuntimeSession : AutoCloseable {
    fun isReady(): Boolean
    fun exitSignal(): CompletableFuture<Throwable>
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
    private var pendingStartupCleanup: RetryableUrnetworkStartupCleanup? = null
    private var tunLease: AutoCloseable? = tunLease
    private val stateLock = Any()
    private val exit = CompletableFuture<Throwable>()

    val isReady: Boolean
        get() = synchronized(stateLock) { state == State.READY && session?.isReady() == true }

    val currentState: State
        get() = synchronized(stateLock) { state }

    fun exitSignal(): CompletableFuture<Throwable> = exit

    fun start(installedClassifierBypassRoutes: Collection<String>) {
        require(installedClassifierBypassRoutes.containsAll(metadata.bypassRoutes)) {
            "The classifier route lease must protect every URnetwork control-plane endpoint"
        }
        synchronized(stateLock) {
            check(state == State.PREPARED) { "URnetwork egress target is not prepared" }
            state = State.STARTING
        }
        try {
            val activeSession = sessionFactory(tunnel, tunLease)
            synchronized(stateLock) {
                session = activeSession
                tunLease = null
                check(activeSession.isReady()) { "URnetwork packet bridge is not ready" }
                state = State.READY
            }
            activeSession.exitSignal().whenComplete { failure, _ ->
                if (failure != null) {
                    synchronized(stateLock) {
                        if (state == State.READY) state = State.FAILED
                    }
                    exit.complete(failure)
                }
            }
        } catch (failure: Throwable) {
            synchronized(stateLock) {
                state = State.FAILED
                if (session == null) {
                    val cleanup = RetryableUrnetworkStartupCleanup(listOfNotNull(tunnel, tunLease))
                    pendingStartupCleanup = cleanup
                    tunLease = null
                    runCatching { cleanup.close() }.onFailure { cleanupFailure ->
                        failure.addSuppressed(cleanupFailure)
                    }.onSuccess {
                        pendingStartupCleanup = null
                    }
                }
            }
            exit.complete(failure)
            throw failure
        }
    }

    override fun close() {
        synchronized(stateLock) {
            if (state == State.STOPPED) return
            state = State.STOPPING
            try {
                session?.close()
                session = null
                pendingStartupCleanup?.close()
                pendingStartupCleanup = null
                if (session == null && tunLease != null) {
                    RetryableUrnetworkStartupCleanup(listOfNotNull(tunnel, tunLease)).close()
                    tunLease = null
                }
                state = State.STOPPED
            } catch (failure: Throwable) {
                state = State.FAILED
                throw IOException("URnetwork egress target cleanup is incomplete", failure)
            }
        }
    }
}
