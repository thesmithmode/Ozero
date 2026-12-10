package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsNetworkServiceHostPlatformGuardTest {
    @Test
    fun `service dispatcher refuses to load native Windows service bindings on other hosts`() {
        val previous = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "Linux")
            val failure = assertThrows(IllegalStateException::class.java) { WindowsNetworkServiceHost.run() }
            assertTrue(failure.message.orEmpty().contains("only run on Windows"))
        } finally {
            if (previous == null) System.clearProperty("os.name") else System.setProperty("os.name", previous)
        }
    }
}
