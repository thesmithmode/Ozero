package ru.ozero.enginegfvpn

import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.net.InetAddress

class GfVpnExitSocketFactoryBoundaryMatrixTest {
    @Test
    fun `only unconnected socket creation is permitted`() {
        val factory = GfVpnExitSocketFactory(1080, "user", "password")
        val local = InetAddress.getLoopbackAddress()

        assertThrows(IOException::class.java) { factory.createSocket("ifconfig.co", 443) }
        assertThrows(IOException::class.java) { factory.createSocket("ifconfig.co", 443, local, 0) }
        assertThrows(IOException::class.java) { factory.createSocket(local, 443) }
        assertThrows(IOException::class.java) { factory.createSocket(local, 443, local, 0) }
    }

    @Test
    fun `rejects allowed provider host on any port except tls`() {
        val factory = GfVpnExitSocketFactory(1080, "user", "password")
        val address = InetAddress.getByAddress("ipapi.co", byteArrayOf(127, 0, 0, 1))
        factory.createSocket().use { socket ->
            assertThrows(IOException::class.java) {
                socket.connect(java.net.InetSocketAddress(address, 80), 100)
            }
        }
    }
}
