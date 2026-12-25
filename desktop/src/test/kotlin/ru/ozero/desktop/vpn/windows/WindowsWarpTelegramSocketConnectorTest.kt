package ru.ozero.desktop.vpn.windows

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.tgwss.TelegramDestination
import ru.ozero.desktop.vpn.routing.UpstreamRoute

class WindowsWarpTelegramSocketConnectorTest {
    @Test
    fun `unresolved and IPv6 destinations fail before adapter selection`() {
        val connector = WindowsWarpTelegramSocketConnector("missing-warp-interface")
        val unresolved = InetSocketAddress.createUnresolved("example.invalid", 443)
        val missing = assertThrows(IOException::class.java) { connector.connect(unresolved, 1000) }
        assertEquals("WARP Telegram target must be resolved", missing.message)
        val ipv6 = InetSocketAddress(InetAddress.getByName("2001:db8::1"), 443)
        val wrongFamily = assertThrows(IOException::class.java) { connector.connect(ipv6, 1000) }
        assertTrue(wrongFamily.message.orEmpty().contains("allowlisted"))
    }

    @Test
    fun `an allowed target cannot use a missing or loopback adapter`() {
        val target = InetSocketAddress(InetAddress.getByName("149.154.175.50"), 443)
        val missing = WindowsWarpTelegramSocketConnector("missing-warp-interface")
        val unavailable = assertThrows(IOException::class.java) { missing.connect(target, 1000) }
        assertEquals("The planned WARP adapter is unavailable", unavailable.message)

        val loopback = checkNotNull(NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress()))
        val connector = WindowsWarpTelegramSocketConnector(loopback.name)
        val invalid = assertThrows(IOException::class.java) { connector.connect(target, 1000) }
        assertEquals("The planned WARP adapter has no usable IPv4 address", invalid.message)
    }

    @Test
    fun `production connector rejects destinations outside scoped IPv4 TCP 443 allowlist`() {
        val connector = WindowsWarpTelegramSocketConnector("missing-warp-interface")
        val telegramIpv4 = TelegramDestination.underlayAddresses()
            .first { !it.contains(':') }
        val rejectedTargets = listOf(
            InetSocketAddress(InetAddress.getByName("203.0.113.1"), 443),
            InetSocketAddress(InetAddress.getByName(telegramIpv4), 80),
            InetSocketAddress(InetAddress.getByName("1.0.0.1"), 443),
            InetSocketAddress(InetAddress.getByName("1.1.1.1"), 80),
        )

        rejectedTargets.forEach { target ->
            val failure = assertThrows(IOException::class.java) { connector.connect(target, 1_000) }
            assertTrue(failure.message.orEmpty().contains("allowlisted"))
        }
    }

    @Test
    fun `WARP flow socket disables address reuse before binding`() {
        val actions = mutableListOf<String>()
        val socket = object : Socket() {
            override fun setReuseAddress(on: Boolean) {
                actions += "reuse:$on"
            }
            override fun bind(bindpoint: SocketAddress) {
                actions += "bind"
            }
        }

        WindowsWarpTelegramSocketConnector("ozero-warp")
            .bindExclusiveSocket(socket, InetSocketAddress("192.0.2.2", 0))

        assertEquals(listOf("reuse:false", "bind"), actions)
    }

    @Test
    fun `WARP scoped connection requires the exact endpoint route through the selected adapter`() {
        val selected = UpstreamRoute(
            tunnelIfIndex = 12,
            interfaceIndex = 12,
            nextHop = "0.0.0.0",
            selectedPrefix = "149.154.175.50/32",
            hardwareInterface = false,
        )

        requireWindowsWarpTelegramRouteSelection("ozero-warp", "149.154.175.50", selected)
        requireWindowsWarpTelegramRouteSelection(
            "ozero-warp",
            "1.1.1.1",
            selected.copy(selectedPrefix = "1.1.1.1/32"),
        )

        listOf(
            selected.copy(interfaceIndex = 13),
            selected.copy(tunnelIfIndex = 13),
            selected.copy(selectedPrefix = "0.0.0.0/0"),
        ).forEach { route ->
            assertThrows(IllegalArgumentException::class.java) {
                requireWindowsWarpTelegramRouteSelection("ozero-warp", "149.154.175.50", route)
            }
        }

        assertThrows(IllegalArgumentException::class.java) {
            requireWindowsWarpTelegramRouteSelection("Ethernet", "149.154.175.50", selected)
        }
        assertThrows(IllegalArgumentException::class.java) {
            requireWindowsWarpTelegramRouteSelection("ozero-warp", "1.1.1.1", selected)
        }
        assertThrows(IllegalArgumentException::class.java) {
            requireWindowsWarpTelegramRouteSelection(
                "ozero-warp",
                "1.0.0.1",
                selected.copy(selectedPrefix = "1.0.0.1/32"),
            )
        }
    }
}
