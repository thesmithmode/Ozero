package ru.ozero.desktop.engines.tgwss

import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals

internal class UnderlayHandshakeFixture : AutoCloseable {
    val token = ByteArray(32) { (it + 1).toByte() }
    val endpoint = InetAddress.getByName("149.154.175.50")
    private val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 5000 }
    val port: Int get() = listener.localPort

    enum class Phase { GREETING, CREDENTIAL, CONNECT }

    fun exchange(phase: Phase, reply: ByteArray, client: () -> Unit) {
        val task = FutureTask {
            listener.accept().use { socket ->
                socket.soTimeout = 5000
                val input = DataInputStream(socket.getInputStream())
                negotiate(socket, input, phase)
                socket.getOutputStream().write(reply)
                socket.shutdownOutput()
                assertEquals(-1, input.read(), "Client must release its helper connection")
            }
        }
        val peer = thread(isDaemon = true, name = "fixture-underlay") { task.run() }
        try {
            client()
            task.get(6, TimeUnit.SECONDS)
        } finally {
            listener.close()
            peer.join(6000)
        }
    }

    private fun negotiate(socket: Socket, input: DataInputStream, phase: Phase) {
        val output = socket.getOutputStream()
        assertArrayEquals(byteArrayOf(5, 1, 2), input.readNBytes(3))
        if (phase == Phase.GREETING) return
        output.write(byteArrayOf(5, 2))
        assertEquals(1, input.readUnsignedByte())
        assertEquals("ozero-tgwss", String(input.readNBytes(input.readUnsignedByte()), Charsets.US_ASCII))
        assertArrayEquals(token, input.readNBytes(input.readUnsignedByte()))
        if (phase == Phase.CREDENTIAL) return
        output.write(byteArrayOf(1, 0))
        assertArrayEquals(byteArrayOf(5, 1, 0, 1), input.readNBytes(4))
        assertArrayEquals(endpoint.address, input.readNBytes(4))
        assertEquals(443, input.readUnsignedShort())
    }

    override fun close() = listener.close()
}
