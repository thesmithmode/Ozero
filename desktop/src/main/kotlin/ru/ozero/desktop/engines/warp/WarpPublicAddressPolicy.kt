package ru.ozero.desktop.engines.warp

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

internal object WarpPublicAddressPolicy {
    private val BLOCKED_IPV4_NETWORKS = listOf(
        byteArrayOf(0, 0, 0, 0) to 8,
        byteArrayOf(10, 0, 0, 0) to 8,
        byteArrayOf(100, 64, 0, 0) to 10,
        byteArrayOf(127, 0, 0, 0) to 8,
        byteArrayOf(169.toByte(), 254.toByte(), 0, 0) to 16,
        byteArrayOf(172.toByte(), 16, 0, 0) to 12,
        byteArrayOf(192.toByte(), 0, 0, 0) to 24,
        byteArrayOf(192.toByte(), 0, 2, 0) to 24,
        byteArrayOf(192.toByte(), 88.toByte(), 99, 0) to 24,
        byteArrayOf(192.toByte(), 168.toByte(), 0, 0) to 16,
        byteArrayOf(198.toByte(), 18, 0, 0) to 15,
        byteArrayOf(198.toByte(), 51, 100, 0) to 24,
        byteArrayOf(203.toByte(), 0, 113, 0) to 24,
        byteArrayOf(224.toByte(), 0, 0, 0) to 4,
        byteArrayOf(240.toByte(), 0, 0, 0) to 4,
    )

    fun isPublicUnicast(address: InetAddress): Boolean = when (address) {
        is Inet4Address -> {
            val bytes = address.address
            !address.isAnyLocalAddress &&
                !address.isLoopbackAddress &&
                !address.isLinkLocalAddress &&
                !address.isSiteLocalAddress &&
                BLOCKED_IPV4_NETWORKS.none { (network, prefix) -> matches(bytes, network, prefix) }
        }
        // Only 2000::/3 enters the IPv6 tunnel. This prefix excludes unspecified,
        // loopback, link-local, site-local and multicast addresses.
        is Inet6Address -> (address.address[0].toInt() and 0xe0) == 0x20
        else -> false
    }

    private fun matches(address: ByteArray, network: ByteArray, prefixBits: Int): Boolean {
        if (address.size != network.size) return false
        val fullBytes = prefixBits / Byte.SIZE_BITS
        val remainingBits = prefixBits % Byte.SIZE_BITS
        for (index in 0 until fullBytes) if (address[index] != network[index]) return false
        if (remainingBits == 0) return true
        val mask = (0xff shl (Byte.SIZE_BITS - remainingBits)) and 0xff
        return (address[fullBytes].toInt() and mask) == (network[fullBytes].toInt() and mask)
    }
}
