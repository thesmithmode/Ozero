package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsUnderlayPhysicalInterfaceValidationTest {
    @Test
    fun `underlay flow rejects an interface index absent from the host`() {
        val flow = WindowsEgressGuard.UnderlayFlow(
            interfaceIndex = Int.MAX_VALUE,
            localAddress = "192.168.10.20",
            localPort = 51_234,
            remoteAddress = "149.154.175.50",
            remotePort = 443,
        )

        assertThrows(IllegalArgumentException::class.java) { flow.validatePhysicalInterface() }
    }
}
