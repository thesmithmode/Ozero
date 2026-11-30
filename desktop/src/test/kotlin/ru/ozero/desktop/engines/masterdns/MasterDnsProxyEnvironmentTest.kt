package ru.ozero.desktop.engines.masterdns

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MasterDnsProxyEnvironmentTest {
    @Test
    fun `clears proxy variables regardless of case and preserves other environment`() {
        val environment = mutableMapOf(
            "HTTP_PROXY" to "http://proxy.example",
            "https_proxy" to "http://proxy.example",
            "All_Proxy" to "socks5://proxy.example",
            "no_proxy" to "localhost",
            "FTP_PROXY" to "ftp://proxy.example",
            "socks_proxy" to "socks5://proxy.example",
            "PATH" to "/usr/bin",
            "OZERO_ROUTE_MODE" to "direct",
        )

        clearProxyEnvironment(environment)

        assertEquals(
            mapOf(
                "PATH" to "/usr/bin",
                "OZERO_ROUTE_MODE" to "direct",
            ),
            environment,
        )
    }
}
