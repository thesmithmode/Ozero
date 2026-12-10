package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WindowsNetworkBrokerClientDiagnosticMappingTest {
    @Test
    fun `pipe open diagnostics map known stages and strip untrusted details`() {
        val client = WindowsNetworkBrokerClient()

        assertEquals("broker-pipe-wait-started", map(client, "wait-pipe-entered"))
        assertEquals(
            "broker-pipe-wait-succeeded",
            map(client, "wait-pipe-returned succeeded=true win32Error=0 path=C:\\secret"),
        )
        assertEquals(
            "broker-pipe-wait-failed-win32-5",
            map(client, "wait-pipe-returned succeeded=false win32Error=5"),
        )
        assertEquals(
            "broker-pipe-wait-failed-win32-unknown",
            map(client, "wait-pipe-returned succeeded=false win32Error=999999999999"),
        )
        assertEquals(
            "broker-pipe-open-stage-unclassified",
            map(client, "arbitrary path=C:\\private\\pipe"),
        )
    }

    private fun map(client: WindowsNetworkBrokerClient, stage: String): String {
        val mapper = client.javaClass.declaredMethods.single { it.name == "safePipeOpenStage" }
        mapper.isAccessible = true
        return mapper.invoke(client, stage) as String
    }
}
