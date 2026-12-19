package ru.ozero.desktop.engines.urnetwork

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

class UrnetworkDesktopEgressTargetCleanupRetryTest {
    @Test
    fun `closing a prepared Windows target releases the tunnel even without a Linux helper lease`() {
        val events = mutableListOf<String>()
        val target = UrnetworkDesktopEgressTarget(
            metadata = metadata(),
            tunnel = RecordingTunnel(events, closeFailureAttempts = 1),
            tunLease = null,
            sessionFactory = { _, _ -> error("Unexpected session") },
        )
        assertThrows(IOException::class.java) { target.close() }
        assertEquals(UrnetworkDesktopEgressTarget.State.FAILED, target.currentState)
        target.close()
        target.close()
        assertEquals(listOf("tunnel.close", "tunnel.close"), events)
        assertEquals(UrnetworkDesktopEgressTarget.State.STOPPED, target.currentState)
    }

    @Test
    fun `prepared cleanup never closes an already released tunnel when retrying the helper lease`() {
        val events = mutableListOf<String>()
        var attempts = 0
        val target = UrnetworkDesktopEgressTarget(
            metadata = metadata(),
            tunnel = RecordingTunnel(events),
            tunLease = AutoCloseable {
                events += "lease.close"
                if (++attempts == 1) throw IOException("busy")
            },
            sessionFactory = { _, _ -> error("Unexpected session") },
        )
        assertThrows(IOException::class.java) { target.close() }
        target.close()
        assertEquals(listOf("tunnel.close", "lease.close", "lease.close"), events)
        assertEquals(UrnetworkDesktopEgressTarget.State.STOPPED, target.currentState)
    }

    @Test
    fun `startup cleanup retries only the tunnel that failed to close`() {
        val events = mutableListOf<String>()
        val tunnelCloseAttempts = AtomicInteger()
        val tunLeaseCloseAttempts = AtomicInteger()
        val tunnel = RecordingTunnel(events, closeFailureAttempts = 1, closeAttempts = tunnelCloseAttempts)
        val startupFailure = IllegalStateException("URnetwork SDK startup failed")
        val target = UrnetworkDesktopEgressTarget(
            metadata = metadata(),
            tunnel = tunnel,
            tunLease = AutoCloseable {
                events += "tun.close"
                tunLeaseCloseAttempts.incrementAndGet()
            },
            sessionFactory = { _, _ -> throw startupFailure },
        )

        val failure = assertThrows(IllegalStateException::class.java) {
            target.start(target.metadata.bypassRoutes)
        }

        assertSame(startupFailure, failure)
        assertTrue(failure.suppressed.isNotEmpty())
        assertEquals(UrnetworkDesktopEgressTarget.State.FAILED, target.currentState)
        assertFalse(target.isReady)
        assertSame(startupFailure, target.exitSignal().getNow(null))
        assertEquals(1, tunnelCloseAttempts.get())
        assertEquals(1, tunLeaseCloseAttempts.get())

        target.close()

        assertEquals(UrnetworkDesktopEgressTarget.State.STOPPED, target.currentState)
        assertEquals(2, tunnelCloseAttempts.get())
        assertEquals(1, tunLeaseCloseAttempts.get())
        assertEquals(listOf("tunnel.close", "tun.close", "tunnel.close"), events)
        target.close()
        assertEquals(2, tunnelCloseAttempts.get())
    }

    @Test
    fun `session close failure retains started target for cleanup retry`() {
        val events = mutableListOf<String>()
        val tunnelCloseAttempts = AtomicInteger()
        val tunLeaseCloseAttempts = AtomicInteger()
        val tunnel = RecordingTunnel(events, closeAttempts = tunnelCloseAttempts)
        val tunLease = AutoCloseable {
            events += "tun.close"
            tunLeaseCloseAttempts.incrementAndGet()
        }
        val closeFailure = IOException("URnetwork session cleanup failed")
        val session = OwningRuntimeSession(tunnel, tunLease, events, closeFailure)
        val target = UrnetworkDesktopEgressTarget(
            metadata = metadata(),
            tunnel = tunnel,
            tunLease = tunLease,
            sessionFactory = { activeTunnel, activeTunLease ->
                assertSame(tunnel, activeTunnel)
                assertSame(tunLease, activeTunLease)
                session
            },
        )
        target.start(target.metadata.bypassRoutes)

        val failure = assertThrows(IOException::class.java) { target.close() }

        assertSame(closeFailure, failure.cause)
        assertEquals(UrnetworkDesktopEgressTarget.State.FAILED, target.currentState)
        assertFalse(target.isReady)
        assertEquals(1, session.closeAttempts.get())
        assertEquals(0, tunnelCloseAttempts.get())
        assertEquals(0, tunLeaseCloseAttempts.get())

        target.close()

        assertEquals(UrnetworkDesktopEgressTarget.State.STOPPED, target.currentState)
        assertEquals(2, session.closeAttempts.get())
        assertEquals(1, tunnelCloseAttempts.get())
        assertEquals(1, tunLeaseCloseAttempts.get())
        assertEquals(listOf("session.close", "session.close", "tunnel.close", "tun.close"), events)
    }

    private fun metadata() = UrnetworkDesktopEgressMetadata(
        interfaceName = "ozero-urnet",
        addresses = listOf("10.88.0.2/32", "fd88::2/128"),
        mtu = 1500,
        controlPlaneEndpoints = listOf(
            UrnetworkControlPlaneEndpoint("api.bringyour.com", "198.51.100.9"),
            UrnetworkControlPlaneEndpoint("connect.bringyour.com", "2001:db8::9"),
        ),
    )

    private class RecordingTunnel(
        private val events: MutableList<String>,
        private val closeFailureAttempts: Int = 0,
        private val closeAttempts: AtomicInteger = AtomicInteger(),
    ) : PacketTunnelDevice {
        override val name = "ozero-urnet"

        override fun readPacket(): ByteArray? = null

        override fun writePacket(packet: ByteArray) = Unit

        override fun close() {
            events += "tunnel.close"
            if (closeAttempts.incrementAndGet() <= closeFailureAttempts) {
                throw IOException("packet tunnel close failed")
            }
        }
    }

    private class OwningRuntimeSession(
        private val tunnel: PacketTunnelDevice,
        private val tunLease: AutoCloseable,
        private val events: MutableList<String>,
        private val closeFailure: Throwable,
    ) : UrnetworkDesktopRuntimeSession {
        val closeAttempts = AtomicInteger()
        private val exit = CompletableFuture<Throwable>()

        override fun isReady(): Boolean = true

        override fun exitSignal(): CompletableFuture<Throwable> = exit

        override fun close() {
            events += "session.close"
            if (closeAttempts.incrementAndGet() == 1) throw closeFailure
            tunnel.close()
            tunLease.close()
        }
    }
}
