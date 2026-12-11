package ru.ozero.enginetgwss

import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

class WarpRouteProbeResponseMatrixTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    @Test
    fun `truncated responses wrong UDP source and either incorrect DNS id byte are rejected independently`() {
        for (mutate in listOf<(ByteArray) -> ByteArray>(
            { it.copyOf(21) },
            { it.apply { this[4] = 8 } },
            { it.apply { this[10] = (this[10].toInt() xor 1).toByte() } },
            { it.apply { this[11] = (this[11].toInt() xor 1).toByte() } },
        )) {
            DatagramSocket(InetSocketAddress(loopback, 0)).use { udp ->
                udp.soTimeout = 3000
                val factory = tlsFactory()
                withServer({ server ->
                    server.accept().use { socket ->
                        negotiate(socket, command = 1)
                        reply(socket, status = 0, port = 443)
                    }
                    server.accept().use { socket ->
                        negotiate(socket, command = 3)
                        reply(socket, status = 0, port = udp.localPort)
                        val query = DatagramPacket(ByteArray(128), 128)
                        udp.receive(query)
                        val valid = query.data.copyOf(query.length).apply { this[12] = 0x81.toByte() }
                        val response = mutate(valid)
                        udp.send(DatagramPacket(response, response.size, query.socketAddress))
                    }
                }) { port -> assertFalse(WarpRouteProbe.check(port) { factory }) }
            }
        }
    }

    @Test
    fun `wrong SOCKS greeting version stops before the connect request`() {
        withServer({ server ->
            server.accept().use { socket ->
                socket.soTimeout = 3000
                val input = DataInputStream(socket.getInputStream())
                input.readFully(ByteArray(3))
                socket.getOutputStream().write(byteArrayOf(4))
                check(input.read() == -1)
            }
        }) { port -> assertFalse(WarpRouteProbe.check(port) { error("Unexpected TLS handshake") }) }
    }

    private fun tlsFactory(): SSLSocketFactory {
        val factory = mockk<SSLSocketFactory>()
        val tls = mockk<SSLSocket>(relaxed = true)
        every { tls.sslParameters } returns SSLParameters()
        every { factory.createSocket(any<Socket>(), "1.1.1.1", 443, true) } returns tls
        return factory
    }

    private fun negotiate(socket: Socket, command: Int) {
        socket.soTimeout = 3000
        val input = DataInputStream(socket.getInputStream())
        val greeting = ByteArray(3).also { input.readFully(it) }
        check(greeting.contentEquals(byteArrayOf(5, 1, 0)))
        socket.getOutputStream().write(byteArrayOf(5, 0))
        val request = ByteArray(10).also { input.readFully(it) }
        check(request[1].toInt() == command)
    }

    private fun reply(socket: Socket, status: Int, port: Int) {
        socket.getOutputStream().write(
            byteArrayOf(5, status.toByte(), 0, 1, 127, 0, 0, 1, (port shr 8).toByte(), port.toByte()),
        )
    }

    private fun <T> withServer(action: (ServerSocket) -> Unit, test: (Int) -> T): T {
        ServerSocket(0, 2, loopback).use { server ->
            server.soTimeout = 3000
            val executor = Executors.newSingleThreadExecutor()
            try {
                val task = executor.submit(Callable { action(server) })
                val result = test(server.localPort)
                task.get(5, TimeUnit.SECONDS)
                return result
            } finally {
                executor.shutdownNow()
            }
        }
    }
}
