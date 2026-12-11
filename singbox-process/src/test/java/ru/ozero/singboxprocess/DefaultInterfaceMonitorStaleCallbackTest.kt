package ru.ozero.singboxprocess

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.os.Handler
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.mockk.anyConstructed
import io.mockk.capture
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

class DefaultInterfaceMonitorStaleCallbackTest {
    @AfterEach
    fun releaseConstructorMocks() {
        unmockkConstructor(Handler::class)
        unmockkConstructor(NetworkRequest.Builder::class)
    }

    @Test
    fun `callback from previous start is ignored after listener registration is replaced`() {
        mockkConstructor(Handler::class)
        mockkConstructor(NetworkRequest.Builder::class)
        val request = mockk<NetworkRequest>()
        every { anyConstructed<NetworkRequest.Builder>().addCapability(any()) } answers {
            self as NetworkRequest.Builder
        }
        every { anyConstructed<NetworkRequest.Builder>().build() } returns request

        val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
        val connectivity = mockk<ConnectivityManager>(relaxed = true)
        every { connectivity.activeNetwork } returns null
        every { connectivity.allNetworks } returns emptyArray()
        every { connectivity.requestNetwork(any(), capture(callbacks)) } just runs
        every { connectivity.requestNetwork(any(), capture(callbacks), any<Handler>()) } just runs
        every { connectivity.registerDefaultNetworkCallback(capture(callbacks)) } just runs
        every { connectivity.registerDefaultNetworkCallback(capture(callbacks), any<Handler>()) } just runs
        every { connectivity.registerBestMatchingNetworkCallback(any(), capture(callbacks), any<Handler>()) } just runs

        val listener = mockk<InterfaceUpdateListener>(relaxed = true)
        val monitor = DefaultInterfaceMonitor(connectivity)
        monitor.start(listener)
        val oldCallback = callbacks.single()

        monitor.start(listener)
        val currentCallback = callbacks.last()
        verify(exactly = 2) { listener.updateDefaultInterface("", -1, false, false) }

        oldCallback.onAvailable(mockk<Network>())

        verify(exactly = 2) { listener.updateDefaultInterface("", -1, false, false) }
        monitor.close(listener)
        verify(exactly = 1) { connectivity.unregisterNetworkCallback(oldCallback) }
        verify(exactly = 1) { connectivity.unregisterNetworkCallback(currentCallback) }
    }
}
