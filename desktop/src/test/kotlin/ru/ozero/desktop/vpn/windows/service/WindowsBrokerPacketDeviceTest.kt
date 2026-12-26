package ru.ozero.desktop.vpn.windows.service

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.windows.WintunException

class WindowsBrokerPacketDeviceTest {
    @Test
    fun `client device forwards both directions and releases channel after workers stop`() {
        val channel = Channel()
        val device = WindowsBrokerPacketDevice("OzeroUrnet", channel)
        val executor = Executors.newSingleThreadExecutor()
        try {
            device.start()
            assertEquals(null, device.readPacket())
            val incoming = packet(20)
            WindowsPacketFrames.write(channel.peerOutput, incoming)
            channel.peerOutput.flush()
            assertArrayEquals(incoming, awaitPacket(device))
            val outgoing = packet(24)
            device.writePacket(outgoing)
            val read = executor.submit<ByteArray?> { WindowsPacketFrames.read(channel.peerInput) }
            assertArrayEquals(outgoing, read.get(5, TimeUnit.SECONDS))
            device.close()
            assertEquals(1, channel.releases)
        } finally {
            device.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `malformed inbound frame makes device fail closed`() {
        val channel = Channel()
        val device = WindowsBrokerPacketDevice("ozero-fptn", channel)
        try {
            device.start()
            channel.peerOutput.writeInt(65_536)
            channel.peerOutput.flush()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (true) {
                try {
                    device.readPacket()
                } catch (_: IOException) {
                    break
                }
                check(System.nanoTime() < deadline) { "Packet device did not report invalid input" }
                Thread.sleep(5)
            }
        } finally {
            device.close()
        }
    }

    @Test
    fun `blocked service cannot grow outgoing packet queue without bound`() {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val channel = Channel(
            blockOutput = {
                entered.countDown()
                check(unblock.await(5, TimeUnit.SECONDS))
            },
            onAbort = { unblock.countDown() },
        )
        val device = WindowsBrokerPacketDevice("OzeroUrnet", channel)
        try {
            device.start()
            device.writePacket(packet(20))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            repeat(128) { device.writePacket(packet(20)) }
            val failure = assertThrows(WintunException::class.java) { device.writePacket(packet(20)) }
            assertEquals(111, failure.windowsError)
        } finally {
            unblock.countDown()
            device.close()
        }
    }

    private fun awaitPacket(device: WindowsBrokerPacketDevice): ByteArray {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) {
            device.readPacket()?.let { return it }
            check(System.nanoTime() < deadline) { "Packet did not arrive" }
            Thread.sleep(5)
        }
    }

    private fun packet(size: Int) = ByteArray(size).apply {
        this[0] = 0x45
        this[2] = (size ushr 8).toByte()
        this[3] = size.toByte()
    }

    private class Channel(
        blockOutput: (() -> Unit)? = null,
        private val onAbort: () -> Unit = {},
    ) : WindowsPacketClientChannel {
        private val inbound = PipedInputStream(65_536)
        val peerOutput = DataOutputStream(PipedOutputStream(inbound))
        private val outbound = PipedOutputStream()
        val peerInput = DataInputStream(PipedInputStream(outbound, 65_536))
        override val input = DataInputStream(inbound)
        override val output = DataOutputStream(
            if (blockOutput == null) {
                outbound
            } else {
                object : OutputStream() {
                    override fun write(value: Int) {
                        blockOutput()
                    }
                }
            },
        )
        var releases = 0
        override fun close() {
            onAbort()
            peerOutput.close()
            input.close()
            outbound.close()
            peerInput.close()
        }
        override fun release() {
            releases++
        }
    }
}
