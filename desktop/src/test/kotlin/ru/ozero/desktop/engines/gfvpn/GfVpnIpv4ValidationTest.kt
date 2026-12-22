package ru.ozero.desktop.engines.gfvpn

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class GfVpnIpv4ValidationTest {
    private fun engine(hosts: Map<String, List<String>>?) = GfVpnV2Engine(
        binaries = { null },
        workingRoot = Path.of("unused"),
        ipv4Hosts = hosts,
    )

    @Test
    fun `only numeric IPv4 endpoints are accepted`() {
        engine(null)
        engine(emptyMap())
        engine(mapOf("server" to listOf("192.0.2.1", "198.51.100.2")))
        for (invalid in listOf("::1", "example.org", "999.1.1.1", "", "127.1")) {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                engine(mapOf("server" to listOf("192.0.2.1", invalid)))
            }
            assertEquals("Invalid gfVPN endpoint address", failure.message)
        }
    }
}
