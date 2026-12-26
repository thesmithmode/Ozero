package ru.ozero.desktop.engines.fptn

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.windows.service.WindowsPacketFrames

class WindowsFptnPacketRelayTest {
    @Test
    fun `Windows checks the real child PID before forwarding both directions`() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        val child = ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", CHILD_SCRIPT)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        val tunnel = Tunnel()
        val relay = WindowsFptnPacketRelay.start(tunnel, child)
        try {
            child.outputStream.bufferedWriter().apply {
                write("${relay.port}\n${relay.secretHex()}\n")
                flush()
            }
            assertArrayEquals(ipv4(20), tunnel.written.poll(10, TimeUnit.SECONDS))
            tunnel.pending.put(ipv4(24))
            assertTrue(child.waitFor(10, TimeUnit.SECONDS))
            assertEquals(0, child.exitValue())
        } finally {
            relay.close()
            if (child.isAlive) child.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `verified child exchanges both directions and device remains lease owned`() {
        val tunnel = Tunnel()
        val relay = WindowsFptnPacketRelay.start(tunnel, Child(), ownsSocket = { _, pid -> pid == 123L })
        val secret = relay.secretHex().chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        try {
            Socket("127.0.0.1", relay.port).use { socket ->
                socket.soTimeout = 5_000
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())
                val receivedSecret = ByteArray(32)
                input.readFully(receivedSecret)
                assertArrayEquals(secret, receivedSecret)
                val inbound = ipv4(20)
                WindowsPacketFrames.write(output, inbound)
                output.flush()
                assertArrayEquals(inbound, tunnel.written.poll(5, TimeUnit.SECONDS))
                val outbound = ipv4(24)
                tunnel.pending.put(outbound)
                assertArrayEquals(outbound, WindowsPacketFrames.read(input))
            }
            assertTrue(relay.failure.get(5, TimeUnit.SECONDS) is java.io.IOException)
        } finally {
            relay.close()
            secret.fill(0)
        }
        assertFalse(tunnel.closed)
    }

    @Test
    fun `unverified socket receives no secret and later verified child succeeds`() {
        val tunnel = Tunnel()
        val acceptedPort = AtomicInteger()
        val relay = WindowsFptnPacketRelay.start(tunnel, Child(), ownsSocket = { socket, _ ->
            socket.port == acceptedPort.get()
        })
        val expected = relay.secretHex().chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        try {
            Socket("127.0.0.1", relay.port).use { socket ->
                socket.soTimeout = 4_000
                assertEquals(-1, socket.getInputStream().read())
            }
            Socket("127.0.0.1", relay.port).use { socket ->
                acceptedPort.set(socket.localPort)
                socket.soTimeout = 5_000
                val token = ByteArray(32)
                DataInputStream(socket.getInputStream()).readFully(token)
                assertArrayEquals(expected, token)
                token.fill(0)
            }
        } finally {
            relay.close()
            expected.fill(0)
        }
    }

    @Test
    fun `close interrupts verification and is repeatable`() {
        val relay = WindowsFptnPacketRelay.start(Tunnel(), Child(), ownsSocket = { _, _ -> false })
        Socket("127.0.0.1", relay.port).use {
            relay.close()
            relay.close()
        }
        assertFalse(relay.failure.isDone)
    }

    private class Child : Process() {
        override fun pid() = 123L
        override fun isAlive() = true
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor() = 0
        override fun exitValue() = 0
        override fun destroy() = Unit
    }

    private class Tunnel : PacketTunnelDevice {
        override val name = "ozero-fptn"
        val pending = LinkedBlockingQueue<ByteArray>()
        val written = LinkedBlockingQueue<ByteArray>()
        var closed = false
        override fun readPacket(): ByteArray? = pending.poll()
        override fun writePacket(packet: ByteArray) {
            written.put(packet)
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

    private companion object {
        val CHILD_SCRIPT = """
            ${'$'}ErrorActionPreference = 'Stop'
            ${'$'}port = [int][Console]::ReadLine()
            ${'$'}secret = [Console]::ReadLine()
            ${'$'}client = [System.Net.Sockets.TcpClient]::new()
            ${'$'}client.ReceiveTimeout = 10000
            ${'$'}client.SendTimeout = 10000
            ${'$'}client.Connect('127.0.0.1', ${'$'}port)
            ${'$'}stream = ${'$'}client.GetStream()
            function Read-Exact([int]${'$'}size) {
              ${'$'}b = [byte[]]::new(${'$'}size); ${'$'}i = 0
              while (${'$'}i -lt ${'$'}size) {
                ${'$'}n = ${'$'}stream.Read(${'$'}b, ${'$'}i, ${'$'}size - ${'$'}i)
                if (${'$'}n -eq 0) { throw 'EOF' }; ${'$'}i += ${'$'}n
              }
              return ,${'$'}b
            }
            ${'$'}token = Read-Exact 32
            if (([BitConverter]::ToString(${'$'}token) -replace '-', '').ToLowerInvariant() -ne ${'$'}secret) { exit 2 }
            ${'$'}frame = [byte[]]::new(24); ${'$'}frame[3] = 20; ${'$'}frame[4] = 0x45; ${'$'}frame[7] = 20
            ${'$'}stream.Write(${'$'}frame, 0, ${'$'}frame.Length)
            ${'$'}reply = Read-Exact 28
            if (${'$'}reply[3] -ne 24 -or ${'$'}reply[4] -ne 0x45 -or ${'$'}reply[7] -ne 24) { exit 3 }
            ${'$'}client.Close()
        """.trimIndent()
    }
}
