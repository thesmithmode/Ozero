package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress

class WindowsWarpTelegramSocketConnectorTest {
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
