package ru.ozero.desktop.vpn.core

import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.EventListener
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.DesktopPolicyProbe
import ru.ozero.desktop.desktopPolicyProbeFor
import ru.ozero.desktop.engines.gfvpn.isPublicSourceAddress
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingMatchMode
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule
import java.util.concurrent.TimeUnit

class DesktopInternetVerifierTest {
    private val server = MockWebServer().apply { start() }
    private val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .callTimeout(2, TimeUnit.SECONDS)
        .readTimeout(1, TimeUnit.SECONDS)
        .build()

    @AfterEach
    fun stop() = server.shutdown()

    private fun url(path: String) = server.url(path).newBuilder().host("localhost").build().toString()

    private fun verifier(vararg paths: String, timeoutMillis: Long = 10_000L) =
        DesktopInternetVerifier(client, paths.map(::url), timeoutMillis)

    @Test
    fun `strict Windows address proof rejects documentation and reserved responses`() = runBlocking {
        for (address in listOf("192.0.2.1", "198.51.100.1", "203.0.113.1", "240.0.0.1", "2001:db8::1")) {
            server.enqueue(MockResponse().setBody("""{"ip":"$address"}"""))
            val strict = DesktopInternetVerifier(client, listOf(url("/json")), 5_000, ::isPublicSourceAddress)
            assertTrue(strict.verify(policy, "warp") is LinuxPolicyProbeResult.Unavailable, address)
            assertNull(DesktopInternetVerifier.parseTrace("ip=$address\n", ::isPublicSourceAddress))
        }
    }

    @Test
    fun `failed geo services fall back to the cloudflare trace without failing the session`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setBody("{}"))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setBody("fl=1\nip=8.8.4.4\nloc=nl\nwarp=off\n"))
        val result = verifier("/json/", "/json", "/cdn-cgi/trace").verify(policy, "warp")
        assertEquals(LinuxPolicyProbeResult.Verified(DesktopIpInfo("8.8.4.4", null, "NL", null)), result)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `geo metadata is taken from the first service that answers with a public address`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ip":"10.0.0.1","country":"LAN"}"""))
        server.enqueue(
            MockResponse().setBody(
                """{"ip":"2606:4700:4700::1111","country_name":"Germany","country_code":"de","city":"Berlin\nX"}""",
            ),
        )
        val result = verifier("/a", "/b").verify(policy, "warp")
        assertEquals(
            LinuxPolicyProbeResult.Verified(DesktopIpInfo("2606:4700:4700::1111", "Germany", "DE", null)),
            result,
        )
        val request = server.takeRequest()
        assertEquals("application/json", request.getHeader("Accept"))
        assertEquals("Ozero-Desktop-IpInfo/1", request.getHeader("User-Agent"))
    }

    @Test
    fun `unreachable redirected malformed or oversized answers are inconclusive and never a failure`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", url("/elsewhere")))
        server.enqueue(MockResponse().setBody("not json"))
        server.enqueue(MockResponse().setBody("x".repeat(16 * 1024 + 1)))
        server.enqueue(MockResponse().setBody("loc=NL\n"))
        val result = verifier("/a", "/b", "/c", "/d", "/cdn-cgi/trace").verify(policy, "warp")
        assertTrue(result is LinuxPolicyProbeResult.Unavailable)
        assertEquals(5, server.requestCount)
    }

    @Test
    fun `a hung service is bounded by the verification deadline`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val result = withTimeout(5_000) { verifier("/hang", timeoutMillis = 300).verify(policy, "warp") }
        assertTrue(result is LinuxPolicyProbeResult.Unavailable)
    }

    private fun trackingClient(cancelled: CountDownLatch) = client.newBuilder()
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .eventListener(object : EventListener() {
            override fun canceled(call: okhttp3.Call) {
                cancelled.countDown()
            }
        })
        .build()

    @Test
    fun `slow primary allows a verified fallback and its socket is cancelled before return`() = runBlocking {
        val cancelled = CountDownLatch(1)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse().setBody("""{"ip":"8.8.8.8"}"""))
        val verifier = DesktopInternetVerifier(trackingClient(cancelled), listOf(url("/a"), url("/b"), url("/c")))
        val result = withTimeout(5_000) { verifier.verify(policy, "warp") }
        assertEquals(LinuxPolicyProbeResult.Verified(DesktopIpInfo("8.8.8.8", null, null, null)), result)
        assertEquals(0L, cancelled.count)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `owner cancellation stops both pending calls and never starts additional probes`() = runBlocking {
        val cancelled = CountDownLatch(2)
        repeat(2) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)) }
        val verifier = DesktopInternetVerifier(trackingClient(cancelled), listOf(url("/a"), url("/b"), url("/c")))
        val verification = launch { verifier.verify(policy, "warp") }
        try {
            withContext(Dispatchers.IO) {
                repeat(2) { assertTrue(server.takeRequest(4, TimeUnit.SECONDS) != null) }
            }
        } finally {
            withTimeout(4_000) { verification.cancelAndJoin() }
        }
        assertEquals(0L, cancelled.count)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `services routed outside the active engine are never contacted`() = runBlocking {
        val direct = DesktopRoutingRule(
            id = "direct",
            priority = 1,
            enabled = true,
            action = DesktopRoutingAction.DIRECT,
            domains = listOf("localhost"),
            matchMode = DesktopRoutingMatchMode.ANY,
        )
        val excluded = listOf(
            policy.copy(rules = listOf(direct)),
            policy.copy(defaultAction = DesktopRoutingAction.DIRECT),
            policy.copy(defaultEngineId = "fptn"),
        )
        for (candidate in excluded) {
            assertTrue(verifier("/json").verify(candidate, "warp") is LinuxPolicyProbeResult.Unavailable)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `default services include neutral fallbacks besides geo lookups`() {
        assertEquals(
            listOf(
                "https://ipapi.co/json/",
                "https://ifconfig.co/json",
                "https://www.cloudflare.com/cdn-cgi/trace",
                "https://api.ipify.org/?format=json",
            ),
            DesktopInternetVerifier.DEFAULT_ENDPOINTS,
        )
    }

    @Test
    fun `only global unicast literals count as an egress address`() {
        for (global in listOf("8.8.8.8", "1.0.0.1", "2606:4700:4700::1111", "100.128.0.1")) {
            assertTrue(DesktopInternetVerifier.isGlobalAddress(global), global)
        }
        val local = listOf(
            "", "10.1.2.3", "192.168.0.1", "172.16.5.4", "127.0.0.1", "169.254.1.1", "100.64.0.1",
            "198.18.0.9", "0.1.2.3", "224.0.0.1", "::1", "fe80::1", "fd00::1", "fc00::1", "::",
            "256.1.1.1", "1.2.3", "1.2.3.4.5", "a.b.c.d", "example.com", "zz::1", "1.2.3.x",
        )
        for (address in local) {
            assertFalse(DesktopInternetVerifier.isGlobalAddress(address), address)
        }
    }

    @Test
    fun `each desktop platform gets its own tunnel verification`() = runBlocking {
        val session = PolicySession(policy, "warp", "9.9.9.9")
        server.enqueue(MockResponse().setBody("""{"ip":"8.8.8.8"}"""))
        val windows: DesktopPolicyProbe = requireNotNull(
            desktopPolicyProbeFor("Windows 11"),
        )
        assertTrue(windows.verify(session) is LinuxPolicyProbeResult.Unavailable)
        assertEquals(0, server.requestCount)
        val linux = requireNotNull(
            desktopPolicyProbeFor(
                "Linux",
                linux = {
                    LinuxPolicyTunReadiness(launch = { command ->
                        assertEquals("9.9.9.9", command[9])
                        error("probe process unavailable")
                    })
                },
            ),
        )
        assertTrue(runCatching { linux.verify(session) }.isFailure)
        assertNull(desktopPolicyProbeFor("Mac OS X"))
    }
}
