package ru.ozero.enginescore.settings

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OperaServerAddressEdgeCaseTest {

    @Test
    fun `accepts hostname and ipv4 octets at valid port boundaries`() {
        val firstPort = OperaServerAddress.parse("A.example-1,0.0.0.0:1")
        val lastPort = OperaServerAddress.parse("proxy.example,255.255.255.255:65535")

        assertEquals(OperaServerAddress("A.example-1", "0.0.0.0", 1), firstPort)
        assertEquals(OperaServerAddress("proxy.example", "255.255.255.255", 65535), lastPort)
        assertEquals(
            OperaServerAddress("proxy", "001.002.003.004", 80),
            OperaServerAddress.parse("proxy,001.002.003.004:80"),
        )
        assertTrue(OperaServerAddress.isValid("proxy.example,192.168.1.2:443"))
    }

    @Test
    fun `rejects invalid separators hosts addresses and ports`() {
        val invalid = listOf(
            "",
            "host,1.2.3:80",
            "host,1.2.3.4:0",
            "host,1.2.3.4:65536",
            "host,1.2.3.256:80",
            "host,1..3.4:80",
            "host,1.2.3.4:+80",
            "host,1.2.3.4:080",
            "host,1.2.3.4:123456",
            "host,1.2.3.4:80\n",
            "host:alias,1.2.3.4:80",
            "host,1.2.3.4:80,extra",
        )

        invalid.forEach { value ->
            assertNull(OperaServerAddress.parse(value), value)
            assertFalse(OperaServerAddress.isValid(value), value)
        }
    }
}
