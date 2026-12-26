package ru.ozero.desktop.vpn.routing

import java.math.BigInteger
import java.net.InetAddress
import ru.ozero.enginewarp.WarpConfig

/** Classifies complete IP-family coverage so Windows routing can acquire the WFP egress guard. */
internal object WindowsRouteSafety {
    fun isFullTunnel(plan: RoutePlan): Boolean = isFullIPv4Tunnel(plan) || coversAddressFamily(plan.tunnelRoutes, 6)

    fun isFullIPv4Tunnel(plan: RoutePlan): Boolean = coversAddressFamily(plan.tunnelRoutes, 4)

    /** WFP blocks an omitted family. Every family the peer does route needs a usable full tunnel. */
    fun supportsStandaloneWarp(config: WarpConfig, ipv6Enabled: Boolean, bypassLan: Boolean): Boolean = try {
        val routes = config.allowedIps.filter { ipv6Enabled || ':' !in it }
        val families = routes.map { RouteInputs.network(it).address.family }.toSet()
        families.isNotEmpty() &&
            (!bypassLan || 4 in families) &&
            families.all { family ->
                val cidr = if (family == 4) config.interfaceAddressV4 else config.interfaceAddressV6
                val address = RouteInputs.addressPrefix(cidr).address
                address.family == family &&
                    address.literal !in setOf("0.0.0.0", "::") &&
                    coversAddressFamily(routes, family)
            }
    } catch (_: IllegalArgumentException) {
        false
    }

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
