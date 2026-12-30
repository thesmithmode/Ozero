package ru.ozero.enginegfvpn

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.enginescore.TunSpec

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class GfVpnEngineTunSpecTest {
    @Test
    @Config(sdk = [24])
    fun `legacy Android uses public DNS in the TUN specification`() = verifyTunSpec("1.1.1.1")

    @Test
    @Config(sdk = [34])
    fun `modern Android uses mapped DNS in the TUN specification`() = verifyTunSpec("198.18.0.2")

    private fun verifyTunSpec(dns: String) = runBlocking {
        val engine = GfVpnEngine(RuntimeEnvironment.getApplication())
        assertEquals(
            TunSpec(
                sessionName = "Ozero gfVPN",
                mtu = 8500,
                blocking = false,
                ipv4Address = "198.18.0.1",
                ipv4PrefixLength = 32,
                dnsServers = listOf(dns),
                allowFamilyV4 = true,
                allowFamilyV6 = false,
                ipv6Address = null,
                ipv6PrefixLength = 0,
                excludeRfc1918 = false,
                routeAllV4 = true,
                routeAllV6 = false,
                routeCidrsV4 = emptyList(),
                routeCidrsV6 = emptyList(),
            ),
            engine.tunSpec(),
        )
    }
}
