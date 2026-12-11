package ru.ozero.enginegfvpn

import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.net.Inet6Address
import java.net.InetAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class GfVpnNetworkDnsSelectionMatrixTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val connectivity get() = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val shadow get() = Shadows.shadowOf(connectivity)

    @Before
    fun resetNetworks() {
        shadow.clearAllNetworks()
        shadow.setDefaultNetworkActive(false)
    }

    @Test
    fun `prefers validated physical DNS over earlier unvalidated network`() {
        val (first, second) = twoNetworks()
        configure(first, physical(validated = false), "9.9.9.9")
        configure(second, physical(validated = true), "1.1.1.1", "8.8.8.8")

        assertEquals("1.1.1.1,8.8.8.8", GfVpnNetworkDns.current(context))
    }

    @Test
    fun `uses first physical network when none is validated`() {
        val (first, second) = twoNetworks()
        configure(first, physical(validated = false), "9.9.9.9")
        configure(second, physical(validated = false), "1.1.1.1")

        assertEquals("9.9.9.9", GfVpnNetworkDns.current(context))
    }

    @Test
    fun `active physical network takes precedence until its DNS is unavailable`() {
        shadow.setDefaultNetworkActive(true)
        val active = addNetwork(ConnectivityManager.TYPE_MOBILE)
        assertEquals(active, connectivity.activeNetwork)
        configure(active, physical(validated = false), "9.9.9.9")
        configure(addNetwork(302), physical(validated = true), "1.1.1.1")

        assertEquals("9.9.9.9", GfVpnNetworkDns.current(context))
        shadow.setLinkProperties(active, LinkProperties())
        assertEquals("1.1.1.1", GfVpnNetworkDns.current(context))
    }

    @Test
    fun `validated network without link properties does not hide later validated DNS`() {
        val (first, second) = twoNetworks()
        shadow.setNetworkCapabilities(first, physical(validated = true))
        configure(second, physical(validated = true), "1.1.1.1")

        assertEquals("1.1.1.1", GfVpnNetworkDns.current(context))
    }

    @Test
    fun `ignores vpn and networks without internet or capabilities`() {
        val vpnCaps = ShadowNetworkCapabilities.newInstance()
        Shadows.shadowOf(vpnCaps).apply {
            addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        }
        configure(addNetwork(321), vpnCaps, "10.0.0.53")
        configure(addNetwork(322), ShadowNetworkCapabilities.newInstance(), "9.9.9.9")
        addNetwork(323)

        assertEquals("", GfVpnNetworkDns.current(context))
    }

    @Test
    fun `missing or restricted connectivity service returns empty DNS`() {
        val missing = object : ContextWrapper(context) {
            override fun getSystemService(name: String): Any? = null
        }
        val restricted = object : ContextWrapper(context) {
            override fun getSystemService(name: String): Any = throw SecurityException()
        }

        assertEquals("", GfVpnNetworkDns.current(missing))
        assertEquals("", GfVpnNetworkDns.current(restricted))
    }

    @Test
    fun `format removes null local and duplicate addresses and strips ipv6 scope`() {
        val scoped = Inet6Address.getByAddress(
            "fe80::1%7",
            byteArrayOf(0xfe.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
            7,
        )
        val dns = GfVpnNetworkDns.format(
            listOf(null, InetAddress.getByName("0.0.0.0"), InetAddress.getLoopbackAddress(), scoped, scoped),
        )

        assertEquals(scoped.hostAddress.substringBefore('%'), dns)
    }

    private fun addNetwork(id: Int) = ShadowNetwork.newInstance(id).also { shadow.addNetwork(it, null) }

    private fun twoNetworks(): Array<Network> {
        addNetwork(301)
        addNetwork(302)
        return connectivity.allNetworks
    }

    private fun configure(network: Network, capabilities: NetworkCapabilities, vararg dns: String) {
        shadow.setNetworkCapabilities(network, capabilities)
        val properties = LinkProperties().apply {
            setDnsServers(dns.map { InetAddress.getByName(it) })
        }
        shadow.setLinkProperties(network, properties)
    }

    private fun physical(validated: Boolean): NetworkCapabilities {
        val caps = ShadowNetworkCapabilities.newInstance()
        Shadows.shadowOf(caps).apply {
            addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            if (validated) addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
        return caps
    }
}
