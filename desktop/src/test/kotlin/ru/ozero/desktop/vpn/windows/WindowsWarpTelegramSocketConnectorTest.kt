package ru.ozero.desktop.vpn.windows

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.tgwss.TelegramDestination

class WindowsWarpTelegramSocketConnectorTest {
    @Test
    fun `production connector rejects destinations outside the Telegram IPv4 TLS allowlist`() {
        val connector = WindowsWarpTelegramSocketConnector("missing-warp-interface")
        val telegramIpv4 = TelegramDestination.underlayAddresses()
            .first { !it.contains(':') }
        val rejectedTargets = listOf(
            InetSocketAddress(InetAddress.getByName("203.0.113.1"), 443),
            InetSocketAddress(InetAddress.getByName(telegramIpv4), 80),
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
}
