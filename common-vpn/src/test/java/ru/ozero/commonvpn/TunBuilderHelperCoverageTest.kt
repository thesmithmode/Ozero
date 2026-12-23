package ru.ozero.commonvpn

import android.net.VpnService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.split.SplitTunnelConfig
import ru.ozero.enginescore.TunSpec
import ru.ozero.enginescore.settings.SplitTunnelMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TunBuilderHelperCoverageTest {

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
    fun `blackholeIpv6 adds address and default route`() {
        val builder = builder()
        invokeBlackholeIpv6(helper(builder), builder)

        verify(exactly = 1) {
            builder.addAddress(TunBuilderHelper.TUN_ADDRESS_V6, TunBuilderHelper.TUN_PREFIX_LENGTH_V6)
        }
        verify(exactly = 1) { builder.addRoute("::", 0) }
    }

    @Test
    fun `blackholeIpv6 catches builder failure and does not add route`() {
        val builder = builder()
        every {
            builder.addAddress(TunBuilderHelper.TUN_ADDRESS_V6, TunBuilderHelper.TUN_PREFIX_LENGTH_V6)
        } throws IllegalArgumentException("bad address")

        invokeBlackholeIpv6(helper(builder), builder)

        verify(exactly = 1) {
            builder.addAddress(TunBuilderHelper.TUN_ADDRESS_V6, TunBuilderHelper.TUN_PREFIX_LENGTH_V6)
        }
        verify(exactly = 0) { builder.addRoute("::", 0) }
    }

    @Test
    fun `applyEngineTunSpec adds ipv6 address default route and cidr routes from spec`() {
        val defaultBuilder = builder()
        helper(defaultBuilder).applyEngineTunSpec(
            spec = baseSpec(
                allowFamilyV6 = true,
                ipv6Address = "fd00::2",
                ipv6PrefixLength = 128,
                routeAllV6 = true,
            ),
            ipv6Enabled = true,
        )

        verify(exactly = 1) { defaultBuilder.addAddress("fd00::2", 128) }
        verify(exactly = 1) { defaultBuilder.addRoute("::", 0) }

        val cidrBuilder = builder()
        helper(cidrBuilder).applyEngineTunSpec(
            spec = baseSpec(
                allowFamilyV6 = true,
                ipv6Address = "fd00::3",
                ipv6PrefixLength = 64,
                routeAllV6 = false,
                routeCidrsV6 = listOf("2001:db8::/32"),
            ),
            ipv6Enabled = true,
        )

        verify(exactly = 1) { cidrBuilder.addAddress("fd00::3", 64) }
        verify(exactly = 1) { cidrBuilder.addRoute("2001:db8::", 32) }
        verify(exactly = 0) { cidrBuilder.addRoute("::", 0) }
    }

    @Test
    fun `applyEngineTunSpec skips ipv6 address when spec has no ipv6 address`() {
        val builder = builder()

        helper(builder).applyEngineTunSpec(
            spec = baseSpec(allowFamilyV6 = true, ipv6Address = null),
            ipv6Enabled = true,
        )

        verify(exactly = 0) { builder.addAddress("fd00::2", any()) }
        verify(exactly = 0) { builder.addRoute("::", 0) }
    }

    @Test
    fun `applyEngineTunSpec skips ipv6 when allowFamilyV6 is false even if address exists`() {
        val builder = builder()

        helper(builder).applyEngineTunSpec(
            spec = baseSpec(
                allowFamilyV6 = false,
                ipv6Address = "fd00::4",
                ipv6PrefixLength = 128,
                routeAllV6 = true,
            ),
            ipv6Enabled = true,
        )

        verify(exactly = 0) { builder.addAddress("fd00::4", 128) }
        verify(exactly = 0) { builder.addRoute("::", 0) }
    }

    @Test
    fun `applyEngineTunSpec filters ipv6 DNS when ipv6 is disabled`() {
        val builder = builder()

        helper(builder).applyEngineTunSpec(
            spec = baseSpec(
                dnsServers = listOf("1.1.1.1", "2606:4700:4700::1111"),
                allowFamilyV6 = true,
                ipv6Address = "fd00::5",
            ),
            ipv6Enabled = false,
        )

        verify(exactly = 1) { builder.addDnsServer("1.1.1.1") }
        verify(exactly = 0) { builder.addDnsServer("2606:4700:4700::1111") }
    }

    @Test
    fun `applyEngineTunSpec retains ipv6 DNS when ipv6 is routed`() {
        val builder = builder()

        helper(builder).applyEngineTunSpec(
            spec = baseSpec(
                dnsServers = listOf("2606:4700:4700::1111"),
                allowFamilyV6 = true,
                ipv6Address = "fd00::6",
            ),
            ipv6Enabled = true,
        )

        verify(exactly = 1) { builder.addDnsServer("2606:4700:4700::1111") }
    }

    @Test
    fun `ipv6 only DNS cannot configure a tunnel without an IPv6 address`() {
        val builder = builder()

        assertFailsWith<IllegalStateException> {
            helper(builder).applyEngineTunSpec(
                spec = baseSpec(
                    dnsServers = listOf("2606:4700:4700::1111"),
                    allowFamilyV6 = true,
                ),
                ipv6Enabled = true,
            )
        }

        verify(exactly = 0) { builder.addDnsServer(any<String>()) }
        verify(exactly = 0) { builder.addRoute(any<String>(), any()) }
    }

    @Test
    fun `disabled IPv6 cannot provide DNS even when the engine supplies an IPv6 address`() {
        val builder = builder()

        assertFailsWith<IllegalStateException> {
            helper(builder).applyEngineTunSpec(
                spec = baseSpec(
                    dnsServers = listOf("2606:4700:4700::1111"),
                    allowFamilyV6 = true,
                    ipv6Address = "fd00::2",
                ),
                ipv6Enabled = false,
            )
        }

        verify(exactly = 0) { builder.addDnsServer(any<String>()) }
        verify(exactly = 0) { builder.addAddress("fd00::2", any()) }
    }

    @Test
    fun `required routes reject missing addresses and malformed prefixes`() {
        for (cidr in listOf("/24", "8.8.8.0/nope")) {
            val builder = builder()

            assertFailsWith<IllegalArgumentException>(cidr) {
                helper(builder).applyEngineTunSpec(
                    spec = baseSpec(routeAllV4 = false, routeCidrsV4 = listOf(cidr)),
                    ipv6Enabled = false,
                )
            }

            verify(exactly = 0) { builder.addRoute(any<String>(), any()) }
        }
    }

    @Test
    fun `IPv6 in IPv4 fields is rejected before creating a builder`() {
        val helper = TunBuilderHelper(mockk(), builderFactory = { error("Builder must not be created") })
        val invalidSpecs = listOf(
            baseSpec().copy(ipv4Address = "2001:db8::1"),
            baseSpec(routeAllV4 = false, routeCidrsV4 = listOf("8.8.8.0/24", "2001:db8::/32")),
            baseSpec(routeAllV4 = true, routeCidrsV4 = listOf("::/0")),
        )
        for (spec in invalidSpecs) {
            for (enabled in listOf(false, true)) {
                assertFailsWith<IllegalArgumentException> { helper.applyEngineTunSpec(spec, enabled) }
            }
        }
    }

    @Test
    fun `IPv4 fields and enabled IPv6 fields remain routable`() {
        val builder = builder()
        helper(builder).applyEngineTunSpec(
            baseSpec(
                allowFamilyV6 = true,
                ipv6Address = "2001:db8::1",
                ipv6PrefixLength = 64,
                routeAllV4 = false,
                routeCidrsV4 = listOf("8.8.8.0/24"),
                routeCidrsV6 = listOf("2001:db8::/32"),
            ),
            ipv6Enabled = true,
        )
        verify(exactly = 1) { builder.addAddress("10.0.0.2", 32) }
        verify(exactly = 1) { builder.addRoute("8.8.8.0", 24) }
        verify(exactly = 1) { builder.addAddress("2001:db8::1", 64) }
        verify(exactly = 1) { builder.addRoute("2001:db8::", 32) }
    }

    @Test
    fun `buildTunBuilder applies base byedpi address session fallback dns and split config`() {
        val builder = builder()

        helper(builder, packageName = "ru.ozero.app").buildTunBuilder(
            splitConfig = SplitTunnelConfig(mode = SplitTunnelMode.ALL),
        )

        verify(exactly = 1) { builder.addAddress(TunBuilderHelper.TUN_ADDRESS, TunBuilderHelper.TUN_PREFIX_LENGTH) }
        verify(exactly = 1) { builder.setSession("Ozero") }
        verify(exactly = 1) { builder.addDnsServer(TunBuilderHelper.TUN_DNS_SERVERS.first()) }
        verify(exactly = 1) { builder.addRoute("0.0.0.0", 0) }
        verify(exactly = 1) { builder.addDisallowedApplication("ru.ozero.app") }
    }

    @Test
    fun `buildTunBuilder applies lockdown only when requested`() {
        val disabledBuilder = builder()
        helper(disabledBuilder).buildTunBuilder(applyUnderlying = false)

        val enabledBuilder = builder()
        helper(enabledBuilder).buildTunBuilder(applyUnderlying = true)

        verify(exactly = 1) { disabledBuilder.addRoute("0.0.0.0", 0) }
        verify(exactly = 1) { enabledBuilder.addRoute("0.0.0.0", 0) }
    }

    @Test
    fun `buildTunBuilder continues when lockdown and metered calls throw`() {
        val builder = builder()
        every { builder.setUnderlyingNetworks(null) } throws IllegalStateException("underlying")
        every { builder.setMetered(false) } throws IllegalStateException("metered")

        helper(builder).buildTunBuilder(applyUnderlying = true)

        verify(exactly = 1) { builder.addRoute("0.0.0.0", 0) }
    }

    @Test
    fun `buildTunBuilder takes only first custom dns and enables ipv6 route when requested`() {
        val builder = builder()

        helper(builder).buildTunBuilder(
            ipv6Enabled = true,
            customDnsServers = listOf("9.9.9.9", "1.0.0.1"),
        )

        verify(exactly = 1) { builder.addDnsServer("9.9.9.9") }
        verify(exactly = 0) { builder.addDnsServer("1.0.0.1") }
        verify(exactly = 1) {
            builder.addAddress(TunBuilderHelper.TUN_ADDRESS_V6, TunBuilderHelper.TUN_PREFIX_LENGTH_V6)
        }
        verify(exactly = 1) { builder.addRoute("::", 0) }
    }

    @Test
    fun `buildTunBuilder selects an IPv4 DNS server when IPv6 is disabled`() {
        val mixed = builder()
        val v6Only = builder()
        val enabled = builder()

        helper(mixed).buildTunBuilder(customDnsServers = listOf("2001:db8::53", "9.9.9.9"))
        helper(v6Only).buildTunBuilder(customDnsServers = listOf("2001:db8::53"))
        helper(enabled).buildTunBuilder(ipv6Enabled = true, customDnsServers = listOf("2001:db8::53"))

        verify(exactly = 0) { mixed.addDnsServer("2001:db8::53") }
        verify(exactly = 0) { v6Only.addDnsServer("2001:db8::53") }
        verify(exactly = 1) { mixed.addDnsServer("9.9.9.9") }
        verify(exactly = 1) { v6Only.addDnsServer(TunBuilderHelper.TUN_DNS_SERVERS.first()) }
        verify(exactly = 1) { enabled.addDnsServer("2001:db8::53") }
    }

    @Test
    fun `buildTunBuilder aborts when dns fails`() {
        val builder = builder()
        every { builder.addDnsServer("9.9.9.9") } throws IllegalArgumentException("bad dns")
        assertFailsWith<IllegalArgumentException> {
            helper(builder, packageName = "ru.ozero.app").buildTunBuilder(
                splitConfig = SplitTunnelConfig(mode = SplitTunnelMode.BYPASS_LAN),
                customDnsServers = listOf("9.9.9.9"),
            )
        }

        verify(exactly = 1) { builder.addDnsServer("9.9.9.9") }
        verify(exactly = 0) { builder.addDisallowedApplication("ru.ozero.app") }
    }

    @Test
    fun `buildTunBuilder defaults dns and leaves ipv6 outside local proxy when disabled`() {
        val builder = builder()

        helper(builder).buildTunBuilder(
            splitConfig = SplitTunnelConfig(mode = SplitTunnelMode.ALL),
            ipv6Enabled = false,
            customDnsServers = emptyList(),
        )

        verify(exactly = 1) { builder.addDnsServer(TunBuilderHelper.TUN_DNS_SERVERS.first()) }
        verify(exactly = 0) {
            builder.addAddress(TunBuilderHelper.TUN_ADDRESS_V6, TunBuilderHelper.TUN_PREFIX_LENGTH_V6)
        }
        verify(exactly = 0) { builder.addRoute("::", 0) }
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

    private fun helper(
        builder: VpnService.Builder,
        packageName: String = "ru.ozero.test",
    ): TunBuilderHelper {
        val service = mockk<VpnService>()
        every { service.packageName } returns packageName
        return TunBuilderHelper(service, builderFactory = { builder })
    }

    private fun builder(): VpnService.Builder = mockk(relaxed = true) {
        every { setSession(any()) } returns this@mockk
        every { setMtu(any()) } returns this@mockk
        every { setBlocking(any()) } returns this@mockk
        every { addAddress(any<String>(), any()) } returns this@mockk
        every { addDnsServer(any<String>()) } returns this@mockk
        every { allowFamily(any()) } returns this@mockk
        every { addRoute(any<String>(), any()) } returns this@mockk
        every { excludeRoute(any()) } returns this@mockk
        every { addAllowedApplication(any()) } returns this@mockk
        every { addDisallowedApplication(any()) } returns this@mockk
        every { setMetered(any()) } returns this@mockk
        every { setUnderlyingNetworks(any()) } returns this@mockk
    }

    private fun invokeBlackholeIpv6(helper: TunBuilderHelper, builder: VpnService.Builder) {
        val method = TunBuilderHelper::class.java.getDeclaredMethod(
            "blackholeIpv6",
            VpnService.Builder::class.java,
            String::class.java,
        )
        method.isAccessible = true
        method.invoke(helper, builder, "test")
    }

    private fun baseSpec(
        dnsServers: List<String> = emptyList(),
        allowFamilyV6: Boolean = false,
        ipv6Address: String? = null,
        ipv6PrefixLength: Int = 0,
        routeAllV4: Boolean = true,
        routeAllV6: Boolean = false,
        routeCidrsV4: List<String> = emptyList(),
        routeCidrsV6: List<String> = emptyList(),
        excludeRfc1918: Boolean = false,
    ): TunSpec = TunSpec(
        sessionName = "engine",
        mtu = 1400,
        blocking = true,
        ipv4Address = "10.0.0.2",
        ipv4PrefixLength = 32,
        dnsServers = dnsServers,
        allowFamilyV6 = allowFamilyV6,
        ipv6Address = ipv6Address,
        ipv6PrefixLength = ipv6PrefixLength,
        routeAllV4 = routeAllV4,
        routeAllV6 = routeAllV6,
        routeCidrsV4 = routeCidrsV4,
        routeCidrsV6 = routeCidrsV6,
        excludeRfc1918 = excludeRfc1918,
    )
}
