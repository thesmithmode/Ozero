package ru.ozero.commonvpn

import io.mockk.every
import io.mockk.verify
import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.split.SplitTunnelConfig
import ru.ozero.enginescore.settings.SplitTunnelMode
import kotlin.test.assertFailsWith

class TunBuilderHelperBuildTest : TunBuilderHelperFixture() {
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
}
