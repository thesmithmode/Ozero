package ru.ozero.singboxprocess

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.system.OsConstants
import io.mockk.every
import io.mockk.mockk
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class SingboxNetworkAndDescriptorHandoffTest {
    @Test
    fun `loopback link is identified even when Android reports Internet and unrestricted capabilities`() {
        val loopback = requireNotNull(NetworkInterface.getByInetAddress(InetAddress.getByName("127.0.0.1")))
        val manager = mockk<ConnectivityManager>()
        val network = mockk<Network>()
        val link = mockk<LinkProperties>()
        val capabilities = mockk<NetworkCapabilities>()
        every { manager.allNetworks } returns arrayOf(network)
        every { manager.getLinkProperties(network) } returns link
        every { manager.getNetworkCapabilities(network) } returns capabilities
        every { capabilities.hasCapability(any()) } returns true
        every { capabilities.hasTransport(any()) } returns false
        every { link.interfaceName } returns loopback.name
        every { link.dnsServers } returns emptyList()

        val interfaces = singboxNetworkInterfaces(manager)
        assertTrue(interfaces.hasNext())
        val result = interfaces.next()
        assertEquals(loopback.index, result.index)
        assertEquals(loopback.name, result.name)
        assertTrue(result.flags and OsConstants.IFF_LOOPBACK != 0)
        assertTrue(result.flags and OsConstants.IFF_UP != 0)
        assertFalse(interfaces.hasNext())
    }

    @Test
    fun `simultaneous host shutdown and startup rollback close the detached descriptor exactly once`() {
        val workers = Executors.newFixedThreadPool(3)
        val start = CyclicBarrier(3)
        try {
            repeat(128) { fd ->
                val closed = AtomicInteger()
                val descriptor = DetachedTunFd(fd) {
                    assertEquals(fd, it)
                    closed.incrementAndGet()
                }
                val results = List(3) { worker ->
                    workers.submit<Boolean> {
                        start.await(5, TimeUnit.SECONDS)
                        if (worker == 0) descriptor.closeIfDetached() else descriptor.closeOwnedByHost()
                    }
                }
                assertEquals(1, results.count { it.get(5, TimeUnit.SECONDS) })
                assertEquals(1, closed.get())
                assertEquals(TunFdOwnershipState.CLOSED, descriptor.state)
                assertFalse(descriptor.closeOwnedByHost())
            }
        } finally {
            workers.shutdownNow()
        }
    }
}
