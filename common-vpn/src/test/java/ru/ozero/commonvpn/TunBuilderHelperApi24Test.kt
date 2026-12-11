package ru.ozero.commonvpn

import android.app.Application
import android.net.VpnService
import android.os.Build
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import ru.ozero.enginescore.TunSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24], application = Application::class)
class TunBuilderHelperApi24Test {

    @Test
    fun applyEngineTunSpecUsesPreAndroidQBehaviorAndDoesNotExcludeLanRoutes() {
        val builder = builder()
        helper(builder).applyEngineTunSpec(
            spec = baseSpec(excludeRfc1918 = true),
            ipv6Enabled = false,
        )

        verify(exactly = 1) { builder.addRoute("0.0.0.0", 0) }
        verify(exactly = 1) { builder.setUnderlyingNetworks(null) }
    }

    @Test
    fun buildTunBuilderSkipsMeteredOnPreAndroidQ() {
        val builder = builder()

        helper(builder).buildTunBuilder()

        verify(exactly = 1) { builder.addDnsServer(TunBuilderHelper.TUN_DNS_SERVERS.first()) }
    }

    @Test
    fun applyUnderlyingLockdownReturnsBeforeLollipopMr1() {
        val builder = builder()

        val originalSdk = Build.VERSION.SDK_INT
        val result = try {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", Build.VERSION_CODES.LOLLIPOP)
            helper(builder).buildTunBuilder(applyUnderlying = true)
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", originalSdk)
        }

        verify(exactly = 0) { builder.setUnderlyingNetworks(null) }
        org.junit.Assert.assertSame(builder, result)
        verify(exactly = 1) { builder.setSession("Ozero") }
    }

    private fun helper(builder: VpnService.Builder): TunBuilderHelper {
        val service = mockk<VpnService>()
        every { service.packageName } returns "ru.ozero.test"
        return TunBuilderHelper(service) { builder }
    }

    private fun builder(): VpnService.Builder = mockk(relaxed = true) {
        every { setSession(any()) } returns this@mockk
        every { setMtu(any()) } returns this@mockk
        every { setBlocking(any()) } returns this@mockk
        every { addAddress(any<String>(), any()) } returns this@mockk
        every { addDnsServer(any<String>()) } returns this@mockk
        every { addRoute(any<String>(), any()) } returns this@mockk
        every { addDisallowedApplication(any()) } returns this@mockk
    }

    private fun baseSpec(excludeRfc1918: Boolean): TunSpec = TunSpec(
        sessionName = "engine",
        mtu = 1400,
        blocking = true,
        ipv4Address = "10.0.0.2",
        ipv4PrefixLength = 32,
        dnsServers = emptyList(),
        routeAllV4 = true,
        excludeRfc1918 = excludeRfc1918,
    )
}
