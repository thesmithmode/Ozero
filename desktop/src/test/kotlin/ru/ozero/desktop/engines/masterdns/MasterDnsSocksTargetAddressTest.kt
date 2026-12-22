package ru.ozero.desktop.engines.masterdns

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class MasterDnsSocksTargetAddressTest {
    @Test
    fun `SOCKS encodes literal addresses without resolving them as domains`() {
        assertArrayEquals(byteArrayOf(1, 192.toByte(), 0, 2, 1), socksTargetAddress("192.0.2.1"))
        val ipv6 = ByteArray(16).apply {
            this[0] = 0x20
            this[1] = 0x01
            this[2] = 0x0d
            this[3] = 0xb8.toByte()
            this[15] = 1
        }
        for (host in listOf("2001:db8::1", "[2001:db8::1]")) {
            assertArrayEquals(byteArrayOf(4) + ipv6, socksTargetAddress(host))
        }
        val domain = "probe.example".toByteArray(Charsets.US_ASCII)
        assertArrayEquals(byteArrayOf(3, domain.size.toByte()) + domain, socksTargetAddress("probe.example"))
    }

    @Test
    fun `invalid targets cannot trigger a proxy request`() {
        val invalid = listOf(
            "", "999.1.1.1", "1.2.3", "1..2.3", "[::1", "::1]", "fe80::1%eth0",
            "a".repeat(256), "é.example",
        )
        invalid.forEach { host ->
            assertThrows(
                IllegalArgumentException::class.java,
                { socksTargetAddress(host) },
                host,
            )
        }
    }
}
