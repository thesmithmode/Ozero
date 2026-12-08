package ru.ozero.desktop.vpn.forwarder

import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.ProxyEngineSession

class HevSocksTunnelTest {
    @Test
    fun `runtime resolution failure closes the proxy session`() {
        val closeCalls = AtomicInteger()
        val session = ProxyEngineSession("127.0.0.1", 1080) { closeCalls.incrementAndGet() }

        val failure = assertThrows(IllegalStateException::class.java) {
            HevSocksTunnel.startWithRuntime(
                session,
                HevPrivilegedProvider { error("Provider must not start") },
                HevSocksTunnelConfig(),
                null,
            ) { throw IllegalStateException("Synthetic runtime resolution failure") }
        }

        assertEquals("Synthetic runtime resolution failure", failure.message)
        assertEquals(1, closeCalls.get())
    }
}
