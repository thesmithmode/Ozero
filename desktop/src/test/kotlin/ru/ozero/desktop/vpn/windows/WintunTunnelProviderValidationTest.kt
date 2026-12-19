package ru.ozero.desktop.vpn.windows

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.TunnelOptions

class WintunTunnelProviderValidationTest {
    @Test
    fun `native name validation runs before loading either default or configured tunnel`() {
        val invalid = TunnelOptions(name = "ozero" + "x".repeat(124))
        val configured = invalid.copy(dnsServers = listOf("192.0.2.1"))
        for ((options, configurator) in listOf(invalid to null, configured to NoOpConfigurator)) {
            val provider = WintunTunnelProvider(Path.of("missing-wintun.dll"), configurator)
            val failure = assertThrows(IllegalArgumentException::class.java) { provider.open(options) }
            assertEquals("Adapter name must contain 1 to 128 non-NUL characters", failure.message)
        }
    }

    @Test
    fun `nondefault network settings require an injected configurator before device loading`() {
        val options = listOf(
            TunnelOptions(mtu = 1420),
            TunnelOptions(addresses = listOf("10.0.0.2/24")),
            TunnelOptions(routes = listOf("0.0.0.0/0")),
            TunnelOptions(dnsServers = listOf("9.9.9.9")),
        )
        val provider = WintunTunnelProvider(Path.of("missing-wintun.dll"))

        options.forEach { option ->
            val failure = assertThrows(WintunException::class.java) { provider.open(option) }
            assertEquals(
                "Wintun packet I/O is available, but MTU/IP/routes/DNS require a WindowsTunnelConfigurator",
                failure.message,
            )
        }
    }

    @Test
    fun `invalid network settings are rejected before attempting native Wintun loading`() {
        val invalidOptions = listOf(
            TunnelOptions(addresses = listOf("10.00.0.2/24")),
            TunnelOptions(addresses = listOf("10.0.0.2/33")),
            TunnelOptions(routes = listOf("host.example/32")),
            TunnelOptions(routes = listOf("2001:db8::1/129")),
            TunnelOptions(dnsServers = listOf("resolver.example")),
            TunnelOptions(dnsServers = listOf("fe80::1%12")),
        )
        val provider = WintunTunnelProvider(Path.of("missing-wintun.dll"), NoOpConfigurator)

        invalidOptions.forEach { option ->
            assertThrows(IllegalArgumentException::class.java) { provider.open(option) }
        }
    }

    private object NoOpConfigurator : WindowsTunnelConfigurator {
        override fun configure(options: TunnelOptions) = Unit

        override fun cleanup(options: TunnelOptions) = Unit
    }
}
