package ru.ozero.desktop.vpn.routing

import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.warp.WarpUnderlaySocketFactory

internal class DnsPinnedFailoverTest {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `failed connect tries only pinned routes with no network connection`(ipv4Only: Boolean) {
        val attempted = mutableListOf<String>()
        val factory = object : SocketFactory() {
            override fun createSocket(): Socket = object : Socket() {
                override fun connect(endpoint: SocketAddress?, timeout: Int) {
                    val target = endpoint as InetSocketAddress
                    attempted += target.address.hostAddress
                    assertEquals(443, target.port)
                    throw ConnectException("synthetic connection refusal")
                }
            }

            override fun createSocket(host: String, port: Int): Socket = error("Unexpected direct socket")
            override fun createSocket(host: InetAddress, port: Int): Socket = error("Unexpected direct socket")
            override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
                error("Unexpected direct socket")
            override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
                error("Unexpected direct socket")
        }
        val client = DnsOverHttpsUpstreamResolver.createPinnedClient(factory, ipv4Only = ipv4Only)
        val request = Request.Builder().url("https://cloudflare-dns.com/dns-query")
            .post(byteArrayOf(0, 1).toRequestBody()).build()
        try {
            assertTrue(client.retryOnConnectionFailure)
            assertFalse(client.followRedirects)
            assertFalse(client.followSslRedirects)
            assertEquals(6000, client.callTimeoutMillis)
            assertThrows(IOException::class.java) { client.newCall(request).execute() }
            val expected = listOf("1.1.1.1", "1.0.0.1") + if (ipv4Only) {
                emptyList()
            } else {
                listOf("2606:4700:4700:0:0:0:0:1111", "2606:4700:4700:0:0:0:0:1001")
            }
            assertEquals(expected, attempted)
        } finally {
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun `WARP underlay receives each pinned target without bypassing its socket factory`() {
        val attempted = mutableListOf<String>()
        val factory = WarpUnderlaySocketFactory { target, _ ->
            attempted += target.address.hostAddress
            assertEquals(443, target.port)
            throw ConnectException("synthetic WARP relay refusal")
        }
        val client = DnsOverHttpsUpstreamResolver.createPinnedClient(factory, ipv4Only = true)
        val request = Request.Builder().url("https://cloudflare-dns.com/dns-query")
            .post(byteArrayOf(0, 1).toRequestBody()).build()
        try {
            assertThrows(IOException::class.java) { client.newCall(request).execute() }
            assertEquals(listOf("1.1.1.1", "1.0.0.1"), attempted)
        } finally {
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
        }
    }
}
