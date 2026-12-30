package ru.ozero.commonvpn

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import kotlin.test.assertFailsWith

class TunBuilderHelperIpv6Test : TunBuilderHelperFixture() {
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
}
