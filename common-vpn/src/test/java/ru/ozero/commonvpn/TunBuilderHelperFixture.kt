package ru.ozero.commonvpn

import android.net.VpnService
import io.mockk.every
import io.mockk.mockk
import ru.ozero.enginescore.TunSpec

abstract class TunBuilderHelperFixture {
    protected fun helper(
        builder: VpnService.Builder,
        packageName: String = "ru.ozero.test",
    ): TunBuilderHelper {
        val service = mockk<VpnService>()
        every { service.packageName } returns packageName
        return TunBuilderHelper(service, builderFactory = { builder })
    }

    protected fun builder(): VpnService.Builder = mockk(relaxed = true) {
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

    protected fun invokeBlackholeIpv6(helper: TunBuilderHelper, builder: VpnService.Builder) {
        val method = TunBuilderHelper::class.java.getDeclaredMethod(
            "blackholeIpv6",
            VpnService.Builder::class.java,
            String::class.java,
        )
        method.isAccessible = true
        method.invoke(helper, builder, "test")
    }

    protected fun baseSpec(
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
