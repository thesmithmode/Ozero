package ru.ozero.desktop.engines.warp

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.DesktopLanRoutePolicy
import ru.ozero.desktop.vpn.routing.RoutePlan

class DesktopWarpLinuxSocksRouteTest {
    @Test
    fun `Linux SOCKS requires a full IPv4 route and never owns egress or LAN policy`() {
        val plan = RoutePlan(
            interfaceName = "ozerowarp",
            addresses = listOf("10.0.0.2/32"),
            mtu = 1280,
            fwmark = 438,
            tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
            bypassRoutes = listOf("192.0.2.1/32"),
        )
        assertTrue(shouldEnableLinuxWarpSocks(plan))
        assertFalse(shouldEnableLinuxWarpSocks(plan.copy(tunnelRoutes = listOf("0.0.0.0/1"))))
        assertFalse(shouldEnableLinuxWarpSocks(plan.copy(addresses = listOf("fd00::2/128"))))
        assertFalse(
            shouldEnableLinuxWarpSocks(
                plan.copy(bypassLan = true, tunnelRoutes = DesktopLanRoutePolicy.tunnelRoutes(false)),
            ),
        )
        assertFalse(shouldEnableLinuxWarpSocks(plan.copy(egressOnly = true, tunnelRoutes = emptyList())))
    }

    @Test
    fun `IPv4 only SOCKS never opens an IPv6 destination`() {
        val attempted = CopyOnWriteArrayList<InetAddress>()
        val ipv4 = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
        val ipv6 = InetAddress.getByAddress(
            ByteArray(16).apply {
                this[0] = 0x20
                this[1] = 1
            },
        )
        WarpRoutedSocksServer(
            routeActive = { true },
            destinationAllowed = { true },
            ipv4Only = true,
            warpTargetSocketConnector = WarpTargetSocketConnector { target, _ ->
                attempted.add(target.address)
                throw IOException("Synthetic connection failure")
            },
        ).use { server ->
            val endpoint = server.start()
            listOf(ipv6, ipv4).forEach { address ->
                exchangeRequest(endpoint, address)
            }
            assertEquals(listOf(ipv4), attempted.toList())
        }
    }

    private fun exchangeRequest(endpoint: WarpRoutedSocksEndpoint, address: InetAddress) {
        Socket(endpoint.host, endpoint.port).use { client ->
            client.soTimeout = 3_000
            val input = DataInputStream(client.getInputStream())
            val output = client.getOutputStream()
            output.write(byteArrayOf(5, 1, 2))
            assertEquals(5, input.readUnsignedByte())
            assertEquals(2, input.readUnsignedByte())
            val user = endpoint.username.toByteArray(Charsets.US_ASCII)
            val password = endpoint.password.toByteArray(Charsets.US_ASCII)
            val auth = byteArrayOf(1, user.size.toByte()) + user +
                byteArrayOf(password.size.toByte()) + password
            output.write(auth)
            assertEquals(1, input.readUnsignedByte())
            assertEquals(0, input.readUnsignedByte())
            val type: Byte = if (address.address.size == 4) 1 else 4
            output.write(byteArrayOf(5, 1, 0, type) + address.address + byteArrayOf(1, -69))
            input.readNBytes(10)
        }
    }
}
