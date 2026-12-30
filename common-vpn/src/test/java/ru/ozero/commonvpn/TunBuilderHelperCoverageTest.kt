package ru.ozero.commonvpn

import io.mockk.every
import io.mockk.verify
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.SplitTunnelMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TunBuilderHelperCoverageTest : TunBuilderHelperFixture() {
    @Test
    fun `BYPASS_LAN removes engine default route before public routes are applied`() {
        val spec = baseSpec(
            routeAllV4 = true,
            routeCidrsV4 = listOf("0.0.0.0/0"),
            routeAllV6 = true,
            routeCidrsV6 = listOf("::/0"),
        )

        val routed = spec.forSplitMode(SplitTunnelMode.BYPASS_LAN)

        assertFalse(routed.routeAllV4)
        assertTrue(routed.routeCidrsV4.isEmpty())
        assertFalse(routed.routeAllV6)
        assertEquals(listOf("2000::/3"), routed.routeCidrsV6)
    }

    @Test
    fun `non BYPASS_LAN mode preserves engine routing spec`() {
        val spec = baseSpec(routeAllV4 = true)

        val routed = spec.forSplitMode(SplitTunnelMode.ALL)

        assertSame(spec, routed)
    }

    @Test
    fun `BYPASS_LAN removes explicit engine ipv4 routes too`() {
        val spec = baseSpec(routeAllV4 = false, routeCidrsV4 = listOf("192.168.0.0/16"))

        val routed = spec.forSplitMode(SplitTunnelMode.BYPASS_LAN)

        assertFalse(routed.routeAllV4)
        assertTrue(routed.routeCidrsV4.isEmpty())
        assertTrue(routed.routeCidrsV6.isEmpty())
    }

    @Test
    fun `applyEngineTunSpec applies base session mtu blocking address dns and default v4 route`() {
        val builder = builder()
        val helper = helper(builder)

        helper.applyEngineTunSpec(
            spec = baseSpec(dnsServers = listOf("1.1.1.1", "8.8.8.8")),
            ipv6Enabled = false,
        )

        verify(exactly = 1) { builder.setSession("engine") }
        verify(exactly = 1) { builder.setMtu(1400) }
        verify(exactly = 1) { builder.setBlocking(true) }
        verify(exactly = 1) { builder.addAddress("10.0.0.2", 32) }
        verify(exactly = 1) { builder.addDnsServer("1.1.1.1") }
        verify(exactly = 1) { builder.addDnsServer("8.8.8.8") }
        verify(exactly = 0) { builder.allowFamily(any()) }
        verify(exactly = 1) { builder.addRoute("0.0.0.0", 0) }
    }

    @Test
    fun `applyEngineTunSpec excludes RFC1918 routes when requested`() {
        val builder = builder()

        helper(builder).applyEngineTunSpec(
            spec = baseSpec(excludeRfc1918 = true),
            ipv6Enabled = false,
        )

        verify(exactly = 1) { builder.addRoute("0.0.0.0", 0) }
    }

    @Test
    fun `applyEngineTunSpec falls back to full default route when RFC1918 exclusions are disabled`() {
        val builder = builder()

        helper(builder).applyEngineTunSpec(
            spec = baseSpec(excludeRfc1918 = false),
            ipv6Enabled = false,
        )

        verify(exactly = 1) { builder.addRoute("0.0.0.0", 0) }
    }

    @Test
    fun `applyEngineTunSpec continues when RFC1918 excludeRoute throws`() {
        val builder = builder()
        every { builder.excludeRoute(any()) } throws IllegalArgumentException("bad route")

        helper(builder).applyEngineTunSpec(
            spec = baseSpec(excludeRfc1918 = true),
            ipv6Enabled = false,
        )

        verify(exactly = 1) { builder.addRoute("0.0.0.0", 0) }
    }

    @Test
    fun `applyEngineTunSpec continues when lockdown or metered calls throw`() {
        val builder = builder()
        every { builder.setUnderlyingNetworks(null) } throws IllegalStateException("underlying")
        every { builder.setMetered(false) } throws IllegalStateException("metered")

        helper(builder).applyEngineTunSpec(
            spec = baseSpec(dnsServers = listOf("1.1.1.1")),
            ipv6Enabled = false,
        )

        verify(exactly = 1) { builder.addRoute("0.0.0.0", 0) }
    }

    @Test
    fun `applyEngineTunSpec uses explicit v4 cidr routes`() {
        val builder = builder()
        val helper = helper(builder)

        helper.applyEngineTunSpec(
            spec = baseSpec(
                routeAllV4 = false,
                routeCidrsV4 = listOf("8.8.8.0/24"),
            ),
            ipv6Enabled = false,
        )

        verify(exactly = 1) { builder.addRoute("8.8.8.0", 24) }
        verify(exactly = 0) { builder.addRoute("0.0.0.0", 0) }
        verify(exactly = 0) { builder.addRoute("bad", any()) }
        verify(exactly = 0) { builder.addRoute("9.9.9.9", any()) }
    }

    @Test
    fun `applyEngineTunSpec aborts when a required cidr route is rejected`() {
        val builder = builder()
        every { builder.addRoute("8.8.8.0", 24) } throws IllegalArgumentException("bad route")

        assertFailsWith<IllegalArgumentException> {
            helper(builder).applyEngineTunSpec(
                spec = baseSpec(routeAllV4 = false, routeCidrsV4 = listOf("8.8.8.0/24")),
                ipv6Enabled = false,
            )
        }

        verify(exactly = 1) { builder.addRoute("8.8.8.0", 24) }
    }

    @Test
    fun `invalid required route aborts configuration`() {
        assertFailsWith<IllegalArgumentException> {
            helper(builder()).applyEngineTunSpec(
                spec = baseSpec(routeAllV4 = false, routeCidrsV4 = listOf("bad")),
                ipv6Enabled = false,
            )
        }
    }

    @Test
    fun `all rejected engine DNS servers abort configuration`() {
        val builder = builder()
        every { builder.addDnsServer(any<String>()) } throws IllegalArgumentException("dns")
        assertFailsWith<IllegalStateException> {
            helper(builder).applyEngineTunSpec(baseSpec(dnsServers = listOf("1.1.1.1")), false)
        }
        verify(exactly = 0) { builder.addRoute(any<String>(), any()) }
    }

    @Test
    fun `applyEngineTunSpec skips invalid dns route and continues with valid route`() {
        val builder = builder()
        every { builder.addDnsServer("bad-dns") } throws IllegalArgumentException("dns")

        helper(builder).applyEngineTunSpec(
            spec = baseSpec(
                dnsServers = listOf("bad-dns", "1.1.1.1"),
                routeAllV4 = false,
                routeCidrsV4 = listOf("8.8.8.0/24"),
            ),
            ipv6Enabled = false,
        )

        verify(exactly = 1) { builder.addDnsServer("bad-dns") }
        verify(exactly = 1) { builder.addDnsServer("1.1.1.1") }
        verify(exactly = 1) { builder.addRoute("8.8.8.0", 24) }
    }
}
