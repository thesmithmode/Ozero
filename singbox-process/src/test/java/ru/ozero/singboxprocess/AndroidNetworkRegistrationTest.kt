package ru.ozero.singboxprocess

import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.nekohasekai.libbox.ExchangeContext
import io.nekohasekai.libbox.InterfaceUpdateListener
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AndroidNetworkRegistrationTest {
    private val connectivity = mockk<ConnectivityManager>(relaxed = true)
    private val callback = slot<ConnectivityManager.NetworkCallback>()

    private fun registerAndClose() {
        val listener = mockk<InterfaceUpdateListener>(relaxed = true)
        every { connectivity.activeNetwork } returns null
        every { connectivity.allNetworks } returns emptyArray<Network>()
        val monitor = DefaultInterfaceMonitor(connectivity)
        monitor.start(listener)
        monitor.close(listener)
        verify(exactly = 1) { connectivity.unregisterNetworkCallback(callback.captured) }
    }

    @Test
    fun `modern registration is released with the same network callback`() {
        every {
            connectivity.registerBestMatchingNetworkCallback(any(), capture(callback), any<Handler>())
        } returns Unit
        registerAndClose()
    }

    @Test
    @Config(sdk = [28])
    fun `Android Pie requests a physical network with handler and rejects raw DNS`() {
        every { connectivity.requestNetwork(any(), capture(callback), any<Handler>()) } returns Unit
        registerAndClose()
        val transport = AndroidLocalDnsTransport(DefaultInterfaceMonitor(connectivity))
        assertFalse(transport.raw())
        assertFailsWith<IllegalStateException> { transport.exchange(ExchangeContext(), byteArrayOf()) }
    }

    @Test
    @Config(sdk = [26])
    fun `Oreo registers default network callback with handler`() {
        every { connectivity.registerDefaultNetworkCallback(capture(callback), any<Handler>()) } returns Unit
        registerAndClose()
    }

    @Test
    @Config(sdk = [24])
    fun `Nougat uses default network callback without a handler`() {
        every { connectivity.registerDefaultNetworkCallback(capture(callback)) } returns Unit
        registerAndClose()
    }
}
