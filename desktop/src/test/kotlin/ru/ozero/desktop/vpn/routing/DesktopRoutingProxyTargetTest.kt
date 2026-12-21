package ru.ozero.desktop.vpn.routing

import java.util.concurrent.CompletableFuture
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.core.SocksCredentials

class DesktopRoutingProxyTargetTest {
    @Test
    fun `normalized local names cannot be used as external bypass targets`() {
        for (host in listOf("Edge.Localhost.", "Printer.LOCAL.")) {
            assertThrows(IllegalArgumentException::class.java) {
                DesktopRoutingProxyTarget.fromRunningSession(
                    session = ProxyEngineSession("127.0.0.1", 1080) {},
                    engineId = "singbox",
                    upstreamHosts = listOf(host),
                )
            }
        }
    }

    @Test
    fun `preserves authenticated SOCKS credentials in sing-box outbound`() {
        val session = ProxyEngineSession(
            "127.0.0.1",
            43127,
            socksCredentials = ru.ozero.desktop.vpn.core.SocksCredentials("user", "secret"),
        ) {}
        DesktopRoutingProxyTarget.fromRunningSession(session, "gfvpn", listOf("edge.example")).use { target ->
            val outbound = JSONObject(target.singboxOutboundJson())
            assertEquals("user", outbound.getString("username"))
            assertEquals("secret", outbound.getString("password"))
            assertEquals("5", outbound.getString("version"))
        }
    }

    @Test
    fun `routing smoke outbound matches the production generator`() {
        val fixture = requireNotNull(javaClass.getResourceAsStream("/singbox-authenticated-socks-outbound.json"))
            .bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        val session = ProxyEngineSession(
            "127.0.0.1",
            1080,
            socksCredentials = SocksCredentials("fixture-user", "fixture-password"),
        ) {}
        DesktopRoutingProxyTarget.fromRunningSession(session, "gfvpn", listOf("edge.example")).use { target ->
            assertTrue(fixture.similar(JSONObject(target.singboxOutboundJson())))
        }
    }

    @Test
    fun `adapts an active loopback SOCKS endpoint into the stable classifier outbound`() {
        val session = ProxyEngineSession("localhost", 43127) {}
        val target = DesktopRoutingProxyTarget.fromRunningSession(
            session = session,
            engineId = "fptn",
            upstreamHosts = listOf("FPTN-EDGE.Example.org."),
        )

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
        assertEquals("fptn", target.engineId)
        assertEquals("127.0.0.1", target.endpointHost)
        assertEquals(43127, target.endpointPort)
        assertEquals(listOf("fptn-edge.example.org"), target.upstreamHosts)
    }

    @Test
    fun `does not request a hardware bypass for a local IPv4 SOCKS endpoint`() {
        val target = DesktopRoutingProxyTarget.fromRunningSession(
            session = ProxyEngineSession("127.8.4.2", 1080) {},
            engineId = "singbox",
            upstreamHosts = listOf("remote.example.org"),
        )

        assertEquals("127.8.4.2", JSONObject(target.singboxOutboundJson()).getString("server"))
        assertEquals(listOf("remote.example.org"), target.upstreamHosts)
        assertTrue(target.upstreamHosts.none { it == "127.8.4.2" })
    }

    @Test
    fun `accepts IPv6 loopback without DNS resolution`() {
        val target = DesktopRoutingProxyTarget.fromRunningSession(
            session = ProxyEngineSession("::1", 1080) {},
            engineId = "singbox",
            upstreamHosts = listOf("2001:4860:4860::8888"),
        )

        assertEquals("::1", JSONObject(target.singboxOutboundJson()).getString("server"))
        assertEquals(listOf("2001:4860:4860::8888"), target.upstreamHosts)
    }

    @Test
    fun `normalizes internationalized upstream names and rejects reserved IP classes`() {
        val target = DesktopRoutingProxyTarget.fromRunningSession(
            session = ProxyEngineSession("127.0.0.1", 1080) {},
            engineId = "engine-1",
            upstreamHosts = listOf("BÜCHER.Example."),
        )

        assertEquals(listOf("xn--bcher-kva.example"), target.upstreamHosts)
        listOf(
            "0.1.2.3",
            "224.0.0.1",
            "::",
            "fe80::1",
            "ff02::1",
        ).forEach { host ->
            assertThrows(IllegalArgumentException::class.java) {
                DesktopRoutingProxyTarget.fromRunningSession(
                    session = ProxyEngineSession("127.0.0.1", 1080) {},
                    engineId = "engine-1",
                    upstreamHosts = listOf(host),
                )
            }
        }
    }

    @Test
    fun `rejects invalid engine identifiers and oversized upstream lists`() {
        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingProxyTarget.fromRunningSession(
                session = ProxyEngineSession("127.0.0.1", 1080) {},
                engineId = "bad id",
                upstreamHosts = listOf("proxy.example.org"),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingProxyTarget.fromRunningSession(
                session = ProxyEngineSession("127.0.0.1", 1080) {},
                engineId = "engine-1",
                upstreamHosts = (1..129).map { "proxy$it.example.org" },
            )
        }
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
                DesktopRoutingProxyTarget.fromRunningSession(
                    session = ProxyEngineSession(host, 1080) {},
                    engineId = "singbox",
                    upstreamHosts = listOf("proxy.example.org"),
                )
            }
        }
    }

    @Test
    fun `rejects invalid remote upstream hosts and canonical duplicates`() {
        listOf(
            "127.0.0.1",
            "::1",
            "localhost",
            "server.local",
            "https://proxy.example",
            "proxy.example:443",
            "169.254.1.1",
        )
            .forEach { host ->
                assertThrows(IllegalArgumentException::class.java) {
                    DesktopRoutingProxyTarget.fromRunningSession(
                        session = ProxyEngineSession("127.0.0.1", 1080) {},
                        engineId = "singbox",
                        upstreamHosts = listOf(host),
                    )
                }
            }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingProxyTarget.fromRunningSession(
                session = ProxyEngineSession("127.0.0.1", 1080) {},
                engineId = "singbox",
                upstreamHosts = listOf("Proxy.Example.org", "proxy.example.org."),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingProxyTarget.fromRunningSession(
                session = ProxyEngineSession("127.0.0.1", 1080) {},
                engineId = "singbox",
                upstreamHosts = emptyList(),
            )
        }
    }

    @Test
    fun `rejects a session that already exited`() {
        val exit = CompletableFuture<Int>()
        val session = ProxyEngineSession("127.0.0.1", 1080, exit) {}
        exit.complete(0)

        assertThrows(IllegalStateException::class.java) {
            DesktopRoutingProxyTarget.fromRunningSession(session, "singbox", listOf("proxy.example.org"))
        }
    }

    @Test
    fun `close invalidates only the adapter and leaves the running proxy session owned by its caller`() {
        var closeCalls = 0
        val session = ProxyEngineSession("127.0.0.1", 1080) { closeCalls++ }
        val target = DesktopRoutingProxyTarget.fromRunningSession(session, "singbox", listOf("proxy.example.org"))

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
        val target = DesktopRoutingProxyTarget.fromRunningSession(session, "singbox", listOf("proxy.example.org"))
        exit.complete(1)

        assertThrows(IllegalStateException::class.java) { target.outbound }
        assertThrows(IllegalStateException::class.java) { target.singboxOutboundJson() }
        assertThrows(IllegalStateException::class.java) { target.upstreamHosts }
    }

    @Test
    fun `upstream validation rejects ambiguous numeric names and special address ranges`() {
        val session = ProxyEngineSession("127.0.0.1", 1080) {}
        val hosts = listOf(
            "", " ", " a.example", "a.example ", "a b.example", "a\u0000b.example",
            "a".repeat(254), "a.localhost", "bad_host.example", "a..example",
            "bücher.".repeat(20) + "example", "edge.example。", "gateway.local",
            "127。0。0。1", "169。254。1。2", "0.1.2.3", "224.0.0.1", "255.255.255.255",
            "::", "ff02::1", "fe80::2", "fe80::2%1", "2001:db8:::2",
        )
        for (host in hosts) {
            assertThrows(IllegalArgumentException::class.java, {
                DesktopRoutingProxyTarget.fromRunningSession(session, "warp", listOf(host))
            }, host)
        }
        val allowed = listOf("169.253.1.1", "223.255.255.255", "BÜCHER.example.")
        DesktopRoutingProxyTarget.fromRunningSession(session, "warp", allowed).use {
            assertEquals(listOf("169.253.1.1", "223.255.255.255", "xn--bcher-kva.example"), it.upstreamHosts)
        }
    }

    @Test
    fun `SOCKS loopback requires canonical octets without embedded whitespace`() {
        for (host in listOf("127.0.0.256", "127.0.0.01", "127.0.0.1 ", "127.0. 0.1", "127.0.x.1")) {
            assertThrows(IllegalArgumentException::class.java) {
                val session = ProxyEngineSession(host, 1080) {}
                DesktopRoutingProxyTarget.fromRunningSession(session, "warp", listOf("edge.example"))
            }
        }
    }
}
