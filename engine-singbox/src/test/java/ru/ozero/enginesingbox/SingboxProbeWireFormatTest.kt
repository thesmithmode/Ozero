package ru.ozero.enginesingbox

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.Socket
import java.net.SocketException
import java.net.URL
import javax.net.ssl.SSLHandshakeException
import kotlin.test.assertEquals
import org.junit.jupiter.api.Test

class SingboxProbeWireFormatTest {
    private val probe = SingboxHttp204RoutedProbe(fallbackProbeUrls = emptyList())

    @Test
    fun `request target defaults to slash and preserves escaped paths without sending fragments`() {
        val write = probe.javaClass.getDeclaredMethod(
            "writeHttpGet",
            Socket::class.java,
            URL::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val requests = listOf(
            Request("http://probe.example", 80, "/", "probe.example"),
            Request("https://probe.example:443#fragment", 443, "/", "probe.example"),
            Request("http://probe.example:8080", 80, "/", "probe.example:8080"),
            Request("https://probe.example:9443/a%20b?x=1&y=2#local", 443, "/a%20b?x=1&y=2", "probe.example:9443"),
        )
        for (request in requests) {
            val url = URL(request.url)
            val port = if (url.port == -1) request.defaultPort else url.port
            val bytes = ByteArrayOutputStream()
            val socket = object : Socket() {
                override fun getOutputStream() = bytes
            }
            socket.use { write.invoke(probe, it, url, port, request.defaultPort) }
            assertEquals(
                "GET ${request.target} HTTP/1.1\r\nHost: ${request.host}\r\nAccept: */*\r\nConnection: close\r\n\r\n",
                bytes.toString(Charsets.US_ASCII.name()),
                request.url,
            )
        }
    }

    @Test
    fun `absent socket messages preserve typed errors and classification of nested transport failures`() {
        val classify = probe.javaClass.getDeclaredMethod("classifyFailure", Throwable::class.java)
            .apply { isAccessible = true }
        val failures = listOf(
            SocketException() to "IO",
            ConnectException() to "CONNECT",
            IOException() to "IO",
            IllegalStateException() to "UNEXPECTED_ERROR",
            SocketException().apply { initCause(SSLHandshakeException("negotiation")) } to "TLS_HANDSHAKE",
            SocketException().apply { initCause(SocketException("SOCKS error")) } to "SOCKS_REPLY",
            IOException().apply { initCause(SocketException("connection RESET")) } to "REMOTE_CLOSED",
        )
        for ((failure, expected) in failures) {
            val actual = classify.invoke(probe, failure) as Enum<*>
            assertEquals(expected, actual.name, failure.javaClass.name)
        }
    }

    private data class Request(val url: String, val defaultPort: Int, val target: String, val host: String)
}
