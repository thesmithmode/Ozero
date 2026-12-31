package ru.ozero.singboxprocess

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.runs
import io.mockk.unmockkConstructor
import io.mockk.verify
import io.nekohasekai.libbox.InterfaceUpdateListener
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DefaultInterfaceMonitorRecoveryTest {
    private val network = mockk<Network>()
    private val connectivity = mockk<ConnectivityManager>(relaxed = true)
    private val listener = mockk<InterfaceUpdateListener>(relaxed = true)
    private val props = mockk<LinkProperties>()
    private val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
    private val tasks = mutableListOf<Runnable>()

    @BeforeEach
    fun setup() {
        mockkConstructor(Handler::class)
        mockkConstructor(NetworkRequest.Builder::class)
        val request = mockk<NetworkRequest>()
        every {
            anyConstructed<NetworkRequest.Builder>().addCapability(any())
        } answers {
            self as NetworkRequest.Builder
        }
        every { anyConstructed<NetworkRequest.Builder>().build() } returns request
        every { anyConstructed<Handler>().postDelayed(capture(tasks), 100L) } returns true
        every { connectivity.requestNetwork(any(), capture(callbacks)) } just runs
        every { connectivity.activeNetwork } returns network
        every { connectivity.allNetworks } returns arrayOf(network)
        val caps = mockk<NetworkCapabilities>()
        every { caps.hasTransport(any()) } returns false
        every { caps.hasCapability(any()) } returns true
        every { connectivity.getNetworkCapabilities(network) } returns caps
        every { connectivity.getLinkProperties(network) } returns props
        every { props.interfaceName } returns null
    }

    @Test
    fun `independent metering and congestion changes update the same interface`() {
        val physical = java.net.NetworkInterface.getNetworkInterfaces().nextElement()
        val monitor = DefaultInterfaceMonitor(connectivity)
        val caps = mockk<NetworkCapabilities>()
        every { connectivity.getNetworkCapabilities(network) } returns caps
        every { caps.hasCapability(any()) } returns true
        every { caps.hasTransport(any()) } returns false
        every { props.interfaceName } returns physical.name
        monitor.start(listener)
        val callback = callbacks.single()
        for ((metered, congested) in listOf(true to false, false to true, true to true)) {
            every { caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) } returns !metered
            every { caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED) } returns !congested
            callback.onCapabilitiesChanged(network, caps)
            verify(exactly = 1) { listener.updateDefaultInterface(physical.name, physical.index, metered, congested) }
        }
        monitor.close(listener)
        callback.onCapabilitiesChanged(network, caps)
        verify(exactly = 4) { listener.updateDefaultInterface(any(), any(), any(), any()) }
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun `lost network capabilities clear the cached physical network until Android publishes a valid link`() {
        val monitor = DefaultInterfaceMonitor(connectivity)
        assertSame(network, monitor.currentPhysicalNetwork())
        val caps = connectivity.getNetworkCapabilities(network)
        every { connectivity.getNetworkCapabilities(network) } returns null
        assertNull(monitor.currentPhysicalNetwork())
        every { connectivity.getNetworkCapabilities(network) } throws SecurityException("permission revoked")
        assertNull(monitor.currentPhysicalNetwork())
        every { connectivity.getNetworkCapabilities(network) } returns caps
        assertSame(network, monitor.currentPhysicalNetwork())
    }

    @AfterEach
    fun release() {
        unmockkConstructor(Handler::class)
        unmockkConstructor(NetworkRequest.Builder::class)
    }

    @Test
    fun `temporary Java interface lookup failure retries an unvalidated but eligible network`() {
        val monitor = DefaultInterfaceMonitor(connectivity)
        val physical = java.net.NetworkInterface.getNetworkInterfaces().nextElement()
        val capabilities = mockk<NetworkCapabilities>()
        every { capabilities.hasTransport(any()) } returns false
        every { capabilities.hasCapability(any()) } returns true
        every { capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } returns false
        every { connectivity.getNetworkCapabilities(network) } returns capabilities
        every { props.interfaceName } returns physical.name
        io.mockk.mockkStatic(java.net.NetworkInterface::class) {
            every { java.net.NetworkInterface.getByName(physical.name) } throws
                java.net.SocketException("interface not ready") andThen physical
            monitor.start(listener)
            verify(exactly = 0) { listener.updateDefaultInterface(any(), any(), any(), any()) }
            tasks.single().run()
            verify(exactly = 1) { listener.updateDefaultInterface(physical.name, physical.index, false, false) }
            monitor.close(listener)
        }
    }

    @Test
    fun `a failed second registration and an unrelated loss preserve the active listener`() {
        val monitor = DefaultInterfaceMonitor(connectivity)
        val physical = java.net.NetworkInterface.getNetworkInterfaces().nextElement()
        every { props.interfaceName } returns physical.name
        monitor.start(listener)
        val other = mockk<InterfaceUpdateListener>(relaxed = true)
        every { anyConstructed<NetworkRequest.Builder>().build() } throws IllegalStateException("unavailable")
        assertFailsWith<IllegalStateException> { monitor.start(other) }
        every { connectivity.activeNetwork } returns null
        every { connectivity.allNetworks } returns emptyArray()
        callbacks.single().onLost(mockk<Network>())
        assertSame(network, monitor.currentPhysicalNetwork())
        verify(exactly = 2) { listener.updateDefaultInterface(physical.name, physical.index, false, false) }
        verify(exactly = 0) { other.updateDefaultInterface(any(), any(), any(), any()) }
        monitor.close(listener)
        assertNull(monitor.currentPhysicalNetwork())
    }

    @Test
    fun `capability loss between selection and publication defaults to metered and congested`() {
        val monitor = DefaultInterfaceMonitor(connectivity)
        val physical = java.net.NetworkInterface.getNetworkInterfaces().nextElement()
        every { props.interfaceName } returns physical.name
        every { connectivity.allNetworks } returns emptyArray()
        val caps = connectivity.getNetworkCapabilities(network)
        every { connectivity.getNetworkCapabilities(network) } returns caps andThenThrows SecurityException("lost")
        monitor.start(listener)
        verify(exactly = 1) { listener.updateDefaultInterface(physical.name, physical.index, true, true) }
        assertNull(monitor.currentPhysicalNetwork())
        monitor.close(listener)
    }

    @Test
    fun `temporary link access denial schedules a retry that publishes the restored link`() {
        val monitor = DefaultInterfaceMonitor(connectivity)
        val physical = java.net.NetworkInterface.getNetworkInterfaces().nextElement()
        every { props.interfaceName } returns physical.name
        every { connectivity.getLinkProperties(network) } throws SecurityException("lost") andThen props
        monitor.start(listener)
        tasks.single().run()
        verify(exactly = 1) { listener.updateDefaultInterface(physical.name, physical.index, false, false) }
        assertSame(network, monitor.currentPhysicalNetwork())
        monitor.close(listener)
    }

    @Test
    fun `missing link metadata retries exactly nine times before publishing no interface`() {
        val monitor = DefaultInterfaceMonitor(connectivity)
        monitor.start(listener)

        repeat(9) {
            assertEquals(1, tasks.size)
            verify(exactly = 0) { listener.updateDefaultInterface(any(), any(), any(), any()) }
            tasks.removeAt(0).run()
        }

        assertTrue(tasks.isEmpty())
        verify(exactly = 1) { listener.updateDefaultInterface("", -1, false, false) }
        monitor.close(listener)
    }

    @Test
    fun `a newer interface event invalidates older retries in the same registration`() {
        val monitor = DefaultInterfaceMonitor(connectivity)
        val physical = java.net.NetworkInterface.getNetworkInterfaces().nextElement()
        val newNetwork = mockk<Network>()
        val newProps = mockk<LinkProperties>()
        val newCaps = mockk<NetworkCapabilities>()
        every { connectivity.activeNetwork } returns null
        every { connectivity.allNetworks } returns arrayOf(network, newNetwork)
        every { connectivity.getLinkProperties(newNetwork) } returns newProps
        every { connectivity.getNetworkCapabilities(newNetwork) } returns newCaps
        every { newCaps.hasTransport(any()) } returns false
        every { newCaps.hasCapability(any()) } returns true
        every { newProps.interfaceName } returns physical.name
        val oldCaps = connectivity.getNetworkCapabilities(network)!!
        every { oldCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) } returns false

        monitor.start(listener)
        val stale = tasks.removeAt(0)
        callbacks.single().onAvailable(newNetwork)
        verify(exactly = 1) { listener.updateDefaultInterface(physical.name, physical.index, false, false) }

        every { props.interfaceName } returns physical.name
        stale.run()

        verify(exactly = 0) { listener.updateDefaultInterface(any(), any(), true, any()) }
        verify(exactly = 1) { listener.updateDefaultInterface(any(), any(), any(), any()) }
        assertTrue(tasks.isEmpty())
        monitor.close(listener)
    }

    @Test
    fun `a lookup that started earlier cannot publish after a newer callback completed`() {
        val monitor = DefaultInterfaceMonitor(connectivity)
        val physical = java.net.NetworkInterface.getNetworkInterfaces().nextElement()
        val newNetwork = mockk<Network>()
        val newProps = mockk<LinkProperties>()
        val newCaps = mockk<NetworkCapabilities>()
        every { connectivity.activeNetwork } returns null
        every { connectivity.allNetworks } returns arrayOf(network, newNetwork)
        every { connectivity.getLinkProperties(newNetwork) } returns newProps
        every { connectivity.getNetworkCapabilities(newNetwork) } returns newCaps
        every { newCaps.hasTransport(any()) } returns false
        every { newCaps.hasCapability(any()) } returns true
        every { newProps.interfaceName } returns physical.name
        every { props.interfaceName } returns physical.name

        monitor.start(listener)
        val callback = callbacks.single()
        val oldCaps = connectivity.getNetworkCapabilities(network)!!
        val lookup = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { oldCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) } answers {
            lookup.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            false
        }
        val failure = AtomicReference<Throwable?>()
        val worker = Thread {
            failure.set(runCatching { callback.onCapabilitiesChanged(network, oldCaps) }.exceptionOrNull())
        }.apply {
            isDaemon = true
            start()
        }

        try {
            assertTrue(lookup.await(5, TimeUnit.SECONDS))
            callback.onAvailable(newNetwork)
        } finally {
            release.countDown()
            worker.join(5_000L)
            monitor.close(listener)
        }

        assertTrue(!worker.isAlive)
        assertNull(failure.get())
        verify(exactly = 0) { listener.updateDefaultInterface(any(), any(), true, any()) }
        verify(exactly = 2) { listener.updateDefaultInterface(physical.name, physical.index, false, false) }
    }

    @Test
    fun `delayed retry belongs to the registration that scheduled it`() {
        val monitor = DefaultInterfaceMonitor(connectivity)
        monitor.start(listener)
        val stale = tasks.removeAt(0)
        monitor.start(listener)
        every { connectivity.getNetworkCapabilities(network) } returns null

        stale.run()
        verify(exactly = 0) { listener.updateDefaultInterface(any(), any(), any(), any()) }
        tasks.single().run()

        verify(exactly = 1) { listener.updateDefaultInterface("", -1, false, false) }
        assertEquals(2, callbacks.size)
        every { connectivity.unregisterNetworkCallback(callbacks.last()) } throws IllegalStateException("already lost")
        monitor.close(listener)
        callbacks.last().onLost(network)
        verify(exactly = 1) { listener.updateDefaultInterface(any(), any(), any(), any()) }
    }

    @Test
    fun `request construction failure removes registration and permits retry`() {
        val failure = IllegalStateException("invalid request")
        every { anyConstructed<NetworkRequest.Builder>().build() } throws failure
        val monitor = DefaultInterfaceMonitor(connectivity)

        val thrown = assertFailsWith<IllegalStateException> { monitor.start(listener) }

        assertSame(failure, thrown.cause)
        assertTrue(callbacks.isEmpty())
        val request = mockk<NetworkRequest>()
        every { anyConstructed<NetworkRequest.Builder>().build() } returns request
        every { connectivity.activeNetwork } throws SecurityException("unavailable")
        every { connectivity.allNetworks } throws SecurityException("denied")
        monitor.start(listener)
        assertNull(monitor.currentPhysicalNetwork())
        verify(exactly = 1) { listener.updateDefaultInterface("", -1, false, false) }
        monitor.close(listener)
        verify(exactly = 1) { connectivity.unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>()) }
    }
}
