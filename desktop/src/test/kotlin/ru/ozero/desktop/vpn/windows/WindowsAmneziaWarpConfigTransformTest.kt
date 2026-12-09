package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsAmneziaWarpConfigTransformTest {
    private val provider = WindowsAmneziaWarpSessionProvider()

    @Test
    fun `route ownership directive is inserted before peer spacing with case insensitive sections`() {
        val input = "[interface]\nPrivateKey = synthetic\n\n[PEER]\nAllowedIPs = 0.0.0.0/0"

        assertEquals(
            "[interface]\nPrivateKey = synthetic\nTable = off\n\n[PEER]\nAllowedIPs = 0.0.0.0/0",
            provider.withRoutingTableDisabled(input),
        )
    }

    @Test
    fun `route transform rejects repeated interface sections and pre-interface peers`() {
        assertThrows(IllegalArgumentException::class.java) {
            provider.withRoutingTableDisabled("[Interface]\nAddress = 10.0.0.2\n[Interface]\n[Peer]")
        }
        assertThrows(IllegalArgumentException::class.java) {
            provider.withRoutingTableDisabled("[Peer]\nAllowedIPs = 0.0.0.0/0\n[Interface]")
        }
        assertThrows(IllegalArgumentException::class.java) {
            provider.withRoutingTableDisabled("[Interface]\n table = off \n[Peer]")
        }
    }

    @Test
    fun `route transform enforces its size limit after inserting the ownership directive`() {
        val prefix = "[Interface]\n[Peer]\n"
        val input = prefix + "x".repeat(65_536 - prefix.length)

        assertEquals(65_536, input.length)
        assertThrows(IllegalArgumentException::class.java) {
            provider.withRoutingTableDisabled(input)
        }
    }
}
