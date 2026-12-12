package ru.ozero.singboxprocess

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.runs
import io.mockk.slot
import io.mockk.unmockkConstructor
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.NetworkInterface
import java.util.Collections
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class DefaultInterfaceMonitorCallbacksTest {
    @AfterEach
    fun releaseConstructorMocks() {
        unmockkConstructor(Handler::class)
        unmockkConstructor(NetworkRequest.Builder::class)
    }

    @Test
    fun `start publishes the current interface and loss clears the published route`() {
        mockkConstructor(Handler::class)
        mockkConstructor(NetworkRequest.Builder::class)
        val request = mockk<NetworkRequest>()
        every { anyConstructed<NetworkRequest.Builder>().addCapability(any()) } answers {
            self as NetworkRequest.Builder
        }
        every { anyConstructed<NetworkRequest.Builder>().build() } returns request

        val availableInterface = NetworkInterface.getNetworkInterfaces()
            ?.let(Collections::list)
            .orEmpty()
            .first { it.index > 0 }
        val network = mockk<Network>()
        val connectivity = mockk<ConnectivityManager>(relaxed = true)
        val linkProperties = mockk<LinkProperties>()
        val capabilities = mockk<NetworkCapabilities>()
        val listener = mockk<InterfaceUpdateListener>(relaxed = true)
        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
        every { connectivity.activeNetwork } returns network
        every { connectivity.allNetworks } returns arrayOf(network)
        every { connectivity.getLinkProperties(network) } returns linkProperties
        every { connectivity.getNetworkCapabilities(network) } returns capabilities
        every { linkProperties.interfaceName } returns availableInterface.name
        every { capabilities.hasCapability(any()) } answers {
            firstArg<Int>() in setOf(
                NetworkCapabilities.NET_CAPABILITY_INTERNET,
                NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED,
                NetworkCapabilities.NET_CAPABILITY_NOT_METERED,
                NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED,
                NetworkCapabilities.NET_CAPABILITY_VALIDATED,
            )
        }
        every { capabilities.hasTransport(any()) } returns false
        every {
            connectivity.registerBestMatchingNetworkCallback(any(), capture(callbackSlot), any<Handler>())
        } just runs
        every { connectivity.requestNetwork(any(), capture(callbackSlot), any<Handler>()) } just runs
        every { connectivity.registerDefaultNetworkCallback(capture(callbackSlot), any<Handler>()) } just runs
        every { connectivity.registerDefaultNetworkCallback(capture(callbackSlot)) } just runs
        every { connectivity.requestNetwork(any(), capture(callbackSlot)) } just runs

        val monitor = DefaultInterfaceMonitor(connectivity)
        monitor.start(listener)

        val interfaceName = slot<String>()
        val interfaceIndex = slot<Int>()
        verify(exactly = 1) {
            listener.updateDefaultInterface(capture(interfaceName), capture(interfaceIndex), false, false)
        }
        assertEquals(availableInterface.name, interfaceName.captured)
        assertEquals(availableInterface.index, interfaceIndex.captured)
        assertEquals(network, monitor.currentPhysicalNetwork())

        val callback = callbackSlot.captured
        assertNotNull(callback)
        every { capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) } returns false
        every { capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED) } returns false
        callback.onCapabilitiesChanged(network, capabilities)
        callback.onLinkPropertiesChanged(network, linkProperties)
        verify(exactly = 2) {
            listener.updateDefaultInterface(availableInterface.name, availableInterface.index, true, true)
        }

        every { connectivity.activeNetwork } returns null
        every { connectivity.allNetworks } returns emptyArray()
        callback.onLost(network)

        verify(exactly = 1) { listener.updateDefaultInterface("", -1, false, false) }
        assertEquals(null, monitor.currentPhysicalNetwork())
        monitor.close(listener)
        callback.onLost(network)
        callback.onAvailable(network)
        monitor.close(listener)
        verify(exactly = 1) { listener.updateDefaultInterface("", -1, false, false) }
        verify(exactly = 1) { connectivity.unregisterNetworkCallback(callback) }
    }
}
