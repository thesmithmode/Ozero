package ru.ozero.desktop.vpn.windows.service

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard

class WindowsDirectFlowPumpTest {
    @Test
    @Timeout(15)
    fun `TCP streams pass both ways while ownership remains valid`() {
        val clientToService = PipedInputStream()
        val send = DataOutputStream(PipedOutputStream(clientToService))
        val serviceToClient = PipedInputStream()
        val receive = DataInputStream(serviceToClient)
        val out = DataOutputStream(PipedOutputStream(serviceToClient))
        val channel = object : WindowsPacketChannel {
            override val input = DataInputStream(clientToService)
            override val output = out
            override fun close() {
                input.close()
                output.close()
            }
        }
        val socket = FakeSocket()
        val pump = WindowsDirectFlowPump(socket, channel, WindowsDirectTransport.TCP) { true }
        try {
            pump.start()
            send.writeShort(3)
            send.write(byteArrayOf(1, 2, 3))
            send.flush()
            assertArrayEquals(byteArrayOf(1, 2, 3), socket.sent.poll(5, TimeUnit.SECONDS))
            socket.incoming.put(byteArrayOf(4, 5))
            assertEquals(2, receive.readUnsignedShort())
            assertArrayEquals(byteArrayOf(4, 5), ByteArray(2).also(receive::readFully))
            send.writeShort(0)
            send.flush()
            assertTrue(socket.writeClosed.await(5, TimeUnit.SECONDS))
            socket.incoming.put(byteArrayOf(6))
            assertEquals(1, receive.readUnsignedShort())
            assertEquals(6, receive.readUnsignedByte())
        } finally {
            pump.close()
            send.close()
            receive.close()
        }
    }

    @Test
    @Timeout(15)
    fun `UDP keeps datagram boundaries and revokes a lost classifier`() {
        val clientToService = PipedInputStream()
        val send = DataOutputStream(PipedOutputStream(clientToService))
        val serviceToClient = PipedInputStream()
        val receive = DataInputStream(serviceToClient)
        val out = DataOutputStream(PipedOutputStream(serviceToClient))
        val channel = object : WindowsPacketChannel {
            override val input = DataInputStream(clientToService)
            override val output = out
            override fun close() {
                input.close()
                output.close()
            }
        }
        val socket = FakeSocket()
        val allowed = AtomicBoolean(true)
        val pump = WindowsDirectFlowPump(socket, channel, WindowsDirectTransport.UDP, allowed::get)
        try {
            pump.start()
            send.writeShort(3)
            send.write(byteArrayOf(1, 2, 3))
            send.flush()
            assertArrayEquals(byteArrayOf(1, 2, 3), socket.sent.poll(5, TimeUnit.SECONDS))
            socket.incoming.put(byteArrayOf(4, 5))
            assertEquals(2, receive.readUnsignedShort())
            assertArrayEquals(byteArrayOf(4, 5), ByteArray(2).also(receive::readFully))
            allowed.set(false)
            assertThrows(java.util.concurrent.ExecutionException::class.java) {
                pump.awaitFinished(5_000)
            }
        } finally {
            pump.close()
            send.close()
            receive.close()
        }
        assertTrue(socket.stopped.get())
    }

    @Test
    @Timeout(15)
    fun `UDP received after loss of ownership is not forwarded to the client`() {
        val clientInput = PipedInputStream()
        val inputWriter = PipedOutputStream(clientInput)
        val sent = ByteArrayOutputStream()
        val channel = object : WindowsPacketChannel {
            override val input = DataInputStream(clientInput)
            override val output = DataOutputStream(sent)
            override fun close() {
                input.close()
                output.close()
            }
        }
        val allowed = AtomicBoolean(true)
        val socket = FakeSocket().apply { afterReceive = { allowed.set(false) } }
        val pump = WindowsDirectFlowPump(socket, channel, WindowsDirectTransport.UDP, allowed::get)
        try {
            pump.start()
            socket.incoming.put(byteArrayOf(4, 5, 6))
            assertThrows(java.util.concurrent.ExecutionException::class.java) { pump.awaitFinished(5_000) }
            assertEquals(0, sent.size())
        } finally {
            pump.close()
            inputWriter.close()
        }
    }

    private class FakeSocket : WindowsDirectDuplexSocket {
        override val flow = WindowsEgressGuard.DirectFlow(1, "192.168.1.5", 1234, "8.8.8.8", 53, 17)
        val incoming = ArrayBlockingQueue<ByteArray>(2)
        val sent = ArrayBlockingQueue<ByteArray>(2)
        val stopped = AtomicBoolean(false)
        val writeClosed = java.util.concurrent.CountDownLatch(1)
        var afterReceive: () -> Unit = {}
        override fun connect() = Unit
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val bytes = incoming.take()
            check(bytes.size <= length)
            bytes.copyInto(buffer, destinationOffset = offset)
            return bytes.size
        }
        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            sent.put(buffer.copyOfRange(offset, offset + length))
        }
        override fun receiveDatagram(buffer: ByteArray): Int {
            val bytes = incoming.take()
            bytes.copyInto(buffer)
            afterReceive()
            return bytes.size
        }
        override fun sendDatagram(buffer: ByteArray, length: Int) {
            sent.put(buffer.copyOf(length))
        }
        override fun shutdownWrite() {
            writeClosed.countDown()
        }
        override fun shutdown() {
            stopped.set(true)
        }
        override fun close() = Unit
    }
}
