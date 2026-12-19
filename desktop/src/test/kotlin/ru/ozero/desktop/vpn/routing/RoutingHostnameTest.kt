package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import java.net.InetAddress

class RoutingHostnameTest {
    @Test
    fun `ASCII wire labels accept internal hyphens and reject invalid separators and lengths`() {
        val maximum = List(3) { "a".repeat(63) }.plus("z".repeat(61)).joinToString(".")
        for (host in listOf("localhost", "a.3", "xn--bcher-kva.example", maximum)) {
            assertTrue(RoutingHostname.isValidAscii(host), host)
        }
        for (host in listOf(
            "", ".a", "a.", "a..b", "-a.b", "a-.b", "a_b.c", "a:b.c", "a b.c", "a\u007f.b", "ä.b",
            "x".repeat(64), maximum + "z",
        )) {
            assertFalse(RoutingHostname.isValidAscii(host), host)
        }
    }

    @Test
    fun `policy target and resolver retain distinct root dot and local name rules after IDN conversion`() {
        val calls = mutableListOf<String>()
        val resolver = UpstreamBypassResolver(lookup = { host ->
            calls += host
            arrayOf(InetAddress.getByAddress(byteArrayOf(1, 2, 3, 4)))
        })
        val input = "BÜCHER.Example"
        val ascii = "xn--bcher-kva.example"
        assertEquals(ascii, DesktopRoutingPolicyJson.normalizeDomain(input))
        assertThrows(IllegalArgumentException::class.java) { DesktopRoutingPolicyJson.normalizeDomain("$input.") }
        val session = ProxyEngineSession("127.0.0.1", 1080) {}
        fun target(host: String) = DesktopRoutingProxyTarget.fromRunningSession(session, "warp", listOf(host))
        target("$input.").use { assertEquals(listOf(ascii), it.upstreamHosts) }
        assertEquals(listOf("1.2.3.4/32"), resolver.resolve(listOf("$input.", "$ascii.")))
        assertEquals(listOf("$ascii."), calls)
        for (host in listOf("localhost", "edge.localhost.", "proxy.local", "127。0。0。1", "host.example。")) {
            assertThrows(IllegalArgumentException::class.java, { target(host) }, host)
        }
        assertThrows(IllegalArgumentException::class.java) { resolver.resolve(listOf("host.example。")) }
        assertEquals(listOf("$ascii."), calls)
    }

    @Test
    fun `invalid numeric candidates cannot fall through to a DNS lookup`() {
        val resolver = UpstreamBypassResolver(lookup = { throw AssertionError("Unexpected lookup for $it") })
        for (invalid in listOf(".", "127.01.0.1", "192.0.2.256", "2001:db8:::1")) {
            assertThrows(IllegalArgumentException::class.java) { resolver.resolve(listOf(invalid)) }
            assertEquals(listOf("192.0.2.1/32"), resolver.resolve(listOf("192.0.2.1"), listOf(invalid)))
        }
    }
}
