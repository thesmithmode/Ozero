package ru.ozero.desktop.vpn.routing

import java.math.BigInteger
import java.net.InetAddress

/** Windows full-tunnel routes require a fail-closed WFP egress guard, which is not available yet. */
internal object WindowsRouteSafety {
    fun requireFailClosedGuardForFullTunnel(plan: RoutePlan) {
        if (isFullTunnel(plan)) {
            WindowsRouteConfigurator().recoverOrphanedEgressGuard()
            throw RouteConfigurationException(
                "Windows full-tunnel routing is disabled until a fail-closed WFP egress guard is available",
            )
        }
    }

    fun isFullTunnel(plan: RoutePlan): Boolean =
        coversAddressFamily(plan.tunnelRoutes, 4) || coversAddressFamily(plan.tunnelRoutes, 6)

    private fun coversAddressFamily(routes: List<String>, family: Int): Boolean {
        val intervals = routes.mapNotNull { route ->
            val network = RouteInputs.network(route)
            if (network.address.family != family) return@mapNotNull null

            val address = network.prefix.substringBeforeLast('/')
            val prefixLength = network.prefix.substringAfterLast('/').toInt()
            val addressBytes = InetAddress.getByName(address).address
            val addressBits = addressBytes.size * Byte.SIZE_BITS
            check(addressBits == network.address.prefixBits) { "Route address family changed while validating" }

            val start = BigInteger(1, addressBytes)
            val rangeSize = BigInteger.ONE.shiftLeft(addressBits - prefixLength)
            start to start.add(rangeSize)
        }.sortedBy { it.first }

        val addressSpaceSize = BigInteger.ONE.shiftLeft(if (family == 4) 32 else 128)
        var coveredUntil = BigInteger.ZERO
        for ((start, endExclusive) in intervals) {
            if (start > coveredUntil) return false
            if (endExclusive > coveredUntil) coveredUntil = endExclusive
            if (coveredUntil >= addressSpaceSize) return true
        }
        return false
    }
}
