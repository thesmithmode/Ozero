package ru.ozero.desktop.vpn.core

import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule

class DesktopProbeSelectionBoundaryTest {
    private val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())

    @Test
    fun `all mode excludes matching suffixes and process only overrides but permits unrelated domains`() {
        val direct = DesktopRoutingRule(
            id = "selection",
            priority = 1,
            enabled = true,
            action = DesktopRoutingAction.DIRECT,
            domainSuffixes = listOf("probe.example"),
        )
        fun allowed(rule: DesktopRoutingRule, host: String) =
            policy.copy(rules = listOf(rule)).allowsProbe(host, "warp")
        assertFalse(allowed(direct, "probe.example"))
        assertFalse(allowed(direct, "api.probe.example"))
        assertTrue(allowed(direct, "otherprobe.example"))
        val process = direct.copy(processNames = listOf("browser"), domainSuffixes = emptyList())
        assertFalse(allowed(process, "probe.example"))
        assertTrue(allowed(process.copy(domains = listOf("other.example")), "probe.example"))
        val same = direct.copy(action = DesktopRoutingAction.ENGINE)
        assertTrue(allowed(same, "probe.example"))
        assertTrue(allowed(same.copy(engineId = "warp"), "probe.example"))
        assertFalse(allowed(same.copy(engineId = "other"), "probe.example"))
    }

    @Test
    fun `shared and benchmark address ranges reject both ends and permit adjacent global literals`() {
        for (ip in listOf("100.63.255.255", "100.128.0.0", "198.17.255.255", "198.20.0.0")) {
            assertTrue(DesktopInternetVerifier.isGlobalAddress(ip), ip)
        }
        for (ip in listOf("100.64.0.0", "100.127.255.255", "198.18.0.0", "198.19.255.255", "2001::1::2")) {
            assertFalse(DesktopInternetVerifier.isGlobalAddress(ip), ip)
        }
    }

    @Test
    fun `default verifier skips an empty endpoint list and cancellation ends fallback`() {
        val noProbes = DesktopInternetVerifier(endpoints = emptyList())
        assertTrue(runBlocking { noProbes.verify(policy, "warp") } is LinuxPolicyProbeResult.Unavailable)
        val cancelled = CancellationException("cancelled")
        var count = 0
        val verifier = verifier {
            count++
            throw cancelled
        }
        val caught = assertThrows(CancellationException::class.java) {
            runBlocking { verifier.verify(policy, "warp") }
        }
        assertEquals(cancelled.message, caught.message)
        assertEquals(1, count)
    }

    @Test
    fun `local trace falls back to JSON and malformed location fields are dropped`() = runBlocking {
        for (code in listOf("1A", "A", "ABC")) {
            val result = verifier { path ->
                if (path == "/cdn-cgi/trace") {
                    "ip=127.0.0.1\nloc=US"
                } else {
                    JSONObject().put("ip", "8.8.8.8")
                        .put("country_name", "null")
                        .put("country", " Example ")
                        .put("country_code", code)
                        .put("city", "x".repeat(65))
                        .toString()
                }
            }.verify(policy, "warp")
            assertEquals(LinuxPolicyProbeResult.Verified(DesktopIpInfo("8.8.8.8", "Example", null, null)), result)
        }
    }

    private fun verifier(body: (String) -> String) = DesktopInternetVerifier(
        client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body(request.url.encodedPath).toResponseBody())
                .build()
        }.build(),
        endpoints = listOf("https://probe.example/cdn-cgi/trace", "https://probe.example/json"),
    )
}
