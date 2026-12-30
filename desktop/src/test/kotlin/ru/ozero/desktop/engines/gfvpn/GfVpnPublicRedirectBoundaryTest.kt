package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.net.URI
import java.time.Duration
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GfVpnPublicRedirectBoundaryTest {
    @Test
    fun `transport rejects endpoint changes before another request`() {
        val origin = GfVpnPublicSource.CYBERPORTAL_ORIGIN
        val cases = listOf(
            "/api/subscriptions" to "/CP-001",
            "/CP-001" to "/api/subscriptions",
            "/CP-001" to "/CP-002",
            "/CP-002" to "/CP-001",
        )
        for ((source, destination) in cases) {
            val requests = mutableListOf<String>()
            val interceptor = Interceptor { chain ->
                val request = chain.request()
                requests += request.url.encodedPath
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(if (requests.size == 1) 302 else 200)
                    .message("fixture")
                    .header("Location", "$origin$destination")
                    .body("".toResponseBody())
                    .build()
            }
            val transport = GfVpnSecureHttp(Duration.ofSeconds(5), 100, interceptor = interceptor)
            val failure = assertThrows(IOException::class.java) {
                transport.get(URI("$origin$source"), emptyMap(), true)
            }
            assertEquals("Небезопасное перенаправление публичного источника", failure.message)
            assertEquals(listOf(source), requests)
        }
    }

    @Test
    fun `public redirect stays on selected endpoint`() {
        val catalog = URI(GfVpnPublicSource.CYBERPORTAL_CATALOG_URL)
        val pack = URI("${GfVpnPublicSource.CYBERPORTAL_ORIGIN}/CP-001")
        assertTrue(publicSourceRedirectAllowed(catalog, catalog))
        assertTrue(publicSourceRedirectAllowed(pack, pack))
        assertFalse(publicSourceRedirectAllowed(catalog, pack))
        assertFalse(publicSourceRedirectAllowed(pack, URI("${GfVpnPublicSource.CYBERPORTAL_ORIGIN}/CP-002")))
        assertFalse(publicSourceRedirectAllowed(pack, URI(GfVpnPublicSource.URL)))
        assertFalse(publicSourceRedirectAllowed(pack, URI("https://example.invalid/CP-001")))
    }
}
