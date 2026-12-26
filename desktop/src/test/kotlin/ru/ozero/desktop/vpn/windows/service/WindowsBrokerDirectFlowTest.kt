package ru.ozero.desktop.vpn.windows.service

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsBrokerDirectFlowTest {
    @Test
    fun `flow closes data before its scoped control lease`() {
        val events = mutableListOf<String>()
        val pipe = FakePipe(events)
        val flow = WindowsBrokerDirectFlow(UUID.randomUUID(), UUID.randomUUID(), pipe) { pipe }
        flow.attach(FakeData(events))
        flow.close()
        flow.close()
        assertEquals(listOf("data-cancel", "data-release", "stop", "control-close"), events)
    }

    @Test
    fun `failed data release retains the stop and retries in order`() {
        val events = mutableListOf<String>()
        val data = FakeData(events).apply { failOnce = true }
        val pipe = FakePipe(events)
        val flow = WindowsBrokerDirectFlow(UUID.randomUUID(), UUID.randomUUID(), pipe) { pipe }
        flow.attach(data)
        assertThrows(IOException::class.java) { flow.close() }
        assertEquals(listOf("data-cancel", "data-release"), events)
        flow.close()
        assertEquals(listOf("data-cancel", "data-release", "data-cancel", "data-release", "stop", "control-close"), events)
    }

    private class FakePipe(private val events: MutableList<String>) : WindowsBrokerPipe {
        override fun exchange(request: WindowsNetworkBrokerProtocol.Request): WindowsNetworkBrokerProtocol.Response {
            check(request is WindowsNetworkBrokerProtocol.Request.StopDirect)
            events += "stop"
            return WindowsNetworkBrokerProtocol.Response(request.requestId, true)
        }
        override fun close() {
            events += "control-close"
        }
    }

    private class FakeData(private val events: MutableList<String>) : WindowsPacketClientChannel {
        override val input = DataInputStream(ByteArrayInputStream(byteArrayOf()))
        override val output = DataOutputStream(ByteArrayOutputStream())
        var failOnce = false
        override fun close() {
            events += "data-cancel"
        }
        override fun release() {
            events += "data-release"
            if (failOnce) {
                failOnce = false
                throw IOException("release pending")
            }
        }
    }
}
