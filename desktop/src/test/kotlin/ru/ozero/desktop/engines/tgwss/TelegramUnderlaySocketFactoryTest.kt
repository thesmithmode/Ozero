package ru.ozero.desktop.engines.tgwss

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TelegramUnderlaySocketFactoryTest {
    @Test
    fun `delegates a resolved endpoint and applies options set before connect`() {
        val destination = InetSocketAddress(InetAddress.getByAddress(byteArrayOf(149.toByte(), 154.toByte(), 175.toByte(), 50)), 443)
        val delegate = RecordingSocket()
        var observedDestination: InetSocketAddress? = null
        var observedTimeout = -1
        val factory = TelegramUnderlaySocketFactory { address, timeout ->
            observedDestination = address
            observedTimeout = timeout
            delegate
        }
        val socket = factory.createSocket()
        socket.soTimeout = 257
        socket.tcpNoDelay = true
        socket.keepAlive = true

        socket.connect(destination, 1234)

        assertEquals(destination, observedDestination)
        assertEquals(1234, observedTimeout)
        assertEquals(257, delegate.readTimeout)
        assertTrue(delegate.noDelay)
        assertTrue(delegate.keepAliveEnabled)
        socket.outputStream.write(byteArrayOf(7, 8))
        assertArrayEquals(byteArrayOf(7, 8), delegate.output.toByteArray())
        assertArrayEquals(byteArrayOf(3, 4), socket.inputStream.readBytes())
        socket.close()
        assertTrue(delegate.closed)
    }

    @Test
    fun `rejects unresolved destinations and caller selected local bindings`() {
        var invoked = false
        val factory = TelegramUnderlaySocketFactory { _, _ ->
            invoked = true
            RecordingSocket()
        }
        val socket = factory.createSocket()
        assertThrows(IOException::class.java) {
            socket.connect(InetSocketAddress.createUnresolved("kws1.web.telegram.org", 443), 100)
        }
        socket.close()
        assertFalse(invoked)

        assertThrows(IOException::class.java) {
            factory.createSocket(
                InetAddress.getByAddress(byteArrayOf(149.toByte(), 154.toByte(), 175.toByte(), 50)),
                443,
                InetAddress.getLoopbackAddress(),
                0,
            )
        }
        assertFalse(invoked)
    }

    @Test
    fun `closes a connected delegate if applying pending options fails`() {
        val delegate = RecordingSocket(failSettingTimeout = true)
        val factory = TelegramUnderlaySocketFactory { _, _ -> delegate }

        assertThrows(IOException::class.java) {
            factory.createSocket("149.154.175.50", 443)
        }

        assertTrue(delegate.closed)
    }

    private class RecordingSocket(
        private val failSettingTimeout: Boolean = false,
    ) : Socket() {
        var readTimeout = 0
        var noDelay = false
        var keepAliveEnabled = false
        var closed = false
        val output = ByteArrayOutputStream()

        override fun setSoTimeout(timeout: Int) {
            if (failSettingTimeout) throw IOException("test socket option failure")
            readTimeout = timeout
        }

        override fun getSoTimeout(): Int = readTimeout

        override fun setTcpNoDelay(on: Boolean) {
            noDelay = on
        }

        override fun getTcpNoDelay(): Boolean = noDelay

        override fun setKeepAlive(on: Boolean) {
            keepAliveEnabled = on
        }

        override fun getKeepAlive(): Boolean = keepAliveEnabled

        override fun getInputStream() = ByteArrayInputStream(byteArrayOf(3, 4))

        override fun getOutputStream() = output

        override fun close() {
            closed = true
        }

        override fun connect(endpoint: SocketAddress?, timeout: Int) = Unit
    }
}
