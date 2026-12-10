package ru.ozero.desktop.engines.warp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopWarpEgressTargetMatrixTest {
    @Test
    fun `accepts interface name boundaries and case insensitive prefix`() {
        listOf("ozero", "OZERO", "ozero0", "ozero123456789").forEach { name ->
            assertEquals(name, target(interfaceName = name).interfaceName)
        }
    }

    @Test
    fun `rejects invalid interface names`() {
        listOf("", "tun0", "ozero interface", "ozero/0", "ozero1234567890", "xozero").forEach { name ->
            assertThrows(IllegalArgumentException::class.java) { target(interfaceName = name) }
        }
    }

    @Test
    fun `accepts inclusive mtu bounds and rejects values outside them`() {
        assertEquals(576, target(mtu = 576).mtu)
        assertEquals(9000, target(mtu = 9000).mtu)
        listOf(575, 9001).forEach { mtu ->
            assertThrows(IllegalArgumentException::class.java) { target(mtu = mtu) }
        }
    }

    @Test
    fun `requires nonempty addresses and upstream hosts`() {
        assertThrows(IllegalArgumentException::class.java) { target(addresses = emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { target(upstreamHosts = emptyList()) }
        assertEquals(listOf("100.64.0.2/32"), target().addresses)
        assertEquals(listOf("149.154.175.50"), target().upstreamHosts)
    }

    @Test
    fun `accepts absent or canonical helper lease identity only`() {
        val id = "49889d8a-0d8c-4959-bfb2-774143ba948c"
        assertEquals(null, target(parentHelperLeaseId = null).parentHelperLeaseId)
        assertEquals(id, target(parentHelperLeaseId = id).parentHelperLeaseId)
        listOf("", "not-a-uuid", id.uppercase()).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                target(parentHelperLeaseId = invalid)
            }
        }
    }

    @Test
    fun `requires ready target but retains handshake state separately`() {
        assertThrows(IllegalArgumentException::class.java) { target(ready = false) }
        assertTrue(target(ready = true, peerHandshakeConfirmed = true).ready)
        assertFalse(target(ready = true, peerHandshakeConfirmed = false).peerHandshakeConfirmed)
    }

    private fun target(
        interfaceName: String = "ozero0",
        mtu: Int = 1420,
        addresses: List<String> = listOf("100.64.0.2/32"),
        upstreamHosts: List<String> = listOf("149.154.175.50"),
        parentHelperLeaseId: String? = null,
        ready: Boolean = true,
        peerHandshakeConfirmed: Boolean = false,
    ) = DesktopWarpEgressTarget(
        interfaceName = interfaceName,
        mtu = mtu,
        addresses = addresses,
        upstreamHosts = upstreamHosts,
        parentHelperLeaseId = parentHelperLeaseId,
        ready = ready,
        peerHandshakeConfirmed = peerHandshakeConfirmed,
    )
}
