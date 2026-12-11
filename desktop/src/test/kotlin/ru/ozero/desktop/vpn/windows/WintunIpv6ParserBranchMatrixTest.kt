package ru.ozero.desktop.vpn.windows

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.TunnelOptions

class WintunIpv6ParserBranchMatrixTest {
    @Test
    fun `accepts compressed expanded and IPv4 embedded IPv6 boundaries`() {
        listOf(
            "::/0",
            "2001:db8::1/128",
            "1:2:3:4:5:6:7:8/128",
            "0.1.2.3/24",
            "::ffff:192.0.2.1/128",
            "0:0:0:0:0:ffff:192.0.2.1/128",
            "2001:db8::192.0.2.1/128",
            "1:2:3:4:5:6:192.0.2.1/128",
        ).forEach { address ->
            val failure = assertThrows(WintunException::class.java) {
                provider().open(TunnelOptions(addresses = listOf(address)))
            }
            assertTrue(failure.message.orEmpty().contains("WindowsTunnelConfigurator"), address)
        }
    }

    @Test
    fun `rejects malformed IPv6 compression groups and embedded IPv4 tails`() {
        listOf(
            "1::2::3/64",
            "1:2:3:4:5:6:7/128",
            "1:2:3:4:5:6:7:8::/64",
            "1:2::3:4:5:6:7:8/64",
            "2001:db8::gg/64",
            "2001:db8::12345/64",
            "2001:db8::256.0.2.1/96",
            "2001:db8::1.2.3.999/96",
            "1:2:3:4:5:6:7:192.0.2.1/128",
            "1.2..4/24",
            "1.a.2.3/24",
            "99999999999.1.2.3/24",
        ).forEach { address ->
            assertThrows(IllegalArgumentException::class.java) {
                provider().open(TunnelOptions(addresses = listOf(address)))
            }
        }
    }

    private fun provider() = WintunTunnelProvider(Path.of("missing-wintun.dll"))
}
