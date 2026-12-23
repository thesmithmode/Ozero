package ru.ozero.desktop.engines.gfvpn

import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.Dns
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class GfVpnBootstrapDnsBoundaryTest {
    @Test
    fun `local names and malformed numeric candidates never reach secure DNS`() {
        val calls = mutableListOf<String>()
        val dns = gfVpnBootstrapDns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                calls += hostname
                throw UnknownHostException(hostname)
            }
        })

        for (name in listOf("localhost", "LOCALHOST", "LocalHost")) {
            assertEquals("127.0.0.1", dns.lookup(name).single().hostAddress)
        }
        for (name in listOf("", "127.1", "127.00.0.1", "256.0.0.1", "1..2.3")) {
            val failure = assertThrows(UnknownHostException::class.java) { dns.lookup(name) }
            assertEquals("Некорректный IP источника", failure.message)
        }
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun `secure DNS failure is returned without fallback`() {
        val failure = UnknownHostException("secure resolver unavailable")
        val calls = mutableListOf<String>()
        val dns = gfVpnBootstrapDns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                calls += hostname
                throw failure
            }
        })

        assertSame(failure, assertThrows(UnknownHostException::class.java) { dns.lookup("source.example") })
        assertEquals(listOf("source.example"), calls)
    }
}
