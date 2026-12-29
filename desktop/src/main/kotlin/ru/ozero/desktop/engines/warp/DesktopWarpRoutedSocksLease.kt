package ru.ozero.desktop.engines.warp

import ru.ozero.desktop.vpn.linux.LinuxWarpRelayStartupFailure
import ru.ozero.desktop.vpn.linux.LinuxWarpSessionProvider
import ru.ozero.desktop.vpn.windows.WindowsScopedWarpSocketConnector

/** Owns the routed relay and any startup cleanup that must be retried. */
internal class DesktopWarpRoutedSocksLease(
    private val lock: Any,
    private val currentSession: () -> AutoCloseable?,
    private val currentTarget: () -> DesktopWarpEgressTarget?,
    private val routeActive: () -> Boolean,
    private val linuxScopedConnectorFactory: ((String, String) -> WarpTargetSocketConnector)?,
) {
    @Volatile
    var allowed = false

    @Volatile
    var ipv4Only = false

    @Volatile
    var server: WarpRoutedSocksServer? = null
        private set
    private var pendingStartup: AutoCloseable? = null
    private var fullFallback = false

    fun hasResources(): Boolean = server != null || pendingStartup != null

    fun fullFallbackIpv6Available(): Boolean =
        currentTarget() != null && server?.isClosed() == false && fullFallback && !ipv4Only

    fun createConfig(baseJson: String, fullLinuxFallback: Boolean): String = synchronized(lock) {
        check(routeActive()) { "An active WARP route lease is required for WARP SOCKS." }
        check(pendingStartup == null) { "Stop must finish the previous WARP relay cleanup first." }
        val existingServer = server
        if (existingServer?.isClosed() == false) {
            check(fullFallback == fullLinuxFallback) {
                "Stop the previous WARP SOCKS relay before changing its scope."
            }
        }
        if (fullLinuxFallback) {
            check(System.getProperty("os.name").startsWith("Linux", ignoreCase = true) && currentTarget() != null) {
                "Full WARP fallback requires an owned Linux egress-only adapter."
            }
        }
        if (existingServer?.isClosed() == true) {
            existingServer.close()
            server = null
        }
        val currentServer = server ?: run {
            val targetConnector = try {
                createConnector(fullLinuxFallback)
            } catch (failure: LinuxWarpRelayStartupFailure) {
                pendingStartup = failure.pendingCleanup
                throw failure
            }
            val created = try {
                createLoggedWarpSocksServer(
                    routeActive = routeActive,
                    targetConnector = targetConnector,
                    ipv4Only = ipv4Only || (currentTarget() != null && !fullLinuxFallback),
                )
            } catch (failure: Throwable) {
                if (targetConnector != null) {
                    runCatching(targetConnector::close).onFailure { cleanupFailure ->
                        pendingStartup = targetConnector
                        if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
                    }
                }
                throw failure
            }
            server = created
            fullFallback = fullLinuxFallback
            created
        }
        currentServer.start().applyToEngineConfig(baseJson)
    }

    private fun createConnector(fullLinuxFallback: Boolean): WarpTargetSocketConnector? = when {
        System.getProperty("os.name").startsWith("Windows", ignoreCase = true) -> {
            val target = currentTarget()
                ?: error("A verified WARP adapter is required for WARP SOCKS on Windows.")
            WindowsScopedWarpSocketConnector(target.interfaceName)
        }
        System.getProperty("os.name").startsWith("Linux", ignoreCase = true) &&
            currentTarget() != null -> {
            val target = currentTarget()
                ?: error("A verified Linux WARP adapter is required for scoped egress routing.")
            check(currentSession() is LinuxWarpSessionProvider.LinuxWarpSession) {
                "A live Linux WARP session is required for scoped egress routing."
            }
            check(target.addresses.any { ':' !in it }) {
                "WARP SOCKS requires a complete IPv4 WARP peer route."
            }
            val parentLeaseId = target.parentHelperLeaseId
                ?: error("The Linux WARP route lease is unavailable for scoped egress.")
            if (fullLinuxFallback) {
                LinuxWarpFullSocksConnector(parentLeaseId, target.interfaceName, !ipv4Only)
            } else {
                checkNotNull(linuxScopedConnectorFactory) { "A scoped WARP connector is unavailable." }
                    .invoke(parentLeaseId, target.interfaceName)
            }
        }
        else -> null
    }

    fun closePendingStartup() {
        val pending = synchronized(lock) { pendingStartup } ?: return
        pending.close()
        synchronized(lock) {
            if (pendingStartup === pending) pendingStartup = null
        }
    }

    fun closeServer() {
        server?.close()
    }

    fun releaseAfterStop() {
        server = null
        allowed = false
    }

    fun revokeForExit(): WarpRoutedSocksServer? {
        allowed = false
        return server
    }

    fun clearClosedServer(closed: WarpRoutedSocksServer?) {
        if (server === closed) server = null
    }

    fun retainAfterExit(previous: WarpRoutedSocksServer?, cleanupFailed: Boolean) {
        server = if (cleanupFailed) previous else null
    }
}
