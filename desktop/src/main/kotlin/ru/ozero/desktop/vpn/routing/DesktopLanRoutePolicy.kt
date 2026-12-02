package ru.ozero.desktop.vpn.routing

import java.math.BigInteger
import java.net.InetAddress

/** Mirrors Android's BYPASS_LAN route set: public unicast ranges enter the VPN, other ranges use the host route. */
internal object DesktopLanRoutePolicy {
    private val ipv4TunnelRoutes = listOf(
        "1.0.0.0/8", "2.0.0.0/7", "4.0.0.0/6", "8.0.0.0/7", "11.0.0.0/8", "12.0.0.0/6",
        "16.0.0.0/4", "32.0.0.0/3", "64.0.0.0/3", "96.0.0.0/6", "100.0.0.0/10", "100.128.0.0/9",
        "101.0.0.0/8", "102.0.0.0/7", "104.0.0.0/5", "112.0.0.0/5", "120.0.0.0/6", "124.0.0.0/7",
        "126.0.0.0/8", "128.0.0.0/3", "160.0.0.0/5", "168.0.0.0/8", "169.0.0.0/9", "169.128.0.0/10",
        "169.192.0.0/11", "169.224.0.0/12", "169.240.0.0/13", "169.248.0.0/14", "169.252.0.0/15",
        "169.255.0.0/16", "170.0.0.0/7", "172.0.0.0/12", "172.32.0.0/11", "172.64.0.0/10",
        "172.128.0.0/9", "173.0.0.0/8", "174.0.0.0/7", "176.0.0.0/4", "192.0.0.0/9", "192.128.0.0/11",
        "192.160.0.0/13", "192.169.0.0/16", "192.170.0.0/15", "192.172.0.0/14", "192.176.0.0/12",
        "192.192.0.0/10", "193.0.0.0/8", "194.0.0.0/7", "196.0.0.0/6", "200.0.0.0/5", "208.0.0.0/4",
    )

    fun tunnelRoutes(includeIpv6: Boolean): List<String> = buildList {
        addAll(ipv4TunnelRoutes)
        if (includeIpv6) add("2000::/3")
    }

    fun bypassRoutes(includeIpv6: Boolean): List<String> = buildList {
        addAll(complement(ipv4TunnelRoutes, 32))
        if (includeIpv6) {
            addAll(listOf("::/3", "4000::/2", "8000::/1"))
        } else {
            addAll(listOf("fc00::/7", "fe80::/10"))
        }
    }

    private fun complement(routes: List<String>, bits: Int): List<String> {
        val size = BigInteger.ONE.shiftLeft(bits)
        val intervals = routes.map { route ->
            val (address, prefix) = route.split('/')
            val start = BigInteger(1, InetAddress.getByName(address).address)
            val end = start.add(BigInteger.ONE.shiftLeft(bits - prefix.toInt()))
            start to end
        }.sortedBy { it.first }
        val result = mutableListOf<String>()
        var cursor = BigInteger.ZERO
        intervals.forEach { (start, end) ->
            if (start > cursor) appendCidrRange(result, cursor, start, bits)
            if (end > cursor) cursor = end
        }
        if (cursor < size) appendCidrRange(result, cursor, size, bits)
        return result
    }

    private fun appendCidrRange(output: MutableList<String>, start: BigInteger, end: BigInteger, bits: Int) {
        var current = start
        while (current < end) {
            val alignedBits = if (current == BigInteger.ZERO) bits else current.lowestSetBit.coerceAtMost(bits)
            val remainingBits = end.subtract(current).bitLength() - 1
            val hostBits = minOf(alignedBits, remainingBits)
            val addressBytes = current.toByteArray().takeLast(bits / 8).toByteArray()
            val padded = ByteArray(bits / 8 - addressBytes.size) + addressBytes
            val literal = InetAddress.getByAddress(padded).hostAddress.substringBefore('%')
            output += "$literal/${bits - hostBits}"
            current = current.add(BigInteger.ONE.shiftLeft(hostBits))
        }
    }
}
