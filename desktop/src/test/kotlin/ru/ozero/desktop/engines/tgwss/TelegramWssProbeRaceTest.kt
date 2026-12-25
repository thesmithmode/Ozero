package ru.ozero.desktop.engines.tgwss

import java.io.IOException
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TelegramWssProbeRaceTest {
    @Test
    fun `probe prefers the first binary winner and cancels all launched attempts`() {
        val order = mutableListOf<String>()
        val direct = RecordingFactory({ order += "direct" }) {
            throw IllegalStateException("direct transport unavailable")
        }
        val fallback = RecordingFactory({ order += "fallback" }) { socket ->
            socket.open("binary")
            socket.listener.onClosed(socket, 1000, "duplicate completion")
        }
        val proxy = TelegramWssProxy(
            webSockets = direct,
            fallbackWebSockets = fallback,
            closeTransport = {},
        )

        try {
            assertNotNull(proxy.probeRemote(timeoutMs = 500))
            assertEquals(1, fallback.sessions.size)
            assertTrue(fallback.sessions.single().cancelled)
            assertEquals(listOf("direct", "fallback"), order)
            order.clear()
            assertNotNull(proxy.probeRemote(timeoutMs = 500))
            assertEquals(listOf("fallback"), order)
        } finally {
            proxy.close()
        }
    }

    @Test
    fun `probe resolves to no winner after every attempt fails and ignores duplicate failures`() {
        val failed = RecordingFactory { socket ->
            socket.listener.onFailure(socket, IOException("probe failed"), null)
            socket.listener.onClosed(socket, 1006, "late duplicate")
        }
        val proxy = TelegramWssProxy(webSockets = failed, closeTransport = {})

        try {
            assertNull(proxy.probeRemote(timeoutMs = 500))
            assertEquals(15, failed.sessions.size)
            assertEquals(15, failed.sessions.map { it.request().url.host }.toSet().size)
            assertTrue(failed.sessions.all { it.cancelled })
        } finally {
            proxy.close()
        }
    }

    @Test
    fun `probe expires pending attempts and rejects a successful late callback`() {
        val order = mutableListOf<String>()
        val direct = RecordingFactory({ order += "direct" }) { }
        val fallback = RecordingFactory({ order += "fallback" }) { }
        val proxy = TelegramWssProxy(
            webSockets = direct,
            fallbackWebSockets = fallback,
            closeTransport = {},
        )

        try {
            assertNull(proxy.probeRemote(timeoutMs = 0))
            assertEquals(15, direct.sessions.size)
            assertEquals(direct.sessions.map { it.request().url.host }, fallback.sessions.map { it.request().url.host })
            assertTrue(direct.sessions.all { it.cancelled })
            assertTrue(fallback.sessions.all { it.cancelled })

            fallback.sessions.first().open("binary")
            order.clear()
            assertNull(proxy.probeRemote(timeoutMs = 0))
            assertEquals("direct", order.first())
        } finally {
            proxy.close()
        }
    }

    @Test
    fun `closed proxy does not start any probe attempt`() {
        val factory = RecordingFactory { }
        val proxy = TelegramWssProxy(webSockets = factory, closeTransport = {})

        proxy.close()

        assertNull(proxy.probeRemote(timeoutMs = 10))
        assertTrue(factory.sessions.isEmpty())
    }

    private class RecordingFactory(
        private val onAttempt: () -> Unit = {},
        private val onCreate: (RecordingSocket) -> Unit,
    ) : WebSocket.Factory {
        val sessions = mutableListOf<RecordingSocket>()

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            onAttempt()
            val socket = RecordingSocket(request, listener)
            sessions += socket
            onCreate(socket)
            return socket
        }
    }

    private class RecordingSocket(
        private val request: Request,
        val listener: WebSocketListener,
    ) : WebSocket {
        var cancelled = false
            private set

        fun open(protocol: String?) {
            val response = Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(101)
                .message("Switching Protocols")
                .apply { protocol?.let { header("Sec-WebSocket-Protocol", it) } }
                .build()
            listener.onOpen(this, response)
        }

        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String) = false
        override fun send(bytes: ByteString) = true
        override fun close(code: Int, reason: String?) = true
        override fun cancel() {
            cancelled = true
        }
    }
}
