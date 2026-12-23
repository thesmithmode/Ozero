package ru.ozero.desktop

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InstalledLinuxVpnSmokeHttpRequestMatrixTest {
    @Test
    fun `truncated and surplus HTTP bodies never report a completed response`() {
        for (body in listOf("HELL", "HELLOextra")) {
            val response = "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nConnection: close\r\n\r\n$body"
            LocalSmokeHttpServer(response).use { server ->
                val events = mutableListOf<String>()
                assertThrows(IllegalStateException::class.java) {
                    requestInstalledHttpMarker("127.0.0.1", server.port, reportStage = { events += it })
                }
                assertTrue(server.request.get(2, TimeUnit.SECONDS).startsWith("GET "))
                assertTrue(events.contains("http-response-status-verified"))
                assertFalse(events.contains("http-response-body-received"))
            }
        }
    }

    @Test
    fun `HTTP marker request reports connection and response stages in wire order`() {
        val response = "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nConnection: close\r\n\r\nHELLO"
        LocalSmokeHttpServer(response).use { server ->
            val events = mutableListOf<String>()

            val marker = requestInstalledHttpMarker(
                destination = "127.0.0.1",
                port = server.port,
                onConnected = { events += "connected" },
                reportStage = { events += it },
            )

            assertEquals("HELLO", marker)
            assertEquals(
                "GET /ozero-vpn-smoke HTTP/1.1\r\n" +
                    "Host: ozero.test\r\nConnection: close\r\n\r\n",
                server.request.get(2, TimeUnit.SECONDS),
            )
            assertEquals(
                listOf(
                    "connected",
                    "http-request-sent",
                    "http-response-headers-received",
                    "http-response-status-verified",
                    "http-response-body-received",
                ),
                events,
            )
        }
    }

    @Test
    fun `connect callback failure closes the socket before sending HTTP bytes`() {
        LocalSmokeHttpServer(response = null).use { server ->
            var callbackEntered = false
            val failure = IllegalStateException("synthetic connect callback failure")

            val thrown = assertThrows(IllegalStateException::class.java) {
                requestInstalledHttpMarker(
                    destination = "127.0.0.1",
                    port = server.port,
                    onConnected = {
                        callbackEntered = true
                        throw failure
                    },
                )
            }

            assertTrue(callbackEntered)
            assertEquals(failure, thrown)
            assertEquals("", server.request.get(2, TimeUnit.SECONDS))
        }
    }

    private class LocalSmokeHttpServer(response: String?) : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        private val receivedRequest = CompletableFuture<String>()
        private val worker = Thread({
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 2_000
                    val request = readHeaders(socket.getInputStream())
                    receivedRequest.complete(request.toString(StandardCharsets.US_ASCII))
                    response?.let {
                        socket.getOutputStream().write(it.toByteArray(StandardCharsets.US_ASCII))
                        socket.getOutputStream().flush()
                    }
                }
            } catch (failure: Throwable) {
                receivedRequest.completeExceptionally(failure)
            }
        }, "ozero-installed-smoke-http-test").apply {
            isDaemon = true
            start()
        }

        val port: Int = server.localPort
        val request: CompletableFuture<String> = receivedRequest

        override fun close() {
            server.close()
            worker.join(2_000)
        }
    }

    private companion object {
        fun readHeaders(input: java.io.InputStream): ByteArray {
            val bytes = ByteArrayOutputStream()
            val tail = ByteArray(4)
            while (bytes.size() < 8_192) {
                val value = input.read()
                if (value < 0) break
                bytes.write(value)
                System.arraycopy(tail, 1, tail, 0, 3)
                tail[3] = value.toByte()
                if (tail.contentEquals(byteArrayOf(13, 10, 13, 10))) break
            }
            return bytes.toByteArray()
        }
    }
}
