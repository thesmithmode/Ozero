package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsSharedBrokerPipeTest {
    @Test
    fun `network release keeps authenticated pipe alive until packet lease stops`() {
        val root = FakePipe()
        val shared = WindowsSharedBrokerPipe(root)
        val packet = shared.acquire()
        val network = shared.acquire()
        val request = WindowsNetworkBrokerProtocol.Request.Health(UUID.randomUUID(), UUID.randomUUID())
        network.exchange(request)
        network.close()
        assertEquals(0, root.closes)
        packet.exchange(request)
        packet.close()
        packet.close()
        assertEquals(1, root.closes)
        assertThrows(IllegalStateException::class.java) { shared.acquire() }
    }

    @Test
    fun `failure revokes every borrower and failed underlying close can be retried`() {
        val root = FakePipe().apply { closeFailures = 1 }
        val shared = WindowsSharedBrokerPipe(root)
        val packet = shared.acquire()
        val network = shared.acquire()
        val request = WindowsNetworkBrokerProtocol.Request.Health(UUID.randomUUID(), UUID.randomUUID())
        assertThrows(IllegalStateException::class.java) { network.abort() }
        assertThrows(IllegalStateException::class.java) { packet.exchange(request) }
        assertThrows(IllegalStateException::class.java) { shared.acquire() }
        network.abort()
        network.close()
        packet.close()
        assertEquals(2, root.closes)
    }

    private class FakePipe : WindowsBrokerPipe {
        var closes = 0
        var closeFailures = 0
        override fun exchange(request: WindowsNetworkBrokerProtocol.Request) =
            WindowsNetworkBrokerProtocol.Response(request.requestId, ok = true)
        override fun close() {
            closes++
            if (closeFailures > 0) {
                closeFailures--
                error("busy")
            }
        }
    }
}
