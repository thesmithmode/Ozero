package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WarpTargetSocketConnectionTest {
    @Test
    fun `lease is closed even when socket close fails`() {
        val socketFailure = IOException("socket close failed")
        val socket = FailingSocket(listOf(socketFailure))
        val lease = FailingLease(emptyList())
        val connection = connection(socket, lease)

        assertSame(socketFailure, assertThrows(IOException::class.java) { connection.close() })

        assertEquals(1, socket.closeCalls)
        assertEquals(1, lease.closeCalls)
        connection.close()
        assertEquals(2, socket.closeCalls)
        assertEquals(1, lease.closeCalls)
    }

    @Test
    fun `lease cleanup is attempted after socket failure and both failures are preserved for retry`() {
        val socketFailure = IOException("socket close failed")
        val leaseFailure = IOException("route cleanup failed")
        val socket = FailingSocket(listOf(socketFailure))
        val lease = FailingLease(listOf(leaseFailure))
        val connection = connection(socket, lease)

        val failure = assertThrows(IOException::class.java) { connection.close() }

        assertSame(socketFailure, failure)
        assertEquals(listOf(leaseFailure), failure.suppressed.toList())
        assertEquals(1, socket.closeCalls)
        assertEquals(1, lease.closeCalls)

        connection.close()

        assertEquals(2, socket.closeCalls)
        assertEquals(2, lease.closeCalls)
        connection.close()
        assertEquals(2, socket.closeCalls)
        assertEquals(2, lease.closeCalls)
    }

    @Test
    fun `route cleanup failure is retried without reclosing a successfully closed socket`() {
        val leaseFailure = IOException("route cleanup failed")
        val socket = FailingSocket(emptyList())
        val lease = FailingLease(listOf(leaseFailure))
        val connection = connection(socket, lease)

        assertSame(leaseFailure, assertThrows(IOException::class.java) { connection.close() })
        assertEquals(1, socket.closeCalls)
        assertEquals(1, lease.closeCalls)

        connection.close()

        assertEquals(1, socket.closeCalls)
        assertEquals(2, lease.closeCalls)
    }

    private fun connection(socket: Socket, lease: AutoCloseable) = WarpTargetSocketConnection(
        InetSocketAddress("149.154.175.50", 443),
        socket,
        lease,
    )

    private class FailingSocket(private val failures: List<IOException>) : Socket() {
        var closeCalls = 0
            private set

        override fun close() {
            val call = closeCalls++
            if (call < failures.size) throw failures[call]
        }
    }

    private class FailingLease(private val failures: List<IOException>) : AutoCloseable {
        var closeCalls = 0
            private set

        override fun close() {
            val call = closeCalls++
            if (call < failures.size) throw failures[call]
        }
    }
}
