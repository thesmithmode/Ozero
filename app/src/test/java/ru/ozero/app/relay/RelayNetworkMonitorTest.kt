package ru.ozero.app.relay

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RelayNetworkMonitorTest {
    private val manager = mockk<ConnectivityManager>(relaxed = true)
    private val bridge = mockk<UrnetworkSdkBridge>(relaxed = true)
    private val requests = mutableListOf<NetworkRequest>()
    private val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
    private val pauses = mutableListOf<Boolean>()
    private val monitor = RelayNetworkMonitor(manager, bridge)

    init {
        every { manager.requestNetwork(capture(requests), capture(callbacks), 100) } returns Unit
        every { bridge.setProvidePaused(capture(pauses)) } returns Unit
    }

    @Test
    fun wifiModeRequiresInternetAndEitherWifiOrEthernet() {
        monitor.start(UrnetworkProvideNetworkMode.WIFI)
        val request = requests.single()
        assertTrue(request.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
        assertTrue(request.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
        assertTrue(request.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        assertFalse(request.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))

        val callback = callbacks.single()
        val network = ShadowNetwork.newInstance(1)
        callback.onCapabilitiesChanged(network, capabilities(NetworkCapabilities.TRANSPORT_WIFI, false))
        callback.onCapabilitiesChanged(network, capabilities(NetworkCapabilities.TRANSPORT_WIFI, true))
        callback.onCapabilitiesChanged(network, capabilities(NetworkCapabilities.TRANSPORT_ETHERNET, true))
        callback.onCapabilitiesChanged(network, capabilities(NetworkCapabilities.TRANSPORT_CELLULAR, true))
        callback.onUnavailable()

        assertEquals(listOf(true, false, false, true, true), pauses)
    }

    @Test
    fun allModeAcceptsCellularAndIgnoresLossOfSupersededNetwork() {
        monitor.start(UrnetworkProvideNetworkMode.ALL)
        val request = requests.single()
        assertTrue(request.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
        assertFalse(request.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
        assertFalse(request.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        val first = ShadowNetwork.newInstance(1)
        val second = ShadowNetwork.newInstance(2)
        val callback = callbacks.single()

        callback.onAvailable(first)
        callback.onAvailable(second)
        callback.onLost(first)
        assertEquals(listOf(false, false), pauses)
        callback.onCapabilitiesChanged(second, capabilities(NetworkCapabilities.TRANSPORT_CELLULAR, false))
        callback.onCapabilitiesChanged(second, capabilities(NetworkCapabilities.TRANSPORT_CELLULAR, true))
        callback.onLost(second)
        callback.onLost(second)

        assertEquals(listOf(false, false, true, false, true), pauses)
    }

    @Test
    fun replacingRegistrationSurvivesUnregisterFailureAndReleasesEachCallbackOnce() {
        monitor.stop()
        monitor.start(UrnetworkProvideNetworkMode.WIFI)
        val first = callbacks.single()
        every { manager.unregisterNetworkCallback(first) } throws IllegalArgumentException("already lost")

        monitor.start(UrnetworkProvideNetworkMode.ALL)
        val second = callbacks.last()
        monitor.stop()
        monitor.stop()

        assertEquals(2, callbacks.size)
        verify(exactly = 1) { manager.unregisterNetworkCallback(first) }
        verify(exactly = 1) { manager.unregisterNetworkCallback(second) }
        assertTrue(pauses.isEmpty())
    }

    @Test
    fun failedRegistrationCanBeStoppedAndRetried() {
        every { manager.requestNetwork(any<NetworkRequest>(), any<ConnectivityManager.NetworkCallback>(), 100) } throws
            SecurityException("permission denied")
        monitor.start(UrnetworkProvideNetworkMode.ALL)
        monitor.stop()
        monitor.stop()
        verify(exactly = 1) { manager.unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>()) }

        every { manager.requestNetwork(capture(requests), capture(callbacks), 100) } returns Unit
        monitor.start(UrnetworkProvideNetworkMode.WIFI)
        callbacks.single().onUnavailable()
        assertEquals(listOf(true), pauses)
    }

    private fun capabilities(transport: Int, internet: Boolean): NetworkCapabilities =
        ShadowNetworkCapabilities.newInstance().also { capabilities ->
            Shadows.shadowOf(capabilities).apply {
                addTransportType(transport)
                if (internet) addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
        }
}
