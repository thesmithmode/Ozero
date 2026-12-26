package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Native
import java.net.Inet4Address
import java.net.NetworkInterface
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class WindowsDirectSocketNativeTest {
    @Test
    fun `real Winsock binds exclusive socket to selected IPv4 interface without connecting`() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        val candidate = NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback && it.index in 1..0x00ff_ffff }
            .flatMap { adapter ->
                adapter.inetAddresses.asSequence().filterIsInstance<Inet4Address>()
                    .filter { !it.isAnyLocalAddress && !it.isLoopbackAddress && !it.isLinkLocalAddress }
                    .map { adapter to it }
            }.firstOrNull() ?: error("Windows test runner has no usable IPv4 interface")
        val api = Native.load("Ws2_32", WindowsDirectWinsock::class.java)
        for (transport in WindowsDirectTransport.entries) {
            val socket = WindowsDirectSocket.openBound(
                api, candidate.first.index, candidate.second.hostAddress, "8.8.8.8", 443, transport,
            ) {}
            try {
                assertEquals(candidate.first.index, socket.flow.interfaceIndex)
                assertEquals(candidate.second.hostAddress, socket.flow.localAddress)
                assertEquals(transport.protocol, socket.flow.protocol)
                assertTrue(socket.flow.localPort in 1..65_535)
            } finally {
                socket.close()
            }
        }
    }
}
