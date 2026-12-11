package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.TunnelOptions

class WintunConfigBoundaryMatrixTest {
    @Test
    fun `adapter and tunnel names accept the full documented length boundary`() {
        val config = WintunConfig(
            adapterName = "a".repeat(128),
            tunnelType = "t".repeat(128),
        )

        assertEquals(128, config.adapterName.length)
        assertEquals(128, config.tunnelType.length)
    }

    @Test
    fun `adapter and tunnel names reject blank NUL and overlong values`() {
        listOf("", " ", "\t", "name\u0000suffix", "a".repeat(129)).forEach { name ->
            assertThrows(IllegalArgumentException::class.java) { WintunConfig(adapterName = name) }
            assertThrows(IllegalArgumentException::class.java) { WintunConfig(tunnelType = name) }
        }
    }

    @Test
    fun `MTU accepts inclusive lower and upper supported values`() {
        listOf(TunnelOptions.MIN_MTU, TunnelOptions.DEFAULT_MTU, TunnelOptions.MAX_MTU).forEach { mtu ->
            assertEquals(mtu, WintunConfig(mtu = mtu).mtu)
        }
    }

    @Test
    fun `MTU rejects values immediately beyond either supported boundary`() {
        listOf(TunnelOptions.MIN_MTU - 1, TunnelOptions.MAX_MTU + 1, 0, Int.MAX_VALUE).forEach { mtu ->
            assertThrows(IllegalArgumentException::class.java) { WintunConfig(mtu = mtu) }
        }
    }

    @Test
    fun `packet ring accepts inclusive bounds and interior powers of two`() {
        listOf(
            WintunConfig.MIN_PACKET_RING_CAPACITY,
            WintunConfig.MIN_PACKET_RING_CAPACITY * 2,
            WintunConfig.DEFAULT_PACKET_RING_CAPACITY,
            WintunConfig.MAX_PACKET_RING_CAPACITY / 2,
            WintunConfig.MAX_PACKET_RING_CAPACITY,
        ).forEach { capacity ->
            assertEquals(capacity, WintunConfig(packetRingCapacity = capacity).packetRingCapacity)
        }
    }

    @Test
    fun `packet ring rejects out of bounds and non power of two capacities`() {
        listOf(
            WintunConfig.MIN_PACKET_RING_CAPACITY - 1,
            WintunConfig.MIN_PACKET_RING_CAPACITY + 1,
            WintunConfig.MAX_PACKET_RING_CAPACITY - 1,
            WintunConfig.MAX_PACKET_RING_CAPACITY + 1,
            0L,
            Long.MAX_VALUE,
        ).forEach { capacity ->
            assertThrows(IllegalArgumentException::class.java) {
                WintunConfig(packetRingCapacity = capacity)
            }
        }
    }
}
