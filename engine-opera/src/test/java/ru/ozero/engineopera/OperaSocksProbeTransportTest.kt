package ru.ozero.engineopera

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class OperaSocksProbeTransportTest {
    @Test
    fun `TLS failure is propagated for remote hostname and numeric DNS bootstrap`() = runBlocking {
        rejectHandshake("example.com") { OperaSocksProbe.probe(it) }
        rejectHandshake("1.1.1.1") { OperaSocksProbe.probeDns(it) }
    }

    private suspend fun rejectHandshake(host: String, probe: suspend (Int) -> Unit) = coroutineScope {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 5000
            val peer = async(Dispatchers.IO) {
                listener.accept().use { socket -> verifyRequest(socket, host) }
            }
            assertFailsWith<IOException> { probe(listener.localPort) }
            peer.await()
        }
    }

    private fun verifyRequest(socket: Socket, host: String) {
        socket.soTimeout = 5000
        val input = DataInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        assertEquals(5, input.readUnsignedByte())
        val methods = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }
        check(0.toByte() in methods)
        output.write(byteArrayOf(5, 0))
        val addressType = if (host == "example.com") 3 else 1
        val header = ByteArray(4).also { input.readFully(it) }
        assertContentEquals(byteArrayOf(5, 1, 0, addressType.toByte()), header)
        val address = ByteArray(if (addressType == 3) input.readUnsignedByte() else 4)
        input.readFully(address)
        val actual = if (addressType == 3) address.decodeToString() else InetAddress.getByAddress(address).hostAddress
        assertEquals(host, actual)
        assertEquals(443, input.readUnsignedShort())
        output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 1, 1))
        assertEquals(22, input.readUnsignedByte())
        // End the connection during ClientHello, before any application payload.
    }
}
