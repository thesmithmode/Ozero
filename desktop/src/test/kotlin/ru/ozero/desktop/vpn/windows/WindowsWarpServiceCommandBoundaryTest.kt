package ru.ozero.desktop.vpn.windows

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsWarpServiceCommandBoundaryTest {
    private val provider = WindowsAmneziaWarpSessionProvider()

    @Test
    fun `service ownership requires a complete executable token`() {
        val executable = Path.of("warp runtime", "amneziawg.exe").toAbsolutePath().normalize()
        assertTrue(provider.isOwnedServiceBinary("  \"$executable\" /tunnelservice  ", executable))
        assertTrue(provider.isOwnedServiceBinary("\"$executable\"", executable))
        assertFalse(provider.isOwnedServiceBinary("\"$executable", executable))
        assertFalse(provider.isOwnedServiceBinary("\"$executable\"suffix /tunnelservice", executable))
        assertFalse(provider.isOwnedServiceBinary("\"$executable.evil\" /tunnelservice", executable))
    }

    @Test
    fun `unquoted executable token ends at whitespace and cannot contain quotes`() {
        val executable = Path.of("amneziawg.exe")
        assertTrue(provider.isOwnedServiceBinary("amneziawg.exe\t/tunnelservice", executable))
        assertFalse(provider.isOwnedServiceBinary("amneziawg.exe\" /tunnelservice", executable))
        assertFalse(provider.isOwnedServiceBinary("amneziawg.exe.evil /tunnelservice", executable))
    }
}
