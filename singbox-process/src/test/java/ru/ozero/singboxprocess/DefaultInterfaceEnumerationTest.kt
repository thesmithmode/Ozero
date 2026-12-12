package ru.ozero.singboxprocess

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.system.OsConstants
import io.nekohasekai.libbox.Libbox
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DefaultInterfaceEnumerationTest {
    @Test
    fun `stale networks missing capabilities or link details are skipped independently`() {
        val connectivity = mockk<ConnectivityManager>()
        val networks = List(8) { mockk<Network>() }
        val eligible = capabilities(
            setOf(NetworkCapabilities.NET_CAPABILITY_INTERNET, NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED),
            emptySet(),
        )
        every { connectivity.allNetworks } returns networks.toTypedArray()
        every { connectivity.getNetworkCapabilities(any()) } returns eligible
        every { connectivity.getNetworkCapabilities(networks[0]) } throws SecurityException()
        every { connectivity.getNetworkCapabilities(networks[1]) } returns capabilities(emptySet(), emptySet())
        every { connectivity.getLinkProperties(networks[2]) } throws SecurityException()
        every { connectivity.getLinkProperties(networks[3]) } returns null
        every { connectivity.getNetworkCapabilities(networks[4]) } returns eligible andThen null
        every { connectivity.getNetworkCapabilities(networks[5]) } returns eligible andThenThrows SecurityException()
        for (index in 4..7) {
            val props = mockk<LinkProperties>()
            every { connectivity.getLinkProperties(networks[index]) } returns props
            every { props.interfaceName } returns if (index == 7) "  " else null
        }
        assertFalse(singboxNetworkInterfaces(connectivity).hasNext())
    }

    @Test
    fun `interface name lost during conversion invalidates the previously resolved link`() {
        val connectivity = mockk<ConnectivityManager>()
        val network = mockk<Network>()
        val props = mockk<LinkProperties>()
        val physical = NetworkInterface.getNetworkInterfaces().nextElement()
        every { connectivity.allNetworks } returns arrayOf(network)
        every { connectivity.getNetworkCapabilities(network) } returns capabilities(
            setOf(NetworkCapabilities.NET_CAPABILITY_INTERNET, NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED),
            emptySet(),
        )
        every { connectivity.getLinkProperties(network) } returns props
        for (missing in listOf(null, "   ")) {
            every { props.interfaceName } returns physical.name andThen missing
            assertFalse(singboxNetworkInterfaces(connectivity).hasNext())
        }
    }

    @Test
    fun `enumerates an eligible physical interface with dns and transport flags`() {
        val javaInterface = NetworkInterface.getNetworkInterfaces()
            ?.let(Collections::list)
            .orEmpty()
            .first { it.index > 0 }
        val network = mockk<Network>()
        val connectivity = mockk<ConnectivityManager>()
        val capabilities = capabilities(
            capabilities = setOf(
                NetworkCapabilities.NET_CAPABILITY_INTERNET,
                NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED,
                NetworkCapabilities.NET_CAPABILITY_NOT_METERED,
            ),
            transports = setOf(NetworkCapabilities.TRANSPORT_WIFI),
        )
        val linkProperties = mockk<LinkProperties>()
        every { connectivity.allNetworks } returns arrayOf(network)
        every { connectivity.getNetworkCapabilities(network) } returns capabilities
        every { connectivity.getLinkProperties(network) } returns linkProperties
        every { linkProperties.interfaceName } returns javaInterface.name
        every { linkProperties.dnsServers } returns listOf(InetAddress.getByName("192.0.2.53"))

        val iterator = singboxNetworkInterfaces(connectivity)

        assertTrue(iterator.hasNext())
        val value = iterator.next()
        assertEquals(javaInterface.name, value.name)
        assertEquals(javaInterface.index, value.index)
        assertEquals(Libbox.InterfaceTypeWIFI, value.type)
        assertFalse(value.metered)
        assertTrue(value.flags and OsConstants.IFF_UP != 0)
        assertTrue(value.flags and OsConstants.IFF_RUNNING != 0)
        assertEquals(listOf("192.0.2.53"), iteratorValues(value.dnsServer))
    }

    @Test
    fun `skips eligible networks without Java interface metadata`() {
        val network = mockk<Network>()
        val connectivity = mockk<ConnectivityManager>()
        val capabilities = capabilities(
            capabilities = setOf(
                NetworkCapabilities.NET_CAPABILITY_INTERNET,
                NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED,
            ),
            transports = setOf(NetworkCapabilities.TRANSPORT_ETHERNET),
        )
        val linkProperties = mockk<LinkProperties>()
        every { connectivity.allNetworks } returns arrayOf(network)
        every { connectivity.getNetworkCapabilities(network) } returns capabilities
        every { connectivity.getLinkProperties(network) } returns linkProperties
        every { linkProperties.interfaceName } returns "ozero-interface-that-does-not-exist"

        val iterator = singboxNetworkInterfaces(connectivity)

        assertFalse(iterator.hasNext())
    }

    @Test
    fun `skips vpn and restricted networks before Java interface lookup`() {
        val vpn = mockk<Network>()
        val restricted = mockk<Network>()
        val connectivity = mockk<ConnectivityManager>()
        every { connectivity.allNetworks } returns arrayOf(vpn, restricted)
        every { connectivity.getNetworkCapabilities(vpn) } returns capabilities(
            setOf(NetworkCapabilities.NET_CAPABILITY_INTERNET, NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED),
            setOf(NetworkCapabilities.TRANSPORT_VPN),
        )
        every { connectivity.getNetworkCapabilities(restricted) } returns capabilities(
            setOf(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            setOf(NetworkCapabilities.TRANSPORT_WIFI),
        )

        assertFalse(singboxNetworkInterfaces(connectivity).hasNext())
    }

    @Test
    fun `metered networks preserve transport and empty DNS metadata`() {
        val physical = Collections.list(NetworkInterface.getNetworkInterfaces()).first { it.index > 0 }
        val connectivity = mockk<ConnectivityManager>()
        val network = mockk<Network>()
        val properties = mockk<LinkProperties>()
        every { connectivity.allNetworks } returns arrayOf(network)
        every { connectivity.getLinkProperties(network) } returns properties
        every { properties.interfaceName } returns physical.name
        every { properties.dnsServers } returns emptyList()

        listOf(
            setOf(NetworkCapabilities.TRANSPORT_CELLULAR) to Libbox.InterfaceTypeCellular,
            setOf(NetworkCapabilities.TRANSPORT_ETHERNET) to Libbox.InterfaceTypeEthernet,
            emptySet<Int>() to Libbox.InterfaceTypeOther,
        ).forEach { (transports, expected) ->
            val caps = capabilities(
                setOf(NetworkCapabilities.NET_CAPABILITY_INTERNET, NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED),
                transports,
            )
            every { connectivity.getNetworkCapabilities(network) } returns caps

            val iterator = singboxNetworkInterfaces(connectivity)
            val value = iterator.next()

            assertEquals(expected, value.type)
            assertTrue(value.metered)
            assertEquals(physical.mtu, value.mtu)
            assertEquals(0, value.dnsServer.len())
            assertFalse(value.dnsServer.hasNext())
            assertFalse(iterator.hasNext())
        }
    }

    @Test
    fun `interface disappearing during enumeration is skipped without dropping the remaining network`() {
        val connectivity = mockk<ConnectivityManager>()
        val network = mockk<Network>()
        val props = mockk<LinkProperties>()
        val physical = mockk<NetworkInterface>()
        val eligible = capabilities(
            setOf(NetworkCapabilities.NET_CAPABILITY_INTERNET, NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED),
            emptySet(),
        )
        every { connectivity.allNetworks } returns arrayOf(network)
        every { connectivity.getNetworkCapabilities(network) } returns eligible
        every { connectivity.getLinkProperties(network) } returns props
        every { props.interfaceName } returns "mobile0"
        every { props.dnsServers } returns emptyList()
        every { physical.name } returns "mobile0"
        every { physical.index } returns 0 andThen 27
        val disappeared = java.net.SocketException("interface disappeared")
        every { physical.mtu } throws disappeared
        every { physical.interfaceAddresses } throws disappeared
        every { physical.isLoopback } throws disappeared
        every { physical.isPointToPoint } throws disappeared
        every { physical.supportsMulticast() } throws disappeared
        mockkStatic(NetworkInterface::class) {
            every { NetworkInterface.getNetworkInterfaces() } throws disappeared andThen null
            every { NetworkInterface.getByName("mobile0") } throws disappeared andThen physical
            assertFalse(singboxNetworkInterfaces(connectivity).hasNext())
            assertFalse(singboxNetworkInterfaces(connectivity).hasNext())
            val current = singboxNetworkInterfaces(connectivity).next()
            assertEquals(27, current.index)
            assertEquals(0, current.mtu)
            assertFalse(current.addresses.hasNext())
            assertEquals(OsConstants.IFF_UP or OsConstants.IFF_RUNNING, current.flags)
        }
    }

    @Test
    fun `point to point link flags survive loss of internet capability during conversion`() {
        val connectivity = mockk<ConnectivityManager>()
        val network = mockk<Network>()
        val props = mockk<LinkProperties>()
        val physical = mockk<NetworkInterface>()
        val eligible = capabilities(
            setOf(NetworkCapabilities.NET_CAPABILITY_INTERNET, NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED),
            emptySet(),
        )
        val offline = capabilities(emptySet(), emptySet())
        every { connectivity.allNetworks } returns arrayOf(network)
        every { connectivity.getNetworkCapabilities(network) } returns eligible andThen offline
        every { connectivity.getLinkProperties(network) } returns props
        every { props.interfaceName } returns "ppp0"
        every { props.dnsServers } returns emptyList()
        every { physical.name } returns "ppp0"
        every { physical.index } returns 17
        every { physical.mtu } returns 1400
        every { physical.interfaceAddresses } returns emptyList()
        every { physical.isLoopback } returns false
        every { physical.isPointToPoint } returns true
        every { physical.supportsMulticast() } returns false
        mockkStatic(NetworkInterface::class) {
            every { NetworkInterface.getNetworkInterfaces() } returns Collections.enumeration(listOf(physical))
            val current = singboxNetworkInterfaces(connectivity).next()
            assertEquals(OsConstants.IFF_POINTOPOINT, current.flags)
            assertEquals(1400, current.mtu)
        }
    }

    private fun capabilities(
        capabilities: Set<Int>,
        transports: Set<Int>,
    ): NetworkCapabilities = mockk {
        every { hasCapability(any()) } answers { firstArg<Int>() in capabilities }
        every { hasTransport(any()) } answers { firstArg<Int>() in transports }
    }

    private fun iteratorValues(iterator: io.nekohasekai.libbox.StringIterator): List<String> =
        buildList { while (iterator.hasNext()) add(iterator.next()) }
}
