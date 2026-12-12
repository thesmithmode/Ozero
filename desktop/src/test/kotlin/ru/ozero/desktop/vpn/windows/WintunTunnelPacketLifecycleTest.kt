package ru.ozero.desktop.vpn.windows

import com.sun.jna.Pointer
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WintunTunnelPacketLifecycleTest {
    @Test
    fun `read returns packets and empty receive while await converts and bounds timeout`() {
        val api = FakeWintunApi().apply {
            receivedPacket = byteArrayOf(0x45, 0, 0, 20)
            awaitResult = true
        }
        val tunnel = tunnel(api)

        assertEquals("OzeroTest", tunnel.name)
        assertEquals("OzeroTest", tunnel.config.adapterName)
        assertArrayEquals(byteArrayOf(0x45, 0, 0, 20), tunnel.readPacket())
        api.receivedPacket = null
        assertEquals(null, tunnel.readPacket())
        assertTrue(tunnel.awaitPacket(Duration.ofMillis(25)))
        api.awaitResult = false
        assertFalse(tunnel.awaitPacket(Duration.ofMillis(0x1_0000_0000L)))
        assertEquals(listOf(25, 0xFFFF_FFFF.toInt()), api.awaitTimeouts)

        assertThrows(IllegalArgumentException::class.java) {
            tunnel.awaitPacket(Duration.ofMillis(-1))
        }
        assertEquals(2, api.awaitTimeouts.size)
        tunnel.close()
    }

    @Test
    fun `write validates packet bounds and propagates native send failure`() {
        val api = FakeWintunApi()
        val tunnel = tunnel(api)

        assertThrows(IllegalArgumentException::class.java) { tunnel.writePacket(byteArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) {
            tunnel.writePacket(ByteArray(WintunConfig.MAX_IP_PACKET_SIZE + 1))
        }
        assertTrue(api.sentPackets.isEmpty())

        val packet = byteArrayOf(0x60, 1, 2, 3)
        tunnel.writePacket(packet)
        assertArrayEquals(packet, api.sentPackets.single())

        val sendFailure = IllegalStateException("Wintun send failed")
        api.sendFailure = sendFailure
        assertSame(
            sendFailure,
            assertThrows(IllegalStateException::class.java) {
                tunnel.writePacket(byteArrayOf(0x45))
            },
        )
        tunnel.close()
    }

    @Test
    fun `close is idempotent and attempts every cleanup stage while preserving failures`() {
        val api = FakeWintunApi()
        val tunnel = tunnel(api)

        tunnel.close()
        tunnel.close()

        assertEquals(listOf("end-session", "close-adapter", "close-library"), api.calls)
        assertThrows(IllegalStateException::class.java) { tunnel.readPacket() }

        val failingApi = FakeWintunApi().apply {
            endFailure = IllegalStateException("end session failed")
            closeAdapterFailure = IllegalArgumentException("close adapter failed")
            closeLibraryFailure = IllegalStateException("close library failed")
        }
        val failingTunnel = tunnel(failingApi)
        val failure = assertThrows(IllegalStateException::class.java) { failingTunnel.close() }

        assertSame(failingApi.endFailure, failure)
        assertEquals(
            listOf(failingApi.closeAdapterFailure, failingApi.closeLibraryFailure),
            failure.suppressed.toList(),
        )
        assertEquals(listOf("end-session", "close-adapter", "close-library"), failingApi.calls)
        failingTunnel.close()
        assertEquals(listOf("end-session", "close-adapter", "close-library"), failingApi.calls)
    }

    private fun tunnel(api: FakeWintunApi) = WintunTunnel(
        api = api,
        adapter = ADAPTER,
        session = SESSION,
        config = WintunConfig(adapterName = "OzeroTest"),
    )

    private class FakeWintunApi : WintunApi {
        val calls = mutableListOf<String>()
        val awaitTimeouts = mutableListOf<Int>()
        val sentPackets = mutableListOf<ByteArray>()
        var receivedPacket: ByteArray? = null
        var awaitResult = false
        var sendFailure: Throwable? = null
        var endFailure: Throwable? = null
        var closeAdapterFailure: Throwable? = null
        var closeLibraryFailure: Throwable? = null

        override fun openAdapter(name: String): Pointer? = null
        override fun createAdapter(name: String, type: String): Pointer? = null
        override fun startSession(adapter: Pointer, capacity: Long): Pointer? = null
        override fun receive(session: Pointer): ByteArray? = receivedPacket?.copyOf()

        override fun send(session: Pointer, bytes: ByteArray) {
            sendFailure?.let { throw it }
            sentPackets += bytes.copyOf()
        }

        override fun awaitPacket(session: Pointer, timeoutMs: Int): Boolean {
            awaitTimeouts += timeoutMs
            return awaitResult
        }

        override fun endSession(session: Pointer) {
            calls += "end-session"
            endFailure?.let { throw it }
        }

        override fun closeAdapter(adapter: Pointer) {
            calls += "close-adapter"
            closeAdapterFailure?.let { throw it }
        }

        override fun failure(message: String) = WintunException(message)

        override fun close() {
            calls += "close-library"
            closeLibraryFailure?.let { throw it }
        }
    }

    private companion object {
        val ADAPTER = Pointer.createConstant(0x1000)
        val SESSION = Pointer.createConstant(0x2000)
    }
}
