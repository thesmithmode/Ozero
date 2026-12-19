package ru.ozero.desktop.engines.tgwss

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarpSocksRelayExchangeTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val login = byteArrayOf(5, 1, 2, 1, 1, 97, 1, 98)
    private val accepted = byteArrayOf(5, 2, 1, 0)
    private val success = byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 1, 2)
    private val connect = SocksRequest(1, loopback.address, 443, 1)

    private class Client : Socket() {
        val output = ByteArrayOutputStream()
        override fun getOutputStream() = output
        override fun setSoTimeout(timeout: Int) = Unit
        override fun shutdownOutput() = Unit
    }

    @Test
    fun `a stopped relay reports failure once to open clients and never writes to closed clients`() {
        val relay = WarpSocksRelay(1, "a", "b")
        relay.close()
        Client().use { client ->
            relay.relay(client, DataInputStream(byteArrayOf().inputStream()), connect)
            assertArrayEquals(byteArrayOf(5, 1, 0, 1, 0, 0, 0, 0, 0, 0), client.output.toByteArray())
            client.output.reset()
            client.close()
            relay.relay(client, DataInputStream(byteArrayOf().inputStream()), connect)
            assertEquals(0, client.output.size())
        }
    }

    private fun exchange(
        reply: ByteArray,
        request: SocksRequest = connect,
        prefix: ByteArray? = null,
        username: String = "a",
        password: String = "b",
    ): Pair<ByteArray, ByteArray> = ServerSocket(0, 1, loopback).use { server ->
        server.soTimeout = 5000
        val received = FutureTask {
            server.accept().use { socket ->
                socket.soTimeout = 5000
                socket.getOutputStream().write(reply)
                socket.shutdownOutput()
                socket.getInputStream().readBytes()
            }
        }
        Thread(received).apply { isDaemon = true }.start()
        val client = Client()
        WarpSocksRelay(server.localPort, username, password).use {
            it.relay(client, DataInputStream(byteArrayOf().inputStream()), request, prefix)
        }
        client.output.toByteArray() to received.get(6, TimeUnit.SECONDS)
    }

    @Test
    fun `invalid credential lengths fail before sending the greeting`() {
        val oversized = "x".repeat(256)
        for ((user, password) in listOf("" to "b", "a" to "", oversized to "b", "a" to oversized)) {
            val (output, received) = exchange(byteArrayOf(), username = user, password = password)
            assertTrue(received.isEmpty())
            assertEquals(1, output[1].toInt())
        }
    }

    @Test
    fun `invalid authentication replies stop at the corresponding handshake stage`() {
        for (reply in listOf(byteArrayOf(4), byteArrayOf(5, 0), byteArrayOf(5, 2, 2), byteArrayOf(5, 2, 1, 1))) {
            val (output, received) = exchange(reply)
            assertArrayEquals(if (reply.size <= 2) login.copyOf(3) else login, received)
            assertEquals(1, output[1].toInt())
        }
        assertTrue(exchange(byteArrayOf(5, 0), prefix = byteArrayOf(7)).first.isEmpty())
    }

    @Test
    fun `a rejected destination is forwarded once without extra payload`() {
        val denied = success.clone().apply { this[1] = 4 }
        val (output, received) = exchange(accepted + denied)
        assertArrayEquals(denied, output)
        assertArrayEquals(login + connect.encode(), received)
    }

    @Test
    fun `prefix mode forwards initial bytes without adding a SOCKS response to the client stream`() {
        val prefix = byteArrayOf(7, 8, 9)
        val (output, received) = exchange(accepted + success + byteArrayOf(10), prefix = prefix)
        assertArrayEquals(byteArrayOf(10), output)
        assertArrayEquals(login + connect.encode() + prefix, received)
    }

    @Test
    fun `UDP association does not disclose the original client address to the upstream`() {
        val requested = SocksRequest(3, byteArrayOf(10, 0, 0, 1), 1234, 1)
        val (output, received) = exchange(accepted + success, requested)
        assertArrayEquals(success, output)
        assertArrayEquals(login + SocksRequest(3, ByteArray(4), 0, 1).encode(), received)
    }
}
