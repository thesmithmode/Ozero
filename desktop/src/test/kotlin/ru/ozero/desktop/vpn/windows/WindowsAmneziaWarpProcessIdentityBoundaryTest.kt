package ru.ozero.desktop.vpn.windows

import java.io.IOException
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsAmneziaWarpProcessIdentityBoundaryTest {
    private val provider = WindowsAmneziaWarpSessionProvider()

    @Test
    fun `SCM startup pending identity needs a positive process and stopped status needs zero`() {
        val pending = WindowsAmneziaWarpServiceStatus().apply {
            currentState = 2
            processId = 4321
        }
        val stoppedWithProcess = WindowsAmneziaWarpServiceStatus().apply {
            currentState = 1
            processId = 4321
        }
        val runningWithoutProcess = WindowsAmneziaWarpServiceStatus().apply {
            currentState = 4
            processId = 0
        }

        assertEquals(4321, WindowsAmneziaWarpServiceProcessIdentity.processId(pending))
        assertTrue(WindowsAmneziaWarpServiceProcessIdentity.requireSameRunningProcess(4321, pending))
        assertThrows(IOException::class.java) {
            WindowsAmneziaWarpServiceProcessIdentity.processId(stoppedWithProcess)
        }
        assertThrows(IOException::class.java) {
            WindowsAmneziaWarpServiceProcessIdentity.processId(runningWithoutProcess)
        }
    }

    @Test
    fun `owned service binary comparison normalizes paths and rejects invalid path text`() {
        val expected = Path.of("/ProgramData/Ozero/WarpRuntime/ozero123456789/amneziawg.exe")
        val equivalent = "/ProgramData/Ozero/WarpRuntime/ozero123456789/sub/../amneziawg.exe"

        assertTrue(provider.isOwnedServiceBinary("$equivalent /tunnelservice", expected))
        assertFalse(provider.isOwnedServiceBinary("relative/amneziawg.exe /tunnelservice", expected))
        assertFalse(provider.isOwnedServiceBinary("\u0000 /tunnelservice", expected))
    }
}
