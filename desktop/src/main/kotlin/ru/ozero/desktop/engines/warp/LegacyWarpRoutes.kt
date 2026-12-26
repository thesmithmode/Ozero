package ru.ozero.desktop.engines.warp

import java.net.Inet4Address
import java.net.InetSocketAddress

internal const val WARP_DOH_IPV4 = "1.1.1.1"

/** Cloudflare's pinned DoH endpoint, reachable only through the WARP egress lease. */
internal fun isScopedWarpDnsTarget(target: InetSocketAddress): Boolean =
    target.port == 443 && target.address?.address?.contentEquals(byteArrayOf(1, 1, 1, 1)) == true

internal fun isScopedWarpTarget(target: InetSocketAddress): Boolean {
    val address = target.address as? Inet4Address ?: return false
    return isScopedWarpTargetAddress(address.hostAddress, target.port)
}

/** Legacy scoped leases permit only pinned IPv4 targets on TCP 443. */
internal fun isScopedWarpTargetAddress(address: String, port: Int): Boolean =
    port == 443 && (LegacyWarpRoutes.allows(address, port) || address == WARP_DOH_IPV4)

/** Read-only allowlist for validating and cleaning up scoped route leases from older versions. */
internal object LegacyWarpRoutes {
    private val destinations = setOf(
        "149.154.175.50",
        "149.154.175.51",
        "149.154.175.53",
        "149.154.175.54",
        "149.154.175.52",
        "149.154.174.100",
        "149.154.175.209",
        "149.154.167.41",
        "149.154.167.50",
        "149.154.167.51",
        "149.154.167.220",
        "149.154.167.151",
        "149.154.167.222",
        "149.154.167.223",
        "149.154.162.123",
        "95.161.76.100",
        "149.154.175.100",
        "149.154.175.101",
        "149.154.175.102",
        "149.154.167.91",
        "149.154.167.92",
        "149.154.164.250",
        "149.154.166.120",
        "149.154.166.121",
        "149.154.167.118",
        "149.154.165.111",
        "91.108.56.100",
        "91.108.56.101",
        "91.108.56.116",
        "91.108.56.126",
        "149.154.171.5",
        "91.108.56.102",
        "91.108.56.128",
        "91.108.56.151",
        "91.105.192.100",
    )

    fun allows(ip: String, port: Int): Boolean = port in setOf(80, 443, 5222) && ip in destinations

    fun underlayAddresses(): List<String> = destinations.sorted()
}
