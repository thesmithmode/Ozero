package ru.ozero.desktop.vpn.windows

import java.net.InetAddress
import java.nio.ByteBuffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsEgressGuardPrefixMaskBoundaryMatrixTest {
    @Test
    fun `IPv4 protected network boundaries marshal host order address and mask`() {
        ipv4Prefixes.forEach { prefix ->
            val filter = protectedNetworkFilter(prefix)
            val condition = remoteAddressCondition(filter)
            val pointer = checkNotNull(condition.value.pointer)
            val networkBytes = InetAddress.getByName(prefix.substringBefore('/')).address
            val expectedMask = expectedIpv4Mask(prefix.substringAfter('/').toInt())

            assertEquals(0x100, condition.type, prefix)
            assertEquals(ByteBuffer.wrap(networkBytes).int, pointer.getInt(0L), prefix)
            assertEquals(ByteBuffer.wrap(expectedMask).int, pointer.getInt(4L), prefix)
            assertTrue(filter.label.endsWith("$prefix outside tunnel"), prefix)
        }
    }

    @Test
    fun `IPv6 protected network boundaries marshal exact address and prefix length`() {
        ipv6Prefixes.forEach { prefix ->
            val filter = protectedNetworkFilter(prefix)
            val condition = remoteAddressCondition(filter)
            val pointer = checkNotNull(condition.value.pointer)
            val addressBytes = InetAddress.getByName(prefix.substringBefore('/')).address

            assertEquals(0x101, condition.type, prefix)
            assertEquals(addressBytes.toList(), pointer.getByteArray(0L, 16).toList(), prefix)
            assertEquals(prefix.substringAfter('/').toInt(), pointer.getByte(16L).toInt() and 0xFF, prefix)
            assertTrue(filter.label.endsWith("$prefix outside tunnel"), prefix)
        }
    }

    private fun protectedNetworkFilter(prefix: String): WindowsEgressGuard.FilterSpec =
        WindowsEgressGuard.buildFiltersForTest(
            tunnelInterfaceIndex = 7,
            permittedEgressInterfaceIndices = emptyList(),
            bypassEndpoints = emptyList(),
            protectedNetworks = listOf(prefix),
            interfaceLuidResolver = { it.toLong() },
        ).single { it.label.startsWith("block routed network ") }

    private fun remoteAddressCondition(filter: WindowsEgressGuard.FilterSpec) =
        filter.conditions.single { it.fieldKey.toString() == REMOTE_ADDRESS_CONDITION }

    private fun expectedIpv4Mask(prefix: Int): ByteArray = ByteArray(4) { index ->
        val remaining = prefix - index * 8
        when {
            remaining >= 8 -> 0xFF.toByte()
            remaining <= 0 -> 0
            else -> (0xFF shl (8 - remaining)).toByte()
        }
    }

    private companion object {
        const val REMOTE_ADDRESS_CONDITION = "b235ae9a-1d64-49b8-a44c-5ff3d9095045"

        val ipv4Prefixes = listOf(
            "0.0.0.0/0",
            "128.0.0.0/1",
            "10.0.0.0/7",
            "10.0.0.0/8",
            "10.0.0.0/9",
            "172.16.0.0/15",
            "172.16.0.0/16",
            "172.16.0.0/17",
            "192.168.0.0/23",
            "192.168.0.0/24",
            "192.168.0.0/25",
            "192.168.1.0/31",
            "192.168.1.1/32",
        )

        val ipv6Prefixes = listOf(
            "::/0",
            "8000::/1",
            "2000::/7",
            "2000::/8",
            "2000::/9",
            "2001:db8::/63",
            "2001:db8::/64",
            "2001:db8::/65",
            "2001:db8::/127",
            "2001:db8::1/128",
        )
    }
}
