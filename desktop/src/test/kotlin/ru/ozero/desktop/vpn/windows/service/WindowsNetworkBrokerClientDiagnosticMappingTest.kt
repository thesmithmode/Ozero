package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WindowsNetworkBrokerClientDiagnosticMappingTest {
    @Test
    fun `pipe open diagnostics map known stages and strip untrusted details`() {
        assertEquals("broker-pipe-wait-started", safePipeOpenStage("wait-pipe-entered"))
        assertEquals(
            "broker-pipe-wait-succeeded",
            safePipeOpenStage("wait-pipe-returned succeeded=true win32Error=0 path=C:\\secret"),
        )
        assertEquals(
            "broker-pipe-wait-failed-win32-5",
            safePipeOpenStage("wait-pipe-returned succeeded=false win32Error=5"),
        )
        assertEquals(
            "broker-pipe-wait-failed-win32-unknown",
            safePipeOpenStage("wait-pipe-returned succeeded=false win32Error=999999999999"),
        )
        assertEquals(
            "broker-pipe-open-stage-unclassified",
            safePipeOpenStage("arbitrary path=C:\\private\\pipe"),
        )
    }
}
