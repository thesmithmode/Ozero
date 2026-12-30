package ru.ozero.desktop.vpn.windows

import java.net.InetAddress
import java.nio.ByteBuffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsEgressGuardFilterCompositionTest {
    @Test
    fun `filter construction preserves policy and interface resolution order`() {
        val resolved = mutableListOf<Int>()
        val filters = WindowsEgressGuard.buildFiltersForTest(
            tunnelInterfaceIndex = 7,
            permittedEgressInterfaceIndices = listOf(3),
            bypassEndpoints = listOf(WindowsEgressGuard.BypassEndpoint("1.1.1.1", 2, true)),
            protectedNetworks = listOf("10.20.0.0/16"),
            interfaceLuidResolver = {
                resolved.add(it)
                it.toLong()
            },
            warpTelegramEndpoints = listOf(WindowsEgressGuard.WarpTelegramEndpoint("149.154.175.50", 12)),
        )
        assertEquals(listOf(7, 3, 3, 3, 3, 12, 2, 2), resolved)
        assertEquals(
            listOf(
                "permit tunnel IPv4", "permit bridge egress interface 3 IPv4", "permit loopback IPv4",
                "permit tunnel TCP/UDP IPv4", "permit bridge TCP/UDP egress interface 3 IPv4",
                "permit TCP/UDP loopback IPv4", "permit tunnel IPv6", "permit bridge egress interface 3 IPv6",
                "permit loopback IPv6", "permit tunnel TCP/UDP IPv6",
                "permit bridge TCP/UDP egress interface 3 IPv6", "permit TCP/UDP loopback IPv6",
                "block unleased WARP scoped TCP on interface 12", "permit upstream 1.1.1.1 on interface 2",
                "permit upstream TCP/UDP 1.1.1.1 on interface 2",
                "block routed network 10.20.0.0/16 outside tunnel",
                "block routed TCP/UDP network 10.20.0.0/16 outside tunnel",
            ),
            filters.map { it.label },
        )
    }

    @Test
    fun `combined dual stack policy scopes tunnel bridge endpoint WARP and protected network filters`() {
        val filters = WindowsEgressGuard.buildFiltersForTest(
            tunnelInterfaceIndex = 7,
            permittedEgressInterfaceIndices = listOf(3, 4),
            bypassEndpoints = listOf(
                WindowsEgressGuard.BypassEndpoint("1.1.1.1", 2, hardwareInterface = true),
                WindowsEgressGuard.BypassEndpoint("2606:4700:4700::1111", 5, hardwareInterface = true),
            ),
            protectedNetworks = listOf("10.20.0.0/16", "2001:db8:1234::/48"),
            interfaceLuidResolver = { it.toLong() + 1_000 },
            warpTelegramEndpoints = listOf(
                WindowsEgressGuard.WarpTelegramEndpoint("149.154.175.50", 12),
                WindowsEgressGuard.WarpTelegramEndpoint("91.108.4.1", 12),
            ),
        )

        assertEquals(26, filters.size)
        assertEquals(WindowsEgressGuard.FWP_ACTION_PERMIT, filters.single { it.label == "permit tunnel IPv4" }.action)
        assertEquals(WindowsEgressGuard.FWP_ACTION_PERMIT, filters.single { it.label == "permit tunnel IPv6" }.action)
        assertFalse(filters.any { it.label.startsWith("block non-tunnel") })

        listOf(3, 4).forEach { interfaceIndex ->
            val interfaceFilters = filters.filter { it.label.contains("bridge egress interface $interfaceIndex") }
            val transportFilters = filters.filter {
                it.label.contains("bridge TCP/UDP egress interface $interfaceIndex")
            }
            assertEquals(2, interfaceFilters.size)
            assertEquals(2, transportFilters.size)
            (interfaceFilters + transportFilters).forEach { filter ->
                assertEquals(WindowsEgressGuard.FWP_ACTION_PERMIT, filter.action)
                assertEquals(interfaceIndex + 1_000L, interfaceLuid(filter))
            }
        }

        listOf(
            "1.1.1.1" to 2,
            "2606:4700:4700::1111" to 5,
        ).forEach { (address, interfaceIndex) ->
            val endpointFilters = filters.filter {
                it.label.startsWith("permit upstream") &&
                    it.label.contains("$address on interface $interfaceIndex")
            }
            assertEquals(2, endpointFilters.size)
            assertTrue(endpointFilters.all { it.action == WindowsEgressGuard.FWP_ACTION_PERMIT })
            assertTrue(endpointFilters.all { interfaceLuid(it) == interfaceIndex + 1_000L })
            assertTrue(endpointFilters.all { hasRemoteAddress(it, address) })
        }

        listOf("149.154.175.50", "91.108.4.1").forEach { address ->
            val deny = filters.single {
                it.label == "block unleased WARP scoped TCP on interface 12" && hasRemoteAddress(it, address)
            }
            assertEquals(WindowsEgressGuard.FWP_ACTION_BLOCK, deny.action)
            assertEquals(3, deny.weight)
            assertEquals(1_012L, interfaceLuid(deny))
        }

        listOf("10.20.0.0/16", "2001:db8:1234::/48").forEach { prefix ->
            val blocks = filters.filter { it.label.contains("$prefix outside tunnel") }
            assertEquals(2, blocks.size)
            assertTrue(blocks.all { it.action == WindowsEgressGuard.FWP_ACTION_BLOCK })
            assertTrue(blocks.all { interfaceLuid(it) == 1_007L })
        }
    }

    @Test
    fun `transfer guard permits only loopback and blocks both IP families at packet layers`() {
        val filters = WindowsEgressGuard.buildTransferFiltersForTest()
        assertEquals(8, filters.size)
        for (family in listOf(4, 6)) {
            val familyFilters = filters.filter { it.label.endsWith("IPv$family") }
            assertEquals(2, familyFilters.count { it.action == WindowsEgressGuard.FWP_ACTION_PERMIT })
            assertEquals(2, familyFilters.count { it.action == WindowsEgressGuard.FWP_ACTION_BLOCK })
            assertTrue(
                familyFilters.all { filter ->
                    filter.conditions.none { it.fieldKey.toString() == INTERFACE_CONDITION }
                },
            )
            assertTrue(
                familyFilters.all { filter ->
                    filter.conditions.none { it.fieldKey.toString() == REMOTE_ADDRESS_CONDITION }
                },
            )
        }
    }

    private fun interfaceLuid(filter: WindowsEgressGuard.FilterSpec): Long = filter.conditions
        .single { it.fieldKey.toString() == INTERFACE_CONDITION }
        .value.pointer!!.getLong(0L)

    private fun hasRemoteAddress(filter: WindowsEgressGuard.FilterSpec, address: String): Boolean {
        val expected = InetAddress.getByName(address).address
        val condition = filter.conditions.single { it.fieldKey.toString() == REMOTE_ADDRESS_CONDITION }
        return when (val mask = condition.retained.single()) {
            is WindowsWfpNative.V4AddressMask ->
                mask.address == ByteBuffer.wrap(expected).int && mask.mask == -1
            is WindowsWfpNative.V6AddressMask ->
                expected.contentEquals(mask.address) && (mask.prefixLength.toInt() and 0xFF) == 128
            else -> false
        }
    }

    private companion object {
        const val INTERFACE_CONDITION = "4cd62a49-59c3-4969-b7f3-bda5d32890a4"
        const val REMOTE_ADDRESS_CONDITION = "b235ae9a-1d64-49b8-a44c-5ff3d9095045"
    }
}
