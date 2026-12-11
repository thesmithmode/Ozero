package ru.ozero.desktop.vpn.windows

import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

class WindowsAmneziaWarpInspectorValidationTest {
    @Test
    fun `invalid SCM service names fail before native access`() {
        val invalidNames = listOf(
            "",
            "AmneziaWGTunnel",
            "AmneziaWG\$ozero123456789",
            "AmneziaWGTunnel\$invalid",
            "AmneziaWGTunnel\$ozero123456789\$extra",
            "WireGuardTunnel\$ozero12345678!",
        )

        invalidNames.forEach { name ->
            assertThrows(IllegalArgumentException::class.java) {
                WindowsAmneziaWarpServiceProcessInspector.queryWindowsServiceBinaryPath(name)
            }
            assertThrows(IllegalArgumentException::class.java) {
                WindowsAmneziaWarpServiceProcessInspector.captureOwnedServiceProcess(
                    name,
                    Path.of("C:/ProgramData/Ozero/WarpRuntime/ozero123456789/amneziawg.exe"),
                )
            }
        }
    }

    @Test
    fun `SCM handle predicate accepts only non null nonzero handles`() {
        assertFalse(WindowsAmneziaWarpServiceProcessInspector.validHandle(null))
        assertFalse(WindowsAmneziaWarpServiceProcessInspector.validHandle(Pointer.NULL))
        assertTrue(WindowsAmneziaWarpServiceProcessInspector.validHandle(Pointer(1)))
    }

    @Test
    fun `owned executable parser handles quoted and unquoted command forms safely`() {
        val provider = WindowsAmneziaWarpSessionProvider()
        val expected = Path.of("/ProgramData/Ozero/WarpRuntime/ozero123456789/amneziawg.exe")

        assertTrue(provider.isOwnedServiceBinary("  \"$expected\" /service  ", expected))
        assertTrue(provider.isOwnedServiceBinary(expected.toString(), expected))
        assertFalse(provider.isOwnedServiceBinary("\"/ProgramData/other.exe\" /service", expected))
        assertFalse(provider.isOwnedServiceBinary("/ProgramData/other.exe /service", expected))
        assertFalse(provider.isOwnedServiceBinary("\"/ProgramData/Ozero/WarpRuntime", expected))
        assertFalse(provider.isOwnedServiceBinary("\u0000", expected))
    }
}
