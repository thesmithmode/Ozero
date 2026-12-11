package ru.ozero.enginegfvpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowConnectivityManager
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.net.Inet6Address
import java.net.InetAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class GfVpnNetworkDnsSelectionMatrixTest {
    @Test
    fun `prefers validated physical DNS over earlier unvalidated network`() {
        val context = RuntimeEnvironment.getApplication()
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadow = Shadows.shadowOf(connectivity) as ShadowConnectivityManager
        addNetwork(shadow, 301, physical(validated = false), "9.9.9.9")
        addNetwork(shadow, 302, physical(validated = true), "1.1.1.1", "8.8.8.8")

        assertEquals("1.1.1.1,8.8.8.8", GfVpnNetworkDns.current(context))
    }

    @Test
    fun `uses first usable physical network when none is validated`() {
        val context = RuntimeEnvironment.getApplication()
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadow = Shadows.shadowOf(connectivity) as ShadowConnectivityManager
        addNetwork(shadow, 311, physical(validated = false), "9.9.9.9")
        addNetwork(shadow, 312, physical(validated = false), "1.1.1.1")

        assertEquals("9.9.9.9", GfVpnNetworkDns.current(context))
    }

    @Test
    fun `ignores vpn only networks and networks without physical internet capability`() {
        val context = RuntimeEnvironment.getApplication()
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadow = Shadows.shadowOf(connectivity) as ShadowConnectivityManager
        val vpn = ShadowNetwork.newInstance(321)
        val vpnCaps = ShadowNetworkCapabilities.newInstance().apply {
            addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        }
        shadow.addNetwork(vpn, null)
        shadow.setNetworkCapabilities(vpn, vpnCaps)
        shadow.setLinkProperties(vpn, properties("10.0.0.53"))

        assertEquals("", GfVpnNetworkDns.current(context))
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

    private fun addNetwork(
        shadow: ShadowConnectivityManager,
        id: Int,
        capabilities: NetworkCapabilities,
        vararg dns: String,
    ) {
        val network = ShadowNetwork.newInstance(id)
        shadow.addNetwork(network, null)
        shadow.setNetworkCapabilities(network, capabilities)
        shadow.setLinkProperties(network, properties(*dns))
    }

    private fun physical(validated: Boolean): NetworkCapabilities =
        ShadowNetworkCapabilities.newInstance().apply {
            addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            if (validated) addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        }

    private fun properties(vararg dns: String) = LinkProperties().apply {
        setDnsServers(dns.map { InetAddress.getByName(it) })
    }
}
