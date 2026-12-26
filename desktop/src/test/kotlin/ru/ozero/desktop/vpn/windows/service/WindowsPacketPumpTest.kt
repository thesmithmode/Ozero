package ru.ozero.desktop.vpn.windows.service

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.windows.WintunException

class WindowsPacketPumpTest {
    @Test
    fun `both directions forward complete packets and closing leaves device ownership with lease`() {
        val channel = Channel()
        val tunnel = Tunnel()
        val pump = WindowsPacketPump(tunnel, channel) { timeout ->
            tunnel.signal.tryAcquire(timeout, TimeUnit.MILLISECONDS)
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            pump.start()
            val inbound = ipv4(20)
            WindowsPacketFrames.write(channel.peerOutput, inbound)
            channel.peerOutput.flush()
            assertTrue(tunnel.written.await(5, TimeUnit.SECONDS))
            assertArrayEquals(inbound, tunnel.received.single())

            val outbound = ipv4(24)
            tunnel.pending.add(outbound)
            tunnel.signal.release()
            val read = executor.submit<ByteArray?> { WindowsPacketFrames.read(channel.peerInput) }
            assertArrayEquals(outbound, read.get(5, TimeUnit.SECONDS))
            pump.close()
            assertFalse(tunnel.closed)
            assertFalse(pump.failure.isDone)
        } finally {
            pump.close()
            channel.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `malformed frames terminate the channel without forwarding data`() {
        val channel = Channel()
        val tunnel = Tunnel()
        val pump = WindowsPacketPump(tunnel, channel) { timeout ->
            tunnel.signal.tryAcquire(timeout, TimeUnit.MILLISECONDS)
        }
        try {
            pump.start()
            channel.peerOutput.writeInt(65_536)
            channel.peerOutput.flush()
            assertTrue(pump.failure.get(5, TimeUnit.SECONDS) is java.io.IOException)
            assertTrue(tunnel.received.isEmpty())
        } finally {
            pump.close()
            channel.close()
        }
    }

    @Test
    fun `device backpressure has a bounded retry budget`() {
        val channel = Channel()
        val tunnel = Tunnel().apply { overflows = 9 }
        val pump = WindowsPacketPump(tunnel, channel) { timeout ->
            tunnel.signal.tryAcquire(timeout, TimeUnit.MILLISECONDS)
        }
        try {
            pump.start()
            WindowsPacketFrames.write(channel.peerOutput, ipv4(20))
            channel.peerOutput.flush()
            assertTrue(pump.failure.get(5, TimeUnit.SECONDS) is WintunException)
            assertTrue(tunnel.received.isEmpty())
        } finally {
            pump.close()
            channel.close()
        }
    }

    private class Channel : WindowsPacketChannel {
        private val inbound = PipedInputStream(65_536)
        val peerOutput = DataOutputStream(PipedOutputStream(inbound))
        private val outbound = PipedOutputStream()
        val peerInput = DataInputStream(PipedInputStream(outbound, 65_536))
        override val input = DataInputStream(inbound)
        override val output = DataOutputStream(outbound)
        override fun close() {
            peerOutput.close()
            input.close()
            output.close()
            peerInput.close()
        }
    }

    private class Tunnel : PacketTunnelDevice {
        override val name = "OzeroTest"
        val pending = LinkedBlockingQueue<ByteArray>()
        val received = mutableListOf<ByteArray>()
        val written = CountDownLatch(1)
        val signal = Semaphore(0)
        var closed = false
        var overflows = 0
        override fun readPacket(): ByteArray? = pending.poll()
        override fun writePacket(packet: ByteArray) {
            if (overflows > 0) {
                overflows--
                throw WintunException("buffer full", 111)
            }
            received.add(packet)
            written.countDown()
        }
        override fun close() {
            closed = true
        }
    }

    private fun ipv4(size: Int) = ByteArray(size).apply {
        this[0] = 0x45
        this[2] = (size ushr 8).toByte()
        this[3] = size.toByte()
    }
}
