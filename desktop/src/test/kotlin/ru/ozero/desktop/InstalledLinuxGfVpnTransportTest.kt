package ru.ozero.desktop

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.core.SocksCredentials

class InstalledLinuxGfVpnTransportTest {
    @Test
    fun `marker body rejects truncated and oversized responses`() {
        val marker = "01234567-89ab-cdef-0123-456789abcdef"
        assertEquals(marker, InstalledLinuxGfVpnSmoke.readMarkerBody(Buffer().writeUtf8(marker)))
        for (body in listOf(marker.dropLast(1), "$marker!")) {
            assertThrows(ProtocolException::class.java) {
                InstalledLinuxGfVpnSmoke.readMarkerBody(Buffer().writeUtf8(body))
            }
        }
    }

    @Test
    fun `marker resolver rejects names and other addresses without DNS`() {
        assertEquals("127.0.0.1", InstalledLinuxGfVpnSmoke.markerAddress("127.0.0.1").single().hostAddress)
        for (host in listOf("localhost", "example.com", "127.0.0.2", "::1", "")) {
            assertThrows(UnknownHostException::class.java) { InstalledLinuxGfVpnSmoke.markerAddress(host) }
        }
    }

    @Test
    fun `marker request rejects missing credentials and nonloopback proxy before connecting`() {
        val noAuth = ProxyEngineSession("127.0.0.1", 1) {}
        val remote = ProxyEngineSession("localhost", 1, socksCredentials = SocksCredentials("user", "password")) {}
        for (session in listOf(noAuth, remote)) {
            assertThrows(IllegalStateException::class.java) { InstalledLinuxGfVpnSmoke.requestMarker(session, 1) }
        }
    }

    @Test
    fun `peer permits only marker and readiness destinations`() {
        val outbound = InstalledLinuxGfVpnSmoke.peerOutbound(12345)
        assertEquals("freedom", outbound.getString("protocol"))
        val rules = outbound.getJSONObject("settings").getJSONArray("finalRules")
        assertEquals(3, rules.length())
        val allow = rules.getJSONObject(0)
        assertEquals("allow", allow.getString("action"))
        assertEquals("tcp", allow.getString("network"))
        assertEquals("127.0.0.1/32", allow.getJSONArray("ip").getString(0))
        assertEquals(1, allow.getJSONArray("ip").length())
        assertEquals(12345, allow.getInt("port"))
        val readiness = rules.getJSONObject(1)
        assertEquals("allow", readiness.getString("action"))
        assertEquals("tcp", readiness.getString("network"))
        assertEquals(443, readiness.getInt("port"))
        val addresses = readiness.getJSONArray("ip")
        assertEquals(2, addresses.length())
        assertEquals("1.1.1.1/32", addresses.getString(0))
        assertEquals("8.8.8.8/32", addresses.getString(1))
        val deny = rules.getJSONObject(2)
        assertEquals("block", deny.getString("action"))
        assertFalse(deny.has("ip") || deny.has("port") || deny.has("network"))
    }

    @Test
    fun `peer rejects invalid destination ports`() {
        for (port in listOf(0, -1, 65536)) {
            assertThrows(IllegalArgumentException::class.java) {
                InstalledLinuxGfVpnSmoke.peerOutbound(port)
            }
        }
    }

    @Test
    fun `marker request uses authenticated SOCKS and reaches the controlled endpoint`() {
        InstalledLinuxGfVpnSmoke.MarkerEndpoint().use { endpoint ->
            SocksFixture(allow = true).use { proxy ->
                val session = proxy.session()
                assertEquals(endpoint.marker, InstalledLinuxGfVpnSmoke.requestMarker(session, endpoint.port))
                proxy.await()
                assertEquals(1, endpoint.hits.get())
            }
        }
    }

    @Test
    fun `rejected SOCKS connection cannot fall back to the local destination`() {
        InstalledLinuxGfVpnSmoke.MarkerEndpoint().use { endpoint ->
            SocksFixture(allow = false).use { proxy ->
                assertThrows(IOException::class.java) {
                    InstalledLinuxGfVpnSmoke.requestMarker(proxy.session(), endpoint.port)
                }
                proxy.await()
                assertEquals(0, endpoint.hits.get())
            }
        }
    }

    private class SocksFixture(private val allow: Boolean) : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        private val worker = CompletableFuture.runAsync { serve() }

        fun session() = ProxyEngineSession(
            "127.0.0.1",
            server.localPort,
            socksCredentials = SocksCredentials("user", "password"),
        ) {}

        private fun serve() {
            server.accept().use { socket ->
                socket.soTimeout = 5_000
                val input = DataInputStream(socket.getInputStream())
                val output = socket.getOutputStream()
                check(input.readUnsignedByte() == 5)
                val methods = ByteArray(input.readUnsignedByte()).also(input::readFully)
                check(2.toByte() in methods)
                output.write(byteArrayOf(5, 2))
                check(input.readUnsignedByte() == 1)
                check(readString(input) == "user")
                check(readString(input) == "password")
                output.write(byteArrayOf(1, 0))
                check(input.readUnsignedByte() == 5)
                check(input.readUnsignedByte() == 1)
                check(input.readUnsignedByte() == 0)
                check(input.readUnsignedByte() == 1)
                val address = ByteArray(4).also(input::readFully)
                check(address.contentEquals(byteArrayOf(127, 0, 0, 1)))
                val port = input.readUnsignedShort()
                val status = if (allow) 0.toByte() else 5.toByte()
                output.write(byteArrayOf(5, status, 0, 1, 127, 0, 0, 1, 0, 0))
                if (allow) relayRequest(socket, port)
            }
        }

        private fun readString(input: DataInputStream): String {
            val bytes = ByteArray(input.readUnsignedByte()).also(input::readFully)
            return bytes.toString(Charsets.US_ASCII)
        }

        private fun relayRequest(socket: Socket, port: Int) {
            val reader = socket.getInputStream().bufferedReader()
            check(reader.readLine() == "GET /marker HTTP/1.1")
            var line = reader.readLine()
            var headers = 0
            while (line != "") {
                check(line != null && ++headers <= 16)
                line = reader.readLine()
            }
            Socket("127.0.0.1", port).use { destination ->
                destination.soTimeout = 5_000
                val request = "GET /marker HTTP/1.1\r\nHost: localhost\r\n\r\n"
                destination.getOutputStream().write(request.toByteArray())
                destination.getInputStream().copyTo(socket.getOutputStream())
            }
        }

        fun await() {
            worker.get(5, TimeUnit.SECONDS)
        }

        override fun close() {
            server.close()
            await()
        }
    }
}
