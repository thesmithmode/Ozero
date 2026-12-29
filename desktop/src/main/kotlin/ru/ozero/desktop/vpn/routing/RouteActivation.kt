package ru.ozero.desktop.vpn.routing

import java.util.concurrent.ThreadLocalRandom
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard

internal class RouteActivation(
    private val plan: RoutePlan,
    private val heldGuard: WindowsTransferableEgressGuard?,
    private val runner: WindowsRouteBackend,
    private val tunnelRoutes: List<IpNetwork>,
    private val bypassRoutes: List<IpNetwork>,
    private val fullTunnel: Boolean,
    private val needsEgressGuard: Boolean,
    private val permittedEgressInterfaceIndices: List<Int>,
    private val warpTelegramRoutes: List<WarpRouteTarget>,
    private val dnsRecoveryJournal: WindowsDnsRecoveryJournal?,
    private val acquireEgressGuard: (WindowsEgressGuardRequest) -> AutoCloseable,
    private val createLease: (List<RouteEntry>, WindowsRouteBackend, AutoCloseable?, AutoCloseable?) -> AutoCloseable,
) {
    private val addedRoutes = mutableListOf<RouteEntry>()
    private val upstreams = mutableListOf<UpstreamRoute>()
    private val plannedBypassRoutes = mutableListOf<RouteEntry>()
    private val plannedTunnelRoutes = mutableListOf<RouteEntry>()
    private val plannedWarpRoutes = mutableListOf<RouteEntry>()
    private var tunnelIfIndex = 0
    private var egressGuard: AutoCloseable? = heldGuard
    private var resumedGuard = false
    private var stagedGuardRequest: WindowsEgressGuardRequest? = null
    private var dnsLease: AutoCloseable? = null

    fun activate(): AutoCloseable {
        try {
            planBypassRoutes()
            tunnelIfIndex = upstreams.first().tunnelIfIndex
            planTunnelRoutes()
            planWarpRoutes()
            installGuard()
            installDns()
            plannedBypassRoutes.forEach { addOwnedRoute(it, runner, addedRoutes) }
            plannedTunnelRoutes.forEach { addOwnedRoute(it, runner, addedRoutes) }
            plannedWarpRoutes.forEach { addOwnedRoute(it, runner, addedRoutes) }
            verifyRoutes()
            if (heldGuard != null) {
                resumedGuard = true
                heldGuard.resume(checkNotNull(stagedGuardRequest))
            }
            return createLease(addedRoutes.toList(), runner, egressGuard, dnsLease)
        } catch (failure: Throwable) {
            handleFailure(failure)
        }
    }

    private fun planBypassRoutes() {
        for (network in bypassRoutes) {
            val upstream = runner.findRoute(plan.interfaceName, network.address.literal)
            if (upstream.tunnelIfIndex == upstream.interfaceIndex || !upstream.hardwareInterface) {
                throw RouteConfigurationException(
                    "Bypass endpoint " + network.address.literal +
                        " does not resolve through a physical upstream interface",
                )
            }
            val existing = runner.existingRoutes(network.prefix)
            if (existing.isNotEmpty() &&
                existing.any {
                    it.interfaceIndex != upstream.interfaceIndex || it.nextHop != upstream.nextHop
                }
            ) {
                throw RouteConfigurationException(
                    "Existing route for " + network.prefix + " conflicts with its upstream route",
                )
            }
            if (existing.isEmpty()) {
                plannedBypassRoutes += RouteEntry(
                    network.prefix,
                    upstream.interfaceIndex,
                    upstream.nextHop,
                    uniqueMetric(),
                )
            }
            upstreams += upstream
        }
    }

    private fun planTunnelRoutes() {
        if (tunnelIfIndex <= 0 || upstreams.any { it.tunnelIfIndex != tunnelIfIndex }) {
            throw RouteConfigurationException(
                "Windows tunnel adapter identity changed while taking the route snapshot",
            )
        }
        for (network in tunnelRoutes) {
            if (bypassRoutes.any { it.prefix == network.prefix }) {
                throw RouteConfigurationException(
                    "A tunnel route exactly matches a bypass endpoint route: " + network.prefix,
                )
            }
            val onLink = if (network.address.family == 4) IPV4_ON_LINK else IPV6_ON_LINK
            val existing = runner.existingRoutes(network.prefix)
            if (existing.isNotEmpty()) {
                if (existing.any { it.interfaceIndex != tunnelIfIndex || it.nextHop != onLink }) {
                    throw RouteConfigurationException(
                        "Existing route for " + network.prefix + " conflicts with the tunnel route",
                    )
                }
                continue
            }
            plannedTunnelRoutes += RouteEntry(network.prefix, tunnelIfIndex, onLink, uniqueMetric())
        }
    }

    private fun planWarpRoutes() {
        for (target in warpTelegramRoutes) {
            val existing = runner.existingRoutes(target.destinationPrefix)
            if (existing.isNotEmpty()) {
                if (existing.any { it.interfaceIndex != target.interfaceIndex || it.nextHop != IPV4_ON_LINK }) {
                    throw RouteConfigurationException(
                        "Existing route for ${target.destinationPrefix} conflicts with its WARP route",
                    )
                }
                continue
            }
            plannedWarpRoutes +=
                RouteEntry(target.destinationPrefix, target.interfaceIndex, IPV4_ON_LINK, uniqueMetric())
        }
    }

    private fun installGuard() {
        if (needsEgressGuard) {
            val guardRequest = WindowsEgressGuardRequest(
                tunnelInterfaceIndex = tunnelIfIndex,
                bypassEndpoints = bypassRoutes.mapIndexed { index, network ->
                    WindowsEgressGuard.BypassEndpoint(
                        network.address.literal,
                        upstreams[index].interfaceIndex,
                        upstreams[index].hardwareInterface,
                    )
                },
                ownedRoutes = (plannedBypassRoutes + plannedTunnelRoutes + plannedWarpRoutes).map { route ->
                    WindowsEgressGuard.OwnedRoute(
                        route.destinationPrefix,
                        route.interfaceIndex,
                        route.nextHop,
                        route.routeMetric,
                    )
                },
                protectedNetworks = if (plan.bypassLan && !fullTunnel) {
                    plan.tunnelRoutes +
                        if (plan.tunnelRoutes.none { RouteInputs.network(it).address.family == 6 }) {
                            // Fail closed for public IPv6 when the selected runtime has no IPv6 tunnel.
                            listOf("2000::/3")
                        } else {
                            emptyList()
                        }
                } else {
                    emptyList()
                },
                permittedEgressInterfaceIndices = permittedEgressInterfaceIndices,
                warpTelegramEndpoints = warpTelegramRoutes.map { target ->
                    WindowsEgressGuard.WarpTelegramEndpoint(
                        target.destinationPrefix.substringBeforeLast('/'),
                        target.interfaceIndex,
                    )
                },
                recoverRoute = { route ->
                    runner.removeRoute(
                        RouteEntry(
                            route.destinationPrefix,
                            route.interfaceIndex,
                            route.nextHop,
                            route.routeMetric,
                        ),
                    )
                },
            )
            if (heldGuard == null) {
                egressGuard = acquireEgressGuard(guardRequest)
            } else {
                heldGuard.stage(guardRequest)
                stagedGuardRequest = guardRequest
            }
        }
    }

    private fun installDns() {
        if (plan.dnsServers.isNotEmpty()) {
            dnsLease = try {
                WindowsDnsLease.install(
                    tunnelIfIndex, plan.dnsServers, runner, dnsRecoveryJournal, plan.interfaceName,
                )
            } catch (failure: RouteConfigurationException) {
                dnsLease = failure.pendingCleanup
                throw failure
            }
        }
    }

    private fun verifyRoutes() {
        warpTelegramRoutes.forEach { target ->
            val selected = runner.findRoute(plan.interfaceName, target.destinationPrefix.substringBeforeLast('/'))
            if (selected.interfaceIndex != target.interfaceIndex ||
                selected.tunnelIfIndex != tunnelIfIndex ||
                selected.selectedPrefix != target.destinationPrefix
            ) {
                throw RouteConfigurationException(
                    "Could not prove Telegram endpoint ${target.destinationPrefix} uses the WARP interface",
                )
            }
        }

        for ((index, network) in bypassRoutes.withIndex()) {
            val before = upstreams[index]
            val after = runner.findRoute(plan.interfaceName, network.address.literal)
            val upstreamChanged = after.interfaceIndex != before.interfaceIndex || after.nextHop != before.nextHop
            if (after.interfaceIndex == after.tunnelIfIndex || upstreamChanged || !after.hardwareInterface) {
                throw RouteConfigurationException(
                    "Could not prove bypass endpoint " + network.address.literal + " still uses its upstream route",
                )
            }
        }
    }

    private fun handleFailure(failure: Throwable): Nothing {
        if (heldGuard != null && resumedGuard) {
            try {
                heldGuard.hold()
            } catch (holdFailure: Throwable) {
                failure.addSuppressed(holdFailure)
                throw RouteConfigurationException(
                    "Windows route activation could not restore its guard; cleanup is retained for retry",
                    failure,
                    createLease(addedRoutes.toList(), runner, heldGuard, dnsLease),
                )
            }
        }
        val remainingRoutes = rollback(addedRoutes, runner, failure)
        if (remainingRoutes.isEmpty()) {
            try {
                dnsLease?.close()
                dnsLease = null
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
            }
            if (dnsLease == null && egressGuard != null && heldGuard == null) {
                try {
                    egressGuard?.close()
                    egressGuard = null
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                }
            }
        }
        val guardNeedsCleanup = egressGuard != null && heldGuard == null
        if (remainingRoutes.isNotEmpty() || dnsLease != null || guardNeedsCleanup) {
            throw RouteConfigurationException(
                "Windows route activation failed and rollback is incomplete; cleanup is retained for retry",
                failure,
                createLease(remainingRoutes, runner, egressGuard, dnsLease),
            )
        }
        rethrowActivationFailure(failure)
    }

    private fun rethrowActivationFailure(failure: Throwable): Nothing {
        if (failure is RouteConfigurationException || failure is IllegalArgumentException) throw failure
        throw RouteConfigurationException(
            "Windows route activation failed and added routes were rolled back",
            failure,
        )
    }

    private fun addOwnedRoute(entry: RouteEntry, runner: WindowsRouteBackend, owned: MutableList<RouteEntry>) {
        // PowerShell may time out after New-NetRoute has already applied the route.
        owned += entry
        runner.addRoute(entry)
    }

    private fun rollback(
        entries: List<RouteEntry>,
        runner: WindowsRouteBackend,
        original: Throwable,
    ): List<RouteEntry> {
        val remaining = mutableListOf<RouteEntry>()
        entries.asReversed().forEach { entry ->
            runCatching { runner.removeRoute(entry) }.onFailure { failure ->
                original.addSuppressed(failure)
                remaining += entry
            }
        }
        return remaining
    }

    private fun uniqueMetric(): Int = ThreadLocalRandom.current().nextInt(10_000, 60_000)

    private companion object {
        const val IPV4_ON_LINK = "0.0.0.0"
        const val IPV6_ON_LINK = "::"
    }
}
