package ru.ozero.desktop.engines.singbox

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.SocketException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import ru.ozero.desktop.vpn.windows.service.WindowsDirectClientFlow

internal abstract class WindowsDirectSocksTestSupport {
    protected val loopback: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    protected fun server() =
        WindowsDirectSocksServer(ownsPair = { _, _, _, _ -> true }, ownsUdp = { _, _ -> true })

    protected fun authenticate(input: DataInputStream, output: DataOutputStream, endpoint: WindowsDirectSocksEndpoint) {
        output.write(byteArrayOf(5, 1, 2))
        output.flush()
        assertEquals(5, input.readUnsignedByte())
        assertEquals(2, input.readUnsignedByte())
        val username = endpoint.credentials.username.toByteArray()
        val password = endpoint.credentials.password.toByteArray()
        output.writeByte(1)
        output.writeByte(username.size)
        output.write(username)
        output.writeByte(password.size)
        output.write(password)
        output.flush()
        assertEquals(1, input.readUnsignedByte())
        assertEquals(0, input.readUnsignedByte())
    }

    protected fun assertDisconnected(input: DataInputStream) {
        try {
            assertEquals(-1, input.read())
        } catch (_: SocketException) {
            // A peer may reset a connection with unread request bytes.
        }
    }

    protected fun assertReply(input: DataInputStream): Int {
        assertEquals(5, input.readUnsignedByte())
        assertEquals(0, input.readUnsignedByte())
        assertEquals(0, input.readUnsignedByte())
        assertEquals(1, input.readUnsignedByte())
        assertArrayEquals(loopback.address, ByteArray(4).also(input::readFully))
        return input.readUnsignedShort()
    }

    protected class EchoFlow(datagram: Boolean = false) : WindowsDirectClientFlow {
        private val incoming = PipedInputStream(65_536)
        private val serverOutput = PipedOutputStream(incoming)
        private val serverInput = PipedInputStream(65_536)
        private val outgoing = PipedOutputStream(serverInput)
        override val input = DataInputStream(incoming)
        override val output = DataOutputStream(outgoing)
        private val worker = Thread({
            val source = DataInputStream(serverInput)
            val target = DataOutputStream(serverOutput)
            try {
                while (true) {
                    val length = source.readUnsignedShort()
                    val bytes = ByteArray(length).also(source::readFully)
                    target.writeShort(length)
                    target.write(bytes)
                    target.flush()
                    if (!datagram && length == 0) break
                }
            } catch (_: IOException) {
                // Closing the fixture ends its worker.
            }
        }, "direct-test-echo").apply {
            isDaemon = true
            start()
        }

        override fun close() {
            incoming.close()
            outgoing.close()
            serverInput.close()
            serverOutput.close()
            worker.join(1_000)
        }
    }
}
