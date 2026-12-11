package ru.ozero.commonnet

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class AndroidNetworkProfileDetectorBranchesTest {

    @Test
    fun `returns NONE when active network has no capabilities`() {
        val (context, manager, network) = networkContext()
        every { manager.getNetworkCapabilities(network) } returns null

        assertEquals(NetworkProfile.NONE, AndroidNetworkProfileDetector(context).current())
    }

    @Test
    fun `maps VPN mobile and ethernet transports and gives VPN priority`() {
        val cases = listOf(
            listOf(true, true, true, true) to NetworkProfile.Transport.VPN,
            listOf(false, false, true, false) to NetworkProfile.Transport.MOBILE,
            listOf(false, false, false, true) to NetworkProfile.Transport.ETHERNET,
        )

        cases.forEach { (flags, expected) ->
            val (context, manager, network) = networkContext()
            val capabilities = mockk<NetworkCapabilities>()
            every { manager.getNetworkCapabilities(network) } returns capabilities
            every { manager.getLinkProperties(network) } returns null
            stubTransports(capabilities, flags)

            assertEquals(expected, AndroidNetworkProfileDetector(context).current().transport)
        }
    }

    @Test
    fun `uses a non default safe fallback when route inspection throws`() {
        val (context, manager, network) = networkContext()
        val capabilities = mockk<NetworkCapabilities>()
        val link = mockk<LinkProperties>()
        val route = mockk<RouteInfo>()
        every { manager.getNetworkCapabilities(network) } returns capabilities
        every { manager.getLinkProperties(network) } returns link
        every { link.routes } returns listOf(route)
        every { link.interfaceName } returns null
        every { route.isDefaultRoute } throws IllegalStateException("route unavailable")
        stubTransports(capabilities, listOf(false, false, false, false))

        val profile = AndroidNetworkProfileDetector(context).current()

        assertEquals(NetworkProfile.Transport.OTHER, profile.transport)
        assertNotEquals(NetworkProfile.NONE_ID, profile.id)
    }

    @Test
    fun `handles empty routes and missing interface metadata`() {
        val (context, manager, network) = networkContext()
        val capabilities = mockk<NetworkCapabilities>()
        val link = mockk<LinkProperties>()
        every { manager.getNetworkCapabilities(network) } returns capabilities
        every { manager.getLinkProperties(network) } returns link
        every { link.routes } returns emptyList()
        every { link.interfaceName } returns null
        stubTransports(capabilities, listOf(false, true, false, false))

        assertEquals(NetworkProfile.Transport.WIFI, AndroidNetworkProfileDetector(context).current().transport)
    }

    private fun networkContext(): Triple<Context, ConnectivityManager, Network> {
        val context = mockk<Context>()
        val manager = mockk<ConnectivityManager>()
        val network = mockk<Network>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns manager
        every { manager.activeNetwork } returns network
        return Triple(context, manager, network)
    }

    private fun stubTransports(capabilities: NetworkCapabilities, flags: List<Boolean>) {
        every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) } returns flags[0]
        every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns flags[1]
        every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) } returns flags[2]
        every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) } returns flags[3]
    }
}
