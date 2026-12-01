package ru.ozero.desktop.vpn.routing

import java.util.concurrent.CompletableFuture
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.ProxyEngineSession

class DesktopRoutingProxyTargetTest {
    @Test
    fun `adapts an active loopback SOCKS endpoint into the stable classifier outbound`() {
        val session = ProxyEngineSession("localhost", 43127) {}
        val target = DesktopRoutingProxyTarget.fromRunningSession(session)

        val outbound = JSONObject(target.singboxOutboundJson())
        val rules = DesktopRoutingPolicySingboxCompiler.compile(
            policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
            activeEngine = target.outbound,
        )

        assertEquals("socks", outbound.getString("type"))
        assertEquals(DesktopRoutingProxyTarget.OUTBOUND_TAG, outbound.getString("tag"))
        assertEquals("127.0.0.1", outbound.getString("server"))
        assertEquals(43127, outbound.getInt("server_port"))
        assertEquals(target.outbound.tag, rules.getJSONObject(0).getString("outbound"))
        assertEquals(listOf("127.0.0.1"), target.upstreamHosts)
    }

    @Test
    fun `preserves a validated IPv4 loopback endpoint for bypass routes`() {
        val target = DesktopRoutingProxyTarget.fromRunningSession(ProxyEngineSession("127.8.4.2", 1080) {})

        assertEquals("127.8.4.2", JSONObject(target.singboxOutboundJson()).getString("server"))
        assertEquals(listOf("127.8.4.2"), target.upstreamHosts)
    }

    @Test
    fun `accepts IPv6 loopback without DNS resolution`() {
        val target = DesktopRoutingProxyTarget.fromRunningSession(ProxyEngineSession("::1", 1080) {})

        assertEquals("::1", JSONObject(target.singboxOutboundJson()).getString("server"))
        assertEquals(listOf("::1"), target.upstreamHosts)
    }

    @Test
    fun `rejects hostnames non-loopback addresses and noncanonical endpoints`() {
        listOf(
            "proxy.example",
            "192.0.2.10",
            "127.1",
            "127.0.0.1:1080",
            " 127.0.0.1",
            "::2",
            "0:0:0:0:0:0:0:1",
        ).forEach { host ->
            assertThrows(IllegalArgumentException::class.java) {
                DesktopRoutingProxyTarget.fromRunningSession(ProxyEngineSession(host, 1080) {})
            }
        }
    }

    @Test
    fun `rejects a session that already exited`() {
        val exit = CompletableFuture<Int>()
        val session = ProxyEngineSession("127.0.0.1", 1080, exit) {}
        exit.complete(0)

        assertThrows(IllegalStateException::class.java) {
            DesktopRoutingProxyTarget.fromRunningSession(session)
        }
    }

    @Test
    fun `close invalidates only the adapter and leaves the running proxy session owned by its caller`() {
        var closeCalls = 0
        val session = ProxyEngineSession("127.0.0.1", 1080) { closeCalls++ }
        val target = DesktopRoutingProxyTarget.fromRunningSession(session)

        target.close()
        target.close()

        assertTrue(session.isAlive())
        assertEquals(0, closeCalls)
        assertThrows(IllegalStateException::class.java) { target.outbound }
        assertThrows(IllegalStateException::class.java) { target.singboxOutboundJson() }
        assertThrows(IllegalStateException::class.java) { target.upstreamHosts }
    }

    @Test
    fun `does not expose an outbound after its engine session exits`() {
        val exit = CompletableFuture<Int>()
        val session = ProxyEngineSession("127.0.0.1", 1080, exit) {}
        val target = DesktopRoutingProxyTarget.fromRunningSession(session)
        exit.complete(1)

        assertThrows(IllegalStateException::class.java) { target.outbound }
        assertThrows(IllegalStateException::class.java) { target.singboxOutboundJson() }
        assertThrows(IllegalStateException::class.java) { target.upstreamHosts }
    }
}
