package ru.ozero.desktop.engines.urnetwork

import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

class UrnetworkDesktopEgressTargetTest {
    @Test
    fun `egress metadata exposes validated interface addresses mtu and exact endpoint host routes`() {
        val metadata = createMetadata()

        assertEquals("ozero-urnet", metadata.interfaceName)
        assertEquals(listOf("10.88.0.2/32", "fd88::2/128"), metadata.addresses)
        assertEquals(1500, metadata.mtu)
        assertEquals(
            listOf("198.51.100.9/32", "2001:db8::9/128"),
            metadata.bypassRoutes,
        )
    }

    @Test
    fun `egress metadata rejects incomplete control plane endpoints`() {
        assertThrows(IllegalArgumentException::class.java) {
            UrnetworkDesktopEgressMetadata(
                interfaceName = "ozero-urnet",
                addresses = listOf("10.88.0.2/32"),
                mtu = 1500,
                controlPlaneEndpoints = listOf(
                    UrnetworkControlPlaneEndpoint("api.bringyour.com", "198.51.100.9"),
                ),
            )
        }
    }

    @Test
    fun `egress metadata rejects routes or interface values outside the pinned tunnel contract`() {
        val endpoints = createMetadata().controlPlaneEndpoints
        assertThrows(IllegalArgumentException::class.java) {
            UrnetworkDesktopEgressMetadata(
                interfaceName = "eth0",
                addresses = listOf("10.88.0.2/32", "fd88::2/128"),
                mtu = 1500,
                controlPlaneEndpoints = endpoints,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            UrnetworkDesktopEgressMetadata(
                interfaceName = "ozero-urnet",
                addresses = listOf("0.0.0.0/0"),
                mtu = 1500,
                controlPlaneEndpoints = endpoints,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            UrnetworkDesktopEgressMetadata(
                interfaceName = "ozero-urnet",
                addresses = listOf("10.88.0.2/32", "fd88::2/128"),
                mtu = 65_535,
                controlPlaneEndpoints = endpoints,
            )
        }
    }

    @Test
    fun `control plane resolver returns canonical exact endpoints and requires required hosts`() {
        val resolved = UrnetworkDesktopHostAdapter.resolveControlPlaneEndpoints { host ->
            when (host) {
                "api.bringyour.com" -> listOf("198.51.100.9")
                "connect.bringyour.com" -> listOf("2001:db8::9")
                else -> throw java.net.UnknownHostException()
            }
        }

        assertEquals(
            listOf("198.51.100.9/32", "2001:db8::9/128"),
            resolved.map(UrnetworkControlPlaneEndpoint::bypassRoute).distinct().sorted(),
        )
        assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopHostAdapter.resolveControlPlaneEndpoints { host ->
                if (host == "api.bringyour.com") listOf("198.51.100.9") else emptyList()
            }
        }
        assertThrows(UnknownHostException::class.java) {
            UrnetworkDesktopHostAdapter.resolveControlPlaneEndpoints { host ->
                if (host == "api.bringyour.com") throw UnknownHostException("DoH unavailable")
                listOf("2001:db8::9")
            }
        }
    }

    @Test
    fun `SDK pins contain only protected addresses with empty unresolvable hosts`() {
        val endpoints = createMetadata().controlPlaneEndpoints
        val pins = org.json.JSONObject(UrnetworkDesktopHostAdapter.controlPlanePinsJson(endpoints))
        assertEquals("198.51.100.9", pins.getJSONArray("api.bringyour.com").getString(0))
        assertEquals("2001:db8::9", pins.getJSONArray("connect.bringyour.com").getString(0))
        assertEquals(0, pins.getJSONArray("api.ur.network").length())
        assertEquals(0, pins.getJSONArray("ur.network").length())
        assertEquals(19, pins.length())
        assertThrows(IllegalArgumentException::class.java) {
            UrnetworkDesktopHostAdapter.controlPlanePinsJson(
                endpoints + UrnetworkControlPlaneEndpoint("untrusted.example", "192.0.2.50"),
            )
        }
    }

    @Test
    fun `IPv6 disabled sends no IPv6 pin to SDK`() {
        val endpoints = UrnetworkDesktopHostAdapter.resolveControlPlaneEndpoints(ipv6Enabled = false) {
            listOf("198.51.100.9", "2001:db8::9")
        }
        val pins = org.json.JSONObject(UrnetworkDesktopHostAdapter.controlPlanePinsJson(endpoints))
        for (host in listOf("api.bringyour.com", "connect.bringyour.com")) {
            val addresses = pins.getJSONArray(host)
            assertEquals(1, addresses.length())
            assertEquals("198.51.100.9", addresses.getString(0))
        }
    }

    @Test
    fun `secure endpoint resolver uses DoH for names and never resolves numeric addresses`() {
        val lookedUp = mutableListOf<String>()
        val resolver = UrnetworkDesktopHostAdapter.secureEndpointResolver { hostname ->
            lookedUp += hostname
            arrayOf(InetAddress.getByAddress(byteArrayOf(198.toByte(), 51, 100, 9)))
        }

        assertEquals(listOf("198.51.100.9"), resolver("api.example"))
        assertEquals(listOf("192.0.2.10"), resolver("192.0.2.10"))
        assertEquals(listOf("2001:db8::10"), resolver("2001:db8::10"))
        assertEquals(listOf("api.example"), lookedUp)
    }

    @Test
    fun `secure endpoint resolver fails closed when pinned DoH fails`() {
        val resolver = UrnetworkDesktopHostAdapter.secureEndpointResolver {
            throw UnknownHostException("DoH unavailable")
        }

        assertThrows(UnknownHostException::class.java) { resolver("api.example") }
    }

    @Test
    fun `egress target is not ready until sdk session reports live packet path`() {
        val session = FakeRuntimeSession(ready = true)
        val target = createTarget(session)

        assertFalse(target.isReady)
        assertEquals(UrnetworkDesktopEgressTarget.State.PREPARED, target.currentState)
        target.start(target.metadata.bypassRoutes)

        assertTrue(target.isReady)
        assertEquals(UrnetworkDesktopEgressTarget.State.READY, target.currentState)
        target.close()
        assertEquals(UrnetworkDesktopEgressTarget.State.STOPPED, target.currentState)
    }

    @Test
    fun `egress target refuses sdk startup without all installed endpoint bypasses`() {
        val target = createTarget(FakeRuntimeSession(ready = true))

        assertThrows(IllegalArgumentException::class.java) { target.start(emptyList()) }

        assertFalse(target.isReady)
        assertEquals(UrnetworkDesktopEgressTarget.State.PREPARED, target.currentState)
        target.close()
    }

    @Test
    fun `closing a prepared target releases only its interface and tun lease`() {
        val tunnel = FakePacketTunnel()
        var tunLeaseClosed = false
        val target = UrnetworkDesktopEgressTarget(
            metadata = createMetadata(),
            tunnel = tunnel,
            tunLease = AutoCloseable { tunLeaseClosed = true },
            sessionFactory = { _, _ -> error("SDK session must not start before the classifier lease") },
        )

        target.close()

        assertTrue(tunnel.closed)
        assertTrue(tunLeaseClosed)
        assertEquals(UrnetworkDesktopEgressTarget.State.STOPPED, target.currentState)
    }

    @Test
    fun `egress target refuses readiness if packet session is unhealthy`() {
        val session = FakeRuntimeSession(ready = false)
        val target = createTarget(session)

        assertThrows(IllegalStateException::class.java) { target.start(target.metadata.bypassRoutes) }

        assertFalse(target.isReady)
        assertEquals(UrnetworkDesktopEgressTarget.State.FAILED, target.currentState)
        target.close()
        assertTrue(session.closed)
    }

    @Test
    fun `close during startup prevents publication and closes the returned session`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val tunnel = FakePacketTunnel()
        val session = FakeRuntimeSession(ready = true)
        val target = UrnetworkDesktopEgressTarget(createMetadata(), tunnel, null) { _, _ ->
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            session
        }
        val attempt = CompletableFuture.supplyAsync { runCatching { target.start(target.metadata.bypassRoutes) } }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertThrows(IOException::class.java) { target.close() }
            assertFalse(tunnel.closed)
            assertFalse(target.isReady)
        } finally {
            release.countDown()
        }
        assertTrue(attempt.get(5, TimeUnit.SECONDS).isFailure)
        assertTrue(session.closed)
        assertFalse(target.isReady)
        target.close()
        assertEquals(UrnetworkDesktopEgressTarget.State.STOPPED, target.currentState)
    }

    @Test
    fun `egress target forwards unexpected sdk exit and becomes unready`() {
        val session = FakeRuntimeSession(ready = true)
        val target = createTarget(session)
        target.start(target.metadata.bypassRoutes)
        val failure = IllegalStateException("session exit")

        session.exit.complete(failure)

        assertEquals(failure, target.exitSignal().getNow(null))
        assertFalse(target.isReady)
        assertEquals(UrnetworkDesktopEgressTarget.State.FAILED, target.currentState)
        target.close()
    }

    @Test
    fun `egress target forwards exceptional sdk exit and becomes unready`() {
        val session = FakeRuntimeSession(ready = true)
        val target = createTarget(session)
        target.start(target.metadata.bypassRoutes)
        val failure = IllegalStateException("session exit failed")

        session.exit.completeExceptionally(failure)

        assertEquals(failure, target.exitSignal().getNow(null))
        assertFalse(target.isReady)
        assertEquals(UrnetworkDesktopEgressTarget.State.FAILED, target.currentState)
        target.close()
        assertTrue(session.closed)
    }

    private fun createTarget(session: FakeRuntimeSession) = UrnetworkDesktopEgressTarget(
        metadata = createMetadata(),
        tunnel = FakePacketTunnel(),
        tunLease = null,
        sessionFactory = { _, _ -> session },
    )

    private fun createMetadata() = UrnetworkDesktopEgressMetadata(
        interfaceName = "ozero-urnet",
        addresses = listOf("10.88.0.2/32", "fd88::2/128"),
        mtu = 1500,
        controlPlaneEndpoints = listOf(
            UrnetworkControlPlaneEndpoint("api.bringyour.com", "198.51.100.9"),
            UrnetworkControlPlaneEndpoint("connect.bringyour.com", "2001:db8::9"),
        ),
    )

    private class FakeRuntimeSession(
        private val ready: Boolean,
    ) : UrnetworkDesktopRuntimeSession {
        val exit = CompletableFuture<Throwable>()
        var closed = false
            private set

        override fun isReady(): Boolean = ready && !closed && !exit.isDone

        override fun exitSignal(): CompletableFuture<Throwable> = exit

        override fun close() {
            closed = true
        }
    }

    private class FakePacketTunnel : PacketTunnelDevice {
        override val name = "ozero-urnet"
        var closed = false
            private set

        override fun readPacket(): ByteArray? = null
        override fun writePacket(packet: ByteArray) = Unit
        override fun close() {
            closed = true
        }
    }
}
