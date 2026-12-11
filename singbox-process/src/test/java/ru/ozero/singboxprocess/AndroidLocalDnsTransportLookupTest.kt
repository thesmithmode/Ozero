package ru.ozero.singboxprocess

import android.net.Network
import io.nekohasekai.libbox.ExchangeContext
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AndroidLocalDnsTransportLookupTest {
    @Test
    fun `legacy lookup returns only IPv4 addresses for ip4 network`() {
        val context = ExchangeContext()
        val network = mockk<Network>()
        val transport = transport(network)
        every { network.getAllByName("node.example") } returns arrayOf(
            ipv4(192, 0, 2, 10),
            ipv6(1),
            ipv4(198, 51, 100, 8),
        )

        transport.lookup(context, "ip4", "node.example")

        assertEquals(listOf("192.0.2.10\n198.51.100.8"), context.answers)
        assertEquals(emptyList(), context.errors)
    }

    @Test
    fun `legacy lookup returns only IPv6 addresses for ipv6 network`() {
        val context = ExchangeContext()
        val network = mockk<Network>()
        val transport = transport(network)
        every { network.getAllByName("node.example") } returns arrayOf(
            ipv4(192, 0, 2, 10),
            ipv6(2),
        )

        transport.lookup(context, "IPv6", "node.example")

        assertEquals(listOf("2001:db8:0:0:0:0:0:2"), context.answers)
        assertEquals(emptyList(), context.errors)
    }

    @Test
    fun `legacy lookup returns empty success when no requested address family exists`() {
        val context = ExchangeContext()
        val network = mockk<Network>()
        val transport = transport(network)
        every { network.getAllByName("node.example") } returns arrayOf(ipv6(2))

        transport.lookup(context, "ipv4", "node.example")

        assertEquals(listOf(""), context.answers)
        assertEquals(emptyList(), context.errors)
    }

    @Test
    fun `legacy lookup keeps both address families for an unspecified network`() {
        val context = ExchangeContext()
        val network = mockk<Network>()
        val transport = transport(network)
        every { network.getAllByName("node.example") } returns arrayOf(
            ipv4(192, 0, 2, 10),
            ipv6(2),
        )

        transport.lookup(context, "ip", "node.example")

        assertEquals(listOf("192.0.2.10\n2001:db8:0:0:0:0:0:2"), context.answers)
        assertEquals(emptyList(), context.errors)
    }

    @Test
    fun `legacy lookup maps unknown host to NXDOMAIN`() {
        val context = ExchangeContext()
        val network = mockk<Network>()
        val transport = transport(network)
        every { network.getAllByName("missing.example") } throws UnknownHostException("missing.example")

        transport.lookup(context, "ip", "missing.example")

        assertEquals(listOf(3), context.errors)
        assertEquals(emptyList(), context.answers)
    }

    @Test
    fun `lookup fails clearly when physical network is unavailable`() {
        val monitor = mockk<DefaultInterfaceMonitor>()
        every { monitor.currentPhysicalNetwork() } returns null

        val failure = assertFailsWith<IllegalArgumentException> {
            AndroidLocalDnsTransport(monitor).lookup(ExchangeContext(), "ip", "node.example")
        }

        assertEquals("Physical network unavailable", failure.message)
    }

    @Test
    fun `raw DNS rejects pre Android 10 before consulting the physical network`() {
        val transport = AndroidLocalDnsTransport(mockk())

        assertEquals(false, transport.raw())
        val failure = assertFailsWith<IllegalStateException> {
            transport.exchange(ExchangeContext(), byteArrayOf(1))
        }

        assertEquals("Raw DNS requires Android 10", failure.message)
    }

    private fun transport(network: Network): AndroidLocalDnsTransport {
        val monitor = mockk<DefaultInterfaceMonitor>()
        every { monitor.currentPhysicalNetwork() } returns network
        return AndroidLocalDnsTransport(monitor)
    }

    private fun ipv4(a: Int, b: Int, c: Int, d: Int): Inet4Address =
        InetAddress.getByAddress(byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())) as Inet4Address

    private fun ipv6(last: Int): Inet6Address = InetAddress.getByName("2001:db8::$last") as Inet6Address
}
