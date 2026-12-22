package ru.ozero.desktop

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.core.SocksCredentials

class InstalledLinuxGfVpnTransportTest {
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
