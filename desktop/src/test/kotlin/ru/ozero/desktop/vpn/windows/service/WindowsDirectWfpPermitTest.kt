package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard
import ru.ozero.desktop.vpn.windows.WindowsPreparedScopedPermit

class WindowsDirectWfpPermitTest {
    @Test
    fun `partial install is retained and original socket tuple remains reserved until cleanup`() {
        val events = mutableListOf<String>()
        val failure = IOException("install failed")
        var busy = true
        val socket = Socket(events)
        val permit = WindowsDirectWfpPermit { observed ->
            assertEquals(socket.flow, observed)
            object : WindowsPreparedScopedPermit {
                override fun install() {
                    events += "install"
                    throw failure
                }
                override fun close() {
                    events += "filter-close"
                    if (busy) throw IOException("filter busy")
                }
            }
        }
        val thrown = assertThrows(WindowsDirectFlowStartFailure::class.java) {
            WindowsDirectFlowLease.start(socket, permit)
        }
        assertSame(failure, thrown.cause)
        assertEquals(listOf("install", "shutdown", "filter-close"), events)
        busy = false
        thrown.retained.close()
        assertEquals(listOf("install", "shutdown", "filter-close", "filter-close", "socket-close"), events)
    }

    private class Socket(private val events: MutableList<String>) : WindowsDirectBoundSocket {
        override val flow = WindowsEgressGuard.DirectFlow(3, "192.168.1.10", 50_000, "8.8.8.8", 443, 6)
        override fun connect() {
            events += "connect"
        }
        override fun shutdown() {
            events += "shutdown"
        }
        override fun close() {
            events += "socket-close"
        }
    }
}
