package ru.ozero.commonvpn

import android.net.IpPrefix
import android.net.VpnService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.commonvpn.split.SplitTunnelConfig
import ru.ozero.enginescore.TunSpec
import ru.ozero.enginescore.settings.SplitTunnelMode
import kotlin.test.assertEquals
import kotlin.test.assertSame

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class TunNetworkTransitionTest {
    private val service = mockk<VpnService> { every { packageName } returns "ru.ozero.test" }
    private val builder = mockk<VpnService.Builder>(relaxed = true) {
        every { setSession(any()) } returns this@mockk
        every { setMtu(any()) } returns this@mockk
        every { setBlocking(any()) } returns this@mockk
        every { addAddress(any<String>(), any()) } returns this@mockk
        every { addRoute(any<String>(), any()) } returns this@mockk
        every { addDnsServer(any<String>()) } returns this@mockk
        every { setMetered(any()) } returns this@mockk
        every { setUnderlyingNetworks(null) } returns this@mockk
    }
    private val helper = TunBuilderHelper(service) { builder }
    private val spec = TunSpec(
        sessionName = "full",
        mtu = 1280,
        blocking = false,
        ipv4Address = "192.0.2.1",
        ipv4PrefixLength = 32,
        dnsServers = listOf("192.0.2.53", "2001:db8::53"),
        allowFamilyV6 = true,
        ipv6Address = "2001:db8::1",
        ipv6PrefixLength = 128,
        routeAllV6 = true,
        excludeRfc1918 = true,
    )

    @Test
    fun fullStackFollowsNetworkChangesAndExcludesExactlyTheThreePrivateRanges() {
        val excluded = mutableListOf<IpPrefix>()
        every { builder.excludeRoute(capture(excluded)) } returns builder
        assertSame(builder, helper.applyEngineTunSpec(spec, ipv6Enabled = true))
        assertEquals(listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16"), excluded.map { it.toString() })
        verifyOrder {
            builder.setUnderlyingNetworks(null)
            builder.addDnsServer("192.0.2.53")
            builder.addDnsServer("2001:db8::53")
            builder.setMetered(false)
            builder.addRoute("0.0.0.0", 0)
            builder.excludeRoute(any())
            builder.addRoute("::", 0)
        }
    }

    @Test
    fun platformRejectionOfOptionalNetworkFlagsPreservesBothDefaultRoutes() {
        every { builder.setUnderlyingNetworks(null) } throws SecurityException()
        every { builder.setMetered(false) } throws IllegalStateException()
        every { builder.excludeRoute(any()) } throws IllegalArgumentException()
        assertSame(builder, helper.applyEngineTunSpec(spec, ipv6Enabled = true))
        verifyOrder {
            builder.setUnderlyingNetworks(null)
            builder.setMetered(false)
            builder.addRoute("0.0.0.0", 0)
            builder.excludeRoute(any())
            builder.addRoute("::", 0)
        }
    }

    @Config(sdk = [29])
    @Test
    fun api29KeepsFullRouteAndSetsUnmeteredWithoutIpv6() {
        helper.applyEngineTunSpec(spec, ipv6Enabled = false)
        verifyOrder {
            builder.setUnderlyingNetworks(null)
            builder.addDnsServer("192.0.2.53")
            builder.setMetered(false)
            builder.addRoute("0.0.0.0", 0)
        }
        verify(exactly = 0) { builder.addDnsServer("2001:db8::53") }
        verify(exactly = 0) { builder.addRoute("::", 0) }
    }

    @Test
    fun proxyDoesNotPinNetworksAndFallsBackToSelfWhenAllowedAppWasUninstalled() {
        every { builder.addAllowedApplication("removed") } throws
            android.content.pm.PackageManager.NameNotFoundException()
        every { builder.addAllowedApplication("ru.ozero.test") } returns builder
        val split = SplitTunnelConfig(mode = SplitTunnelMode.ALLOWLIST, allowlist = setOf("removed"))
        helper.buildTunBuilder(split, ipv6Enabled = false, customDnsServers = spec.dnsServers)
        verify(exactly = 0) { builder.setUnderlyingNetworks(any()) }
        verifyOrder {
            builder.addDnsServer("192.0.2.53")
            builder.setMetered(false)
            builder.addRoute("0.0.0.0", 0)
            builder.addAllowedApplication("removed")
            builder.addAllowedApplication("ru.ozero.test")
        }
    }
}
