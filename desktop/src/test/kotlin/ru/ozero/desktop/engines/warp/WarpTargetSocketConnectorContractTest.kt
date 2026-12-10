package ru.ozero.desktop.engines.warp

import java.net.InetSocketAddress
import java.net.Socket
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarpTargetSocketConnectorContractTest {
    @Test
    fun `connector forwards requested target and timeout and returns its connection`() {
        val target = InetSocketAddress("149.154.175.50", 443)
        val socket = Socket()
        val connection = WarpTargetSocketConnection(target, socket)
        var receivedTarget: InetSocketAddress? = null
        var receivedTimeout: Int? = null
        val connector = WarpTargetSocketConnector { requestedTarget, timeoutMillis ->
            receivedTarget = requestedTarget
            receivedTimeout = timeoutMillis
            connection
        }

        val result = connector.connect(target, 4_321)

        assertSame(connection, result)
        assertEquals(target, receivedTarget)
        assertEquals(4_321, receivedTimeout)
        result.close()
        assertTrue(socket.isClosed)
    }

    @Test
    fun `default connector close does not close an independent connection`() {
        val socket = Socket()
        val connector = WarpTargetSocketConnector { target, _ ->
            WarpTargetSocketConnection(target, socket)
        }
        val connection = connector.connect(InetSocketAddress("149.154.175.50", 443), 1_000)

        connector.close()

        assertFalse(socket.isClosed)
        connection.close()
        assertTrue(socket.isClosed)
        connector.close()
    }
}
