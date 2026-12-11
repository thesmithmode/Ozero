package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import java.nio.file.Path

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class WindowsAmneziaWarpProviderPreflightMatrixTest {
    private val provider = WindowsAmneziaWarpSessionProvider()

    @Test
    fun `install and recovery reject non Windows before any service or filesystem action`() {
        withPlatform("Linux") {
            assertThrows(IllegalStateException::class.java) {
                provider.installServiceTunnel("[Interface]\n[Peer]", "ozero123456789")
            }
            assertThrows(IllegalStateException::class.java) {
                provider.recoverServiceTunnel("ozero123456789")
            }
        }
    }

    @Test
    fun `Windows preflight rejects invalid identity and configuration before runtime access`() {
        withPlatform("Windows 11") {
            assertThrows(IllegalArgumentException::class.java) {
                provider.installServiceTunnel("[Interface]\n[Peer]", "invalid")
            }
            assertThrows(IllegalArgumentException::class.java) {
                provider.installServiceTunnel(" ", "ozero123456789")
            }
            assertThrows(IllegalArgumentException::class.java) {
                provider.installServiceTunnel("x".repeat(65_537), "ozero123456789")
            }
            assertThrows(IllegalArgumentException::class.java) {
                provider.recoverServiceTunnel("invalid")
            }
        }
    }

    @Test
    fun `routing transform rejects empty and oversized input before parsing sections`() {
        assertThrows(IllegalArgumentException::class.java) {
            provider.withRoutingTableDisabled("")
        }
        assertThrows(IllegalArgumentException::class.java) {
            provider.withRoutingTableDisabled("x".repeat(65_537))
        }
    }

    @Test
    fun `service executable parsing handles quoted paths with spaces and rejects ambiguous paths`() {
        val expected = Path.of("/ProgramData/Ozero/Warp Runtime/ozero123456789/amneziawg.exe")

        assertTrue(provider.isOwnedServiceBinary("\"$expected\" /service", expected))
        assertFalse(provider.isOwnedServiceBinary("$expected /service", expected))
        assertFalse(provider.isOwnedServiceBinary("", expected))
    }

    private fun withPlatform(osName: String, block: () -> Unit) {
        val originalOsName = System.getProperty("os.name")
        try {
            System.setProperty("os.name", osName)
            block()
        } finally {
            if (originalOsName == null) {
                System.clearProperty("os.name")
            } else {
                System.setProperty("os.name", originalOsName)
            }
        }
    }
}
