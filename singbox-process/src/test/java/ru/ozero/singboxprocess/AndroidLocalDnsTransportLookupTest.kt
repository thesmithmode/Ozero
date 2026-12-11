package ru.ozero.singboxprocess

import android.net.Network
import io.nekohasekai.libbox.ExchangeContext
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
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
        val context = mockk<ExchangeContext>(relaxed = true)
        val network = mockk<Network>()
        val transport = transport(network)
        every { network.getAllByName("node.example") } returns arrayOf(
            ipv4(192, 0, 2, 10),
            ipv6(byteArrayOf(0x20, 1, 0x0d, 0x0b, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)),
            ipv4(198, 51, 100, 8),
        )

        transport.lookup(context, "ip4", "node.example")

        verify { context.success("192.0.2.10\n198.51.100.8") }
    }

    @Test
    fun `legacy lookup returns only IPv6 addresses for ipv6 network`() {
        val context = mockk<ExchangeContext>(relaxed = true)
        val network = mockk<Network>()
        val transport = transport(network)
        every { network.getAllByName("node.example") } returns arrayOf(
            ipv4(192, 0, 2, 10),
            ipv6(byteArrayOf(0x20, 1, 0x0d, 0x0b, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2)),
        )

        transport.lookup(context, "IPv6", "node.example")

        verify { context.success("2001:db8:0:0:0:0:0:2") }
    }

    @Test
    fun `legacy lookup returns empty success when no requested address family exists`() {
        val context = mockk<ExchangeContext>(relaxed = true)
        val network = mockk<Network>()
        val transport = transport(network)
        every { network.getAllByName("node.example") } returns arrayOf(ipv6(byteArrayOf(0x20, 1, 0x0d, 0x0b, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2)))

        transport.lookup(context, "ipv4", "node.example")

        verify { context.success("") }
    }

    @Test
    fun `legacy lookup keeps both address families for an unspecified network`() {
        val context = mockk<ExchangeContext>(relaxed = true)
        val network = mockk<Network>()
        val transport = transport(network)
        every { network.getAllByName("node.example") } returns arrayOf(
            ipv4(192, 0, 2, 10),
            ipv6(byteArrayOf(0x20, 1, 0x0d, 0x0b, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2)),
        )

        transport.lookup(context, "ip", "node.example")

        verify { context.success("192.0.2.10\n2001:db8:0:0:0:0:0:2") }
    }

    @Test
    fun `legacy lookup maps unknown host to NXDOMAIN`() {
        val context = mockk<ExchangeContext>(relaxed = true)
        val network = mockk<Network>()
        val transport = transport(network)
        every { network.getAllByName("missing.example") } throws UnknownHostException("missing.example")

        transport.lookup(context, "ip", "missing.example")

        verify { context.errorCode(3) }
    }

    @Test
    fun `lookup fails clearly when physical network is unavailable`() {
        val monitor = mockk<DefaultInterfaceMonitor>()
        every { monitor.currentPhysicalNetwork() } returns null

        val failure = assertFailsWith<IllegalArgumentException> {
            AndroidLocalDnsTransport(monitor).lookup(mockk(relaxed = true), "ip", "node.example")
        }

        assertEquals("Physical network unavailable", failure.message)
    }

    private fun transport(network: Network): AndroidLocalDnsTransport {
        val monitor = mockk<DefaultInterfaceMonitor>()
        every { monitor.currentPhysicalNetwork() } returns network
        return AndroidLocalDnsTransport(monitor)
    }

    private fun ipv4(a: Int, b: Int, c: Int, d: Int): Inet4Address =
        InetAddress.getByAddress(byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())) as Inet4Address

    private fun ipv6(bytes: ByteArray): Inet6Address = Inet6Address.getByAddress(null, bytes, -1)
}
