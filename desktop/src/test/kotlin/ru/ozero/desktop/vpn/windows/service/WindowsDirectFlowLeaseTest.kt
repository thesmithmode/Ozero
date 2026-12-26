package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard

class WindowsDirectFlowLeaseTest {
    @Test
    fun `port remains bound until the permit is removed even after shutdown`() {
        val events = mutableListOf<String>()
        val socket = Socket(events)
        var fail = true
        val lease = WindowsDirectFlowLease.start(
            socket,
            Permit(
                close = {
                    events += "permit-close"
                    if (fail) throw IOException("filter busy")
                },
            ),
        )
        assertThrows(IOException::class.java) { lease.close() }
        assertEquals(listOf("connect", "shutdown", "permit-close"), events)
        fail = false
        lease.close()
        lease.close()
        assertEquals(listOf("connect", "shutdown", "permit-close", "permit-close", "socket-close"), events)
    }

    @Test
    fun `failed permit install retains socket while a partial filter remains`() {
        val events = mutableListOf<String>()
        val socket = Socket(events)
        val cause = IOException("install failed")
        var permitBusy = true
        val failure = assertThrows(WindowsDirectFlowStartFailure::class.java) {
            WindowsDirectFlowLease.start(
                socket,
                Permit(
                    install = { throw cause },
                    close = {
                        events += "permit-close"
                        if (permitBusy) throw IOException("filter busy")
                    },
                ),
            )
        }
        assertSame(cause, failure.cause)
        assertEquals(listOf("shutdown", "permit-close"), events)
        permitBusy = false
        failure.retained.close()
        assertEquals(listOf("shutdown", "permit-close", "permit-close", "socket-close"), events)
    }

    @Test
    fun `failed connect revokes the permit before releasing the socket`() {
        val events = mutableListOf<String>()
        val failure = IOException("connect failed")
        val socket = Socket(events).apply { connectFailure = failure }
        assertSame(
            failure,
            assertThrows(IOException::class.java) {
                WindowsDirectFlowLease.start(socket, Permit(close = { events += "permit-close" }))
            },
        )
        assertEquals(listOf("connect", "shutdown", "permit-close", "socket-close"), events)
    }

    @Test
    fun `shutdown failure still attempts to revoke the permit before freeing the port`() {
        val events = mutableListOf<String>()
        val socket = Socket(events).apply { shutdownFailure = IOException("shutdown failed") }
        val lease = WindowsDirectFlowLease.start(socket, Permit(close = { events += "permit-close" }))
        assertThrows(IOException::class.java) { lease.close() }
        lease.close()
        assertEquals(listOf("connect", "shutdown", "permit-close", "socket-close"), events)
    }

    private class Socket(private val events: MutableList<String>) : WindowsDirectBoundSocket {
        override val flow = WindowsEgressGuard.DirectFlow(3, "192.168.1.10", 50_000, "8.8.8.8", 443, 6)
        var connectFailure: Throwable? = null
        var shutdownFailure: Throwable? = null
        override fun connect() {
            events += "connect"
            connectFailure?.let { throw it }
        }
        override fun shutdown() {
            events += "shutdown"
            shutdownFailure?.let { throw it }
        }
        override fun close() {
            events += "socket-close"
        }
    }

    private class Permit(
        private val install: () -> Unit = {},
        private val close: () -> Unit,
    ) : WindowsDirectPermit {
        override fun install(socket: WindowsDirectBoundSocket) = install()
        override fun close() = close.invoke()
    }
}
