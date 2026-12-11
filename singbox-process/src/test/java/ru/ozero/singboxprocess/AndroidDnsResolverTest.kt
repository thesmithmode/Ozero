package ru.ozero.singboxprocess

import android.net.DnsResolver
import android.net.Network
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.verify
import io.nekohasekai.libbox.ExchangeContext
import java.net.InetAddress
import java.util.concurrent.CancellationException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AndroidDnsResolverTest {
    private val monitor = mockk<DefaultInterfaceMonitor>()
    private val network = mockk<Network>()
    private val transport = AndroidLocalDnsTransport(monitor)
    private val resolver = mockk<DnsResolver>()
    private val host = "example.invalid"

    private fun modernDns(block: () -> Unit) {
        every { monitor.currentPhysicalNetwork() } returns network
        mockkStatic(DnsResolver::class) {
            every { DnsResolver.getInstance() } returns resolver
            block()
        }
    }

    @Test
    fun `raw DNS requires a physical network`() {
        assertTrue(transport.raw())
        every { monitor.currentPhysicalNetwork() } returns null
        assertFailsWith<IllegalArgumentException> { transport.exchange(ExchangeContext(), byteArrayOf()) }
        verify(exactly = 1) { monitor.currentPhysicalNetwork() }
    }

    @Test
    fun `raw resolver forwards bytes on success and only response code on failure`() = modernDns {
        val request = byteArrayOf(1, 2)
        val reply = byteArrayOf(3, 4)
        var code = 0
        every {
            resolver.rawQuery(network, request, DnsResolver.FLAG_NO_RETRY, any(), any(), any())
        } answers {
            lastArg<DnsResolver.Callback<ByteArray>>().onAnswer(reply, code)
        }
        val context = ExchangeContext()
        transport.exchange(context, request)
        context.cancellation!!.invoke()
        code = 3
        transport.exchange(context, request)
        assertContentEquals(reply, context.rawAnswers.single())
        assertEquals(listOf(3), context.errors)
    }

    @Test
    fun `lookup selects record type and filters mixed callback answers`() = modernDns {
        val ipv4 = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 7))
        val ipv6 = InetAddress.getByAddress(ByteArray(16).apply { this[15] = 1 })
        val types = mutableListOf<Int>()
        every {
            resolver.query(network, host, capture(types), DnsResolver.FLAG_NO_RETRY, any(), any(), any())
        } answers {
            lastArg<DnsResolver.Callback<Collection<InetAddress>>>().onAnswer(listOf(ipv4, ipv6), 0)
        }
        every { resolver.query(network, host, DnsResolver.FLAG_NO_RETRY, any(), any(), any()) } answers {
            lastArg<DnsResolver.Callback<Collection<InetAddress>>>().onAnswer(emptyList(), 2)
        }
        val context = ExchangeContext()
        transport.lookup(context, "ip4", host)
        transport.lookup(context, "ipv6", host)
        transport.lookup(context, "ip", host)
        assertEquals(listOf(DnsResolver.TYPE_A, DnsResolver.TYPE_AAAA), types)
        assertEquals(listOf(ipv4.hostAddress, ipv6.hostAddress), context.answers)
        assertEquals(listOf(2), context.errors)
    }

    @Test
    fun `late raw callback after cancellation is ignored`() = modernDns {
        val context = ExchangeContext()
        every {
            resolver.rawQuery(network, any<ByteArray>(), DnsResolver.FLAG_NO_RETRY, any(), any(), any())
        } answers {
            context.cancellation!!.invoke()
            lastArg<DnsResolver.Callback<ByteArray>>().onAnswer(byteArrayOf(42), 0)
        }
        assertFailsWith<CancellationException> { transport.exchange(context, byteArrayOf(1)) }
        assertTrue(context.rawAnswers.isEmpty())
        assertTrue(context.errors.isEmpty())
    }
}
