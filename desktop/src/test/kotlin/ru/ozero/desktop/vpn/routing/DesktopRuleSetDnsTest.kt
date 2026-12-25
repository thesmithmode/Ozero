package ru.ozero.desktop.vpn.routing

import java.net.InetAddress
import java.net.UnknownHostException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import okhttp3.Dns

class DesktopRuleSetDnsTest {
    @Test
    fun `rule-set DNS filters private answers before connection`() {
        val dns = publicRuleSetDns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                assertEquals("rules.example", hostname)
                return listOf(
                    InetAddress.getByName("127.0.0.1"),
                    InetAddress.getByName("10.2.3.4"),
                    InetAddress.getByName("100.64.0.1"),
                    InetAddress.getByName("8.8.8.8"),
                )
            }
        })

        assertEquals(listOf("8.8.8.8"), dns.lookup("rules.example").map(InetAddress::getHostAddress))
    }

    @Test
    fun `rule-set DNS fails when all answers are private or special-use`() {
        val dns = publicRuleSetDns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("100.64.0.1"))
        })

        assertThrows(UnknownHostException::class.java) { dns.lookup("rules.example") }
    }
}
