package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

class WindowsAmneziaWarpSessionProviderTest {
    private val provider = WindowsAmneziaWarpSessionProvider()

    @Test
    fun `runtime ACL reset and fixed SID protection are separate ordered commands`() {
        assertEquals(
            listOf(
                listOf("/reset"),
                listOf(
                    "/inheritance:r",
                    "/grant:r",
                    "*S-1-5-18:(OI)(CI)F",
                    "*S-1-5-32-544:(OI)(CI)F",
                ),
                listOf("/verify"),
            ),
            provider.runtimeAclCommandArguments(),
        )
    }

    @Test
    fun `service recovery only removes tunnel service owned by its protected runtime binary`() {
        val ownedBinary = Path.of("/ProgramData/Ozero/WarpRuntime/ozero123456789/amneziawg.exe")

        assertTrue(provider.isOwnedServiceBinary("\"$ownedBinary\" /tunnelservice", ownedBinary))
        assertTrue(provider.isOwnedServiceBinary("$ownedBinary /tunnelservice", ownedBinary))
        assertFalse(
            provider.isOwnedServiceBinary(
                "\"/Temp/attacker/amneziawg.exe\" /tunnelservice",
                ownedBinary,
            ),
        )
        assertFalse(provider.isOwnedServiceBinary("\"$ownedBinary.evil\" /tunnelservice", ownedBinary))
    }

    @Test
    fun `routing is delegated to the guarded Windows route lease`() {
        val config = """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            DNS = 1.1.1.1

            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
        """.trimIndent()

        val updated = provider.withRoutingTableDisabled(config)

        assertTrue(updated.contains("Table = off"))
        assertTrue(updated.indexOf("Table = off") < updated.indexOf("[Peer]"))
        assertTrue(updated.contains("AllowedIPs = 0.0.0.0/0"))
    }

    @Test
    fun `routing override and malformed section layout are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            provider.withRoutingTableDisabled("[Interface]\nTable = auto\n[Peer]\nAllowedIPs = 0.0.0.0/0")
        }
        assertThrows(IllegalArgumentException::class.java) {
            provider.withRoutingTableDisabled("[Peer]\nAllowedIPs = 0.0.0.0/0")
        }
    }
}
