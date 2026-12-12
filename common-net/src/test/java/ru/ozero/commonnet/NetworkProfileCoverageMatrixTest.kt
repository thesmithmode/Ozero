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
import java.net.InetAddress
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class NetworkProfileCoverageMatrixTest {

    @Test
    fun `wrong connectivity service type and absent capabilities return none`() {
        val wrongTypeContext = mockk<Context>()
        every { wrongTypeContext.getSystemService(Context.CONNECTIVITY_SERVICE) } returns Any()
        assertEquals(NetworkProfile.NONE, AndroidNetworkProfileDetector(wrongTypeContext).current())

        val context = mockk<Context>()
        val manager = mockk<ConnectivityManager>()
        val network = mockk<Network>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns manager
        every { manager.activeNetwork } returns network
        every { manager.getNetworkCapabilities(network) } returns null

        assertEquals(NetworkProfile.NONE, AndroidNetworkProfileDetector(context).current())
    }

    @Test
    fun `all known transport flags select the matching highest priority transport`() {
        val cases = listOf(
            setOf(NetworkCapabilities.TRANSPORT_VPN) to NetworkProfile.Transport.VPN,
            setOf(NetworkCapabilities.TRANSPORT_CELLULAR) to NetworkProfile.Transport.MOBILE,
            setOf(NetworkCapabilities.TRANSPORT_ETHERNET) to NetworkProfile.Transport.ETHERNET,
            setOf(NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_WIFI) to
                NetworkProfile.Transport.VPN,
        )

        cases.forEach { (transports, expected) ->
            assertEquals(expected, profileFor(transports).transport, "transports=$transports")
        }
    }

    @Test
    fun `route scan skips inaccessible and non default entries before hashing default gateway`() {
        val inaccessible = mockk<RouteInfo>()
        val nonDefault = mockk<RouteInfo>()
        val default = mockk<RouteInfo>()
        every { inaccessible.isDefaultRoute } throws SecurityException("route is not visible")
        every { nonDefault.isDefaultRoute } returns false
        every { default.isDefaultRoute } returns true
        every { default.gateway } returns InetAddress.getByName("192.0.2.9")

        val link = mockk<LinkProperties>()
        every { link.routes } returns listOf(inaccessible, nonDefault, default)
        every { link.interfaceName } returns "wlan0"

        val profile = profileFor(setOf(NetworkCapabilities.TRANSPORT_WIFI), link)

        assertEquals(NetworkProfile.Transport.WIFI, profile.transport)
        assertEquals(16, profile.id.length)
    }

    @Test
    fun `empty route list and absent interface still produce a stable profile`() {
        val link = mockk<LinkProperties>()
        every { link.routes } returns emptyList()
        every { link.interfaceName } returns null

        val profile = profileFor(setOf(NetworkCapabilities.TRANSPORT_WIFI), link)

        assertEquals(NetworkProfile.Transport.WIFI, profile.transport)
        assertEquals(
            profile.id,
            profileFor(setOf(NetworkCapabilities.TRANSPORT_WIFI), link).id,
        )
    }

    @Test
    fun `gateway-less default route and null link properties are both tolerated`() {
        val route = mockk<RouteInfo>()
        every { route.isDefaultRoute } returns true
        every { route.gateway } returns null
        val link = mockk<LinkProperties>()
        every { link.routes } returns listOf(route)
        every { link.interfaceName } returns null

        val withMissingGateway = profileFor(setOf(NetworkCapabilities.TRANSPORT_WIFI), link)
        val withoutLink = profileFor(setOf(NetworkCapabilities.TRANSPORT_WIFI), null)

        assertEquals(NetworkProfile.Transport.WIFI, withMissingGateway.transport)
        assertEquals(NetworkProfile.Transport.WIFI, withoutLink.transport)
        assertEquals(16, withoutLink.id.length)
    }

    @Test
    fun unknownTransportRetainsInterfaceIdentityWhenRouteMetadataIsUnavailable() {
        val link = mockk<LinkProperties>()
        every<List<RouteInfo>?> { link.routes } returns null
        every { link.interfaceName } returns "test0"
        val missing = profileFor(emptySet(), link)
        assertEquals(NetworkProfile.Transport.OTHER, missing.transport)
        assertNotEquals(NetworkProfile.NONE, missing)

        every { link.routes } returns emptyList()
        assertEquals(missing, profileFor(emptySet(), link))
        every { link.interfaceName } returns "test1"
        assertNotEquals(missing.id, profileFor(emptySet(), link).id)
    }

    private fun profileFor(
        transports: Set<Int>,
        link: LinkProperties? = null,
    ): NetworkProfile {
        val context = mockk<Context>()
        val manager = mockk<ConnectivityManager>()
        val network = mockk<Network>()
        val capabilities = mockk<NetworkCapabilities>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns manager
        every { manager.activeNetwork } returns network
        every { manager.getNetworkCapabilities(network) } returns capabilities
        every { manager.getLinkProperties(network) } returns link
        every { capabilities.hasTransport(any()) } answers { firstArg<Int>() in transports }
        return AndroidNetworkProfileDetector(context).current()
    }
}
