package ru.ozero.singboxprocess

import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.nekohasekai.libbox.InterfaceUpdateListener
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], manifest = Config.NONE)
class OreoNetworkCallbackLifecycleTest {
    @Test
    fun `Oreo retries denied default registration on the main looper and ignores retired callbacks`() {
        val manager = mockk<ConnectivityManager>(relaxed = true)
        val listener = mockk<InterfaceUpdateListener>(relaxed = true)
        val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
        val denied = SecurityException("callback permission denied")
        every { manager.activeNetwork } returns null
        every { manager.allNetworks } returns emptyArray()
        every { manager.registerDefaultNetworkCallback(capture(callbacks), any<Handler>()) } answers {
            assertSame(Looper.getMainLooper(), secondArg<Handler>().looper)
            if (callbacks.size == 1) throw denied
        }
        val monitor = DefaultInterfaceMonitor(manager)
        val failure = assertFailsWith<IllegalStateException> { monitor.start(listener) }
        assertSame(denied, failure.cause)
        monitor.close(listener)
        verify(exactly = 0) { manager.unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>()) }

        monitor.start(listener)
        monitor.start(listener)
        assertNotSame(callbacks[1], callbacks[2])
        val network = mockk<Network>()
        callbacks[0].onAvailable(network)
        callbacks[1].onLost(network)
        verify(exactly = 2) { listener.updateDefaultInterface("", -1, false, false) }
        callbacks[2].onLost(network)
        monitor.close(listener)
        callbacks[2].onLost(network)
        verify(exactly = 3) { listener.updateDefaultInterface("", -1, false, false) }
        verify(exactly = 1) { manager.unregisterNetworkCallback(callbacks[1]) }
        verify(exactly = 1) { manager.unregisterNetworkCallback(callbacks[2]) }
    }
}
