package ru.ozero.desktop.engines

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Engine
import ru.ozero.desktop.engines.opera.OperaDesktopRuntime
import ru.ozero.desktop.vpn.core.SocksCredentials

class DesktopSocksNegotiationTest {
    @Test
    fun `Opera readiness requires a complete SOCKS5 no-authentication reply`() {
        val runtime = OperaDesktopRuntime.system()
        for (reply in listOf(byteArrayOf(5), byteArrayOf(4, 0), byteArrayOf(5, 2), byteArrayOf(5, 0))) {
            val ready = exchange(runtime.isSocks5Ready) { socket ->
                assertArrayEquals(byteArrayOf(5, 1, 0), socket.getInputStream().readNBytes(3))
                socket.getOutputStream().write(reply)
            }
            assertEquals(reply.contentEquals(byteArrayOf(5, 0)), ready, reply.contentToString())
        }
    }

    @Test
    fun `gfVPN encodes credential lengths in bytes and requires a complete RFC 1929 success`() {
        val credentials = SocksCredentials("xΩ", "abc")
        for (status in listOf(byteArrayOf(1), byteArrayOf(2, 0), byteArrayOf(1, 2), byteArrayOf(1, 0))) {
            val ready = exchange({ GfVpnV2Engine.probeAuthenticatedSocks(it, credentials) }) { socket ->
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                assertArrayEquals(byteArrayOf(5, 1, 2), input.readNBytes(3))
                output.write(byteArrayOf(5, 2))
                val expected = byteArrayOf(1, 3) + "xΩ".toByteArray() + byteArrayOf(3) + "abc".toByteArray()
                assertArrayEquals(expected, input.readNBytes(expected.size))
                output.write(status)
            }
            assertEquals(status.contentEquals(byteArrayOf(1, 0)), ready, status.contentToString())
        }
    }

    private fun exchange(probe: (Int) -> Boolean, respond: (Socket) -> Unit): Boolean {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val result = CompletableFuture.supplyAsync { probe(server.localPort) }
            server.accept().use { socket ->
                socket.soTimeout = 5_000
                respond(socket)
            }
            return result.get(5, TimeUnit.SECONDS)
        }
    }
}
