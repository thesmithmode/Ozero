package ru.ozero.desktop.vpn.windows

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.TunnelOptions

class WintunProviderNetworkInputMatrixTest {
    @Test
    fun `valid IPv4 and IPv6 address prefixes pass validation before configuration requirement`() {
        listOf("0.0.0.0/0", "255.255.255.255/32", "2001:db8::1/128", "::/0").forEach { cidr ->
            val failure = assertThrows(WintunException::class.java) {
                provider().open(TunnelOptions(addresses = listOf(cidr)))
            }
            assertTrue(failure.message.orEmpty().contains("WindowsTunnelConfigurator"))
        }
    }

    @Test
    fun `address CIDR parser rejects malformed IPv4 and IPv6 literals`() {
        listOf(
            "192.168.01.1/24",
            "256.0.0.1/24",
            "+1.2.3.4/24",
            "1.2.3/24",
            "1.2.3.4/",
            "1.2.3.4/24/extra",
            "1.2.3.4/-1",
            "1.2.3.4/33",
            "2001:db8::1/129",
            "fe80::1%12/64",
            "[2001:db8::1]/64",
            "2001:db8:::1/64",
            ":2001:db8::1/64",
            "2001:db8::1:/64",
        ).forEach { cidr ->
            assertThrows(IllegalArgumentException::class.java) {
                provider().open(TunnelOptions(addresses = listOf(cidr)))
            }
        }
    }

    @Test
    fun `route CIDR parser applies the same strict numeric and prefix boundaries`() {
        listOf(
            "192.0.2.1",
            "192.0.2.1/33",
            "192.0.2.1/abc",
            "2001:db8::/129",
            "2001:db8::/0/1",
            "not-an-address/24",
        ).forEach { route ->
            assertThrows(IllegalArgumentException::class.java) {
                provider().open(TunnelOptions(routes = listOf(route)))
            }
        }
    }

    @Test
    fun `DNS validation rejects hostnames scoped IPv6 and invalid address octets`() {
        listOf(
            "resolver.example",
            "256.1.1.1",
            "1.1.1",
            "1.1.1.1/32",
            "fe80::1%Ethernet",
            "[2001:db8::53]",
            "2001:db8:::53",
        ).forEach { dns ->
            assertThrows(IllegalArgumentException::class.java) {
                provider().open(TunnelOptions(dnsServers = listOf(dns)))
            }
        }
    }

    @Test
    fun `multiple valid address route and DNS entries validate independently`() {
        val options = TunnelOptions(
            addresses = listOf("10.0.0.2/24", "2001:db8::2/64"),
            routes = listOf("0.0.0.0/0", "::/0"),
            dnsServers = listOf("1.1.1.1", "2606:4700:4700::1111"),
        )

        val failure = assertThrows(WintunException::class.java) { provider().open(options) }

        assertTrue(failure.message.orEmpty().contains("WindowsTunnelConfigurator"))
    }

    private fun provider() = WintunTunnelProvider(Path.of("missing-wintun.dll"))
}
