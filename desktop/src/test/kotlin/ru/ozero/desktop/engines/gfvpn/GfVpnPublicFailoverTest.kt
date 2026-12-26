package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.time.Duration
import javax.net.SocketFactory
import okhttp3.Dns
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class GfVpnPublicFailoverTest {
    @Test
    fun `public GET tries next secure DNS address but credentialed and private requests do not`() {
        val cases: List<Triple<String, Map<String, String>, Int>> = listOf(
            Triple(GfVpnPublicSource.URL, emptyMap(), 2),
            Triple("https://RAW.GITHUBUSERCONTENT.COM:443/Pawdroid/Free-servers/main/sub", emptyMap(), 2),
            Triple(GfVpnPublicSource.CYBERPORTAL_CATALOG_URL, emptyMap(), 2),
            Triple("https://warp-gen.cyb-portal.org/CP-001", emptyMap(), 2),
            Triple(GfVpnPublicSource.URL, mapOf("Authorization" to "Bearer fixture"), 1),
            Triple("https://private.example/sub?token=fixture", emptyMap(), 1),
        )
        for ((url, headers, expectedAttempts) in cases) {
            val attempted = mutableListOf<String>()
            val resolved = mutableListOf<String>()
            val timeouts = mutableListOf<Int>()
            val factory = RefusingSocketFactory(attempted, timeouts)
            val transport = GfVpnSecureHttp(Duration.ofSeconds(5), 100, socketFactory = factory) { _, _ ->
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        resolved += hostname
                        return listOf(
                            InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)),
                            InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)),
                        )
                    }
                }
            }
            assertThrows(IOException::class.java) { transport.get(URI(url), headers, false) }
            assertEquals(expectedAttempts, attempted.size)
            assertEquals(listOf("8.8.8.8", "1.1.1.1").take(expectedAttempts), attempted)
            if (expectedAttempts == 2) {
                assertTrue(timeouts.all { it in 1..2_500 })
            } else {
                assertEquals(listOf(5_000), timeouts)
            }
            assertEquals(listOf(URI(url).host.lowercase()), resolved)
        }
    }

    @Test
    fun `public URL variants retain the same strict endpoint and cache classification`() {
        val pawdroid = listOf(
            GfVpnPublicSource.URL,
            "https://RAW.GITHUBUSERCONTENT.COM:443/Pawdroid/Free-servers/main/sub",
            "HTTPS://raw.githubusercontent.com/Pawdroid/Free-servers/main/sub",
        )
        for (url in pawdroid) {
            assertTrue(GfVpnPublicSource.isPublicHttpUrl(url))
            assertTrue(publicSourceRedirectAllowed(URI(url)))
            assertTrue(GfVpnPublicSource.isPublicSubscriptionSource(GfVpnV2Catalog.SUBSCRIPTION + url))
        }
        val catalog = "https://WARP-GEN.CYB-PORTAL.ORG:443/api/subscriptions"
        assertTrue(GfVpnPublicSource.isPublicHttpUrl(catalog))
        assertTrue(publicSourceRedirectAllowed(URI(catalog)))
        assertFalse(GfVpnPublicSource.isPublicSubscriptionSource(GfVpnV2Catalog.SUBSCRIPTION + catalog))
        val invalid = listOf(
            "https://raw.githubusercontent.com:444/Pawdroid/Free-servers/main/sub",
            "https://user@raw.githubusercontent.com/Pawdroid/Free-servers/main/sub",
            "https://raw.githubusercontent.com/Pawdroid/Free-servers/main/sub?token=fixture",
            "https://raw.githubusercontent.com/Pawdroid/Free-servers/main/sub#fragment",
            "https://raw.githubusercontent.com/pawdroid/Free-servers/main/sub",
            "https://raw.githubusercontent.com/Pawdroid%2FFree-servers/main/sub",
        )
        for (url in invalid) {
            assertFalse(GfVpnPublicSource.isPublicHttpUrl(url))
            assertFalse(publicSourceRedirectAllowed(URI(url)))
            assertFalse(GfVpnPublicSource.isPublicSubscriptionSource(GfVpnV2Catalog.SUBSCRIPTION + url))
        }
    }

    private class RefusingSocketFactory(
        private val attempted: MutableList<String>,
        private val timeouts: MutableList<Int>,
    ) : SocketFactory() {
        override fun createSocket(): Socket = object : Socket() {
            override fun connect(endpoint: SocketAddress?, timeout: Int) {
                val target = endpoint as InetSocketAddress
                attempted += target.address.hostAddress
                timeouts += timeout
                assertEquals(443, target.port)
                if (attempted.size == 1) {
                    throw SocketTimeoutException("synthetic timeout")
                }
                throw ConnectException("synthetic refusal")
            }
        }

        override fun createSocket(host: String, port: Int): Socket = error("Unexpected direct socket")
        override fun createSocket(host: InetAddress, port: Int): Socket = error("Unexpected direct socket")
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
            error("Unexpected direct socket")
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
            error("Unexpected direct socket")
    }
}
