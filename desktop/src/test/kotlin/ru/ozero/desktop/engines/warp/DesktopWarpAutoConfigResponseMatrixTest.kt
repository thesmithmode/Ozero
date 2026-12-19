package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopWarpAutoConfigResponseMatrixTest {
    @Test
    fun `registration extracts profile from every supported mirror envelope`() = runTest {
        val escapedConfig = JSONObject.quote(validConfig)
        val encoded = Base64.getEncoder().encodeToString(validConfig.toByteArray(Charsets.UTF_8))
        val responses = listOf(
            validConfig,
            "mirror preamble\n$validConfig",
            """{"content":{"amQuick":$escapedConfig}}""",
            """{"content":{"wgQuick":$escapedConfig}}""",
            """{"content":{"configBase64":"$encoded"}}""",
            """{"data":$escapedConfig}""",
            """{"config":$escapedConfig}""",
            """{"wireguard":$escapedConfig}""",
            """{"conf":$escapedConfig}""",
            """{"data":{"one":$escapedConfig,"two":"not a profile"}}""",
            """{"configs":{"one":$escapedConfig}}""",
            """{"config":{"one":$escapedConfig}}""",
            "{ malformed json\n$validConfig",
        )

        responses.forEachIndexed { index, response ->
            val result = auto(response).register()

            assertTrue(result.isSuccess, "response envelope $index should be accepted")
            assertTrue(result.getOrThrow().rawIni.startsWith("[Interface]"))
        }
    }

    @Test
    fun `rejects invalid envelopes base64 huge responses and unsuccessful mirror status`() = runTest {
        val invalidResponses = listOf(
            "not a config",
            """{"content":{"configBase64":"%%%"}}""",
            """{"content":{"configBase64":"A"}}""",
            """{"data":"none","configs":{"first":"missing","second":"still missing"}}""",
            """{"success":false,"content":{"amQuick":${JSONObject.quote(validConfig)}}}""",
            "x".repeat(DesktopWarpAutoConfig.MAX_RESPONSE_BYTES + 1),
        )

        invalidResponses.forEachIndexed { index, response ->
            val result = auto(response).register()

            assertFalse(result.isSuccess, "invalid response $index must fail")
        }
    }

    @Test
    fun `accepts only documented Cloudflare IPv4 ranges and rejects malformed numeric addresses`() = runTest {
        val accepted = listOf(
            "162.159.192.0",
            "162.159.195.255",
            "188.114.96.0",
            "188.114.99.255",
        )
        accepted.forEach { address ->
            val result = auto(validConfig.replace("engage.cloudflareclient.com", address)).register()
            assertTrue(result.isSuccess, "expected Cloudflare endpoint $address")
        }

        val rejected = listOf(
            "162.159.191.255",
            "162.159.196.0",
            "188.114.95.255",
            "188.114.100.0",
            "162.159.x.1",
            "other.example",
            "162.159.999.invalid",
            "162.159.99999999999.invalid",
            "999.159.195.1",
            "2001:db8::1",
        )
        rejected.forEach { address ->
            val result = auto(validConfig.replace("engage.cloudflareclient.com", address)).register()
            assertTrue(result.isFailure, "unexpected endpoint $address must fail")
            if (address in setOf("162.159.191.255", "162.159.196.0", "188.114.95.255", "188.114.100.0")) {
                assertTrue(
                    result.exceptionOrNull()?.message.orEmpty().contains("peer endpoint"),
                    "$address was rejected for ${result.exceptionOrNull()?.message}",
                )
            }
        }
    }

    @Test
    fun `IPv6 only registration requires a matching default route`() = runTest {
        val ipv6 = validConfig.replace("172.16.0.2, ", "").replace("0.0.0.0/0, ", "")
        val profile = auto(ipv6).register().getOrThrow().profile.config
        assertEquals("", profile.interfaceAddressV4)
        assertEquals(listOf("::/0"), profile.allowedIps)

        val mismatched = auto(ipv6.replace("::/0", "0.0.0.0/0")).register()
        assertEquals(
            "WARP mirror must include full-tunnel IPv4 or IPv6 routes",
            mismatched.exceptionOrNull()?.message,
        )
    }

    @Test
    fun `mirror fallback ignores undecodable content and rejects negative keepalive`() = runTest {
        val envelope = JSONObject()
            .put("content", JSONObject().put("configBase64", "A"))
            .put("data", "unavailable")
            .put("config", validConfig)
        assertEquals(validConfig, auto(envelope.toString()).register().getOrThrow().rawIni)
        val invalid = auto(validConfig.replace("Keepalive = 25", "Keepalive = -1")).register()
        assertEquals("WARP mirror returned invalid tunnel parameters", invalid.exceptionOrNull()?.message)
    }

    @Test
    fun `registration initialization validates each configured resource bound`() {
        assertThrows(IllegalArgumentException::class.java) { auto(validConfig, mirrors = List(129) { MIRROR }) }
        assertThrows(IllegalArgumentException::class.java) {
            auto(validConfig, mirrors = listOf("https:/api/warp"))
        }
        assertThrows(IllegalArgumentException::class.java) { auto(validConfig, concurrency = 0) }
        assertThrows(IllegalArgumentException::class.java) { auto(validConfig, concurrency = 17) }
        assertThrows(IllegalArgumentException::class.java) { auto(validConfig, totalBudgetMs = 0) }
        assertThrows(IllegalArgumentException::class.java) { auto(validConfig, totalBudgetMs = 120_001) }
        assertThrows(IllegalArgumentException::class.java) { auto(validConfig, perMirrorTimeoutMs = 0) }
        assertThrows(IllegalArgumentException::class.java) { auto(validConfig, perMirrorTimeoutMs = 30_001) }
    }

    @Test
    fun `empty mirrors and transport exceptions return bounded registration failures`() = runTest {
        val emptyMirrors = auto(validConfig, mirrors = emptyList()).register()
        assertEquals("No WARP registration mirrors are configured", emptyMirrors.exceptionOrNull()?.message)

        val failure = IOException("network unavailable")
        val transportFailure = auto(
            validConfig,
            transport = DesktopWarpRegistrationTransport { _, _, _ -> Result.failure(failure) },
        ).register()
        assertFalse(transportFailure.isSuccess)
        assertEquals(failure, transportFailure.exceptionOrNull())
    }

    private fun auto(
        response: String,
        mirrors: List<String> = listOf(MIRROR),
        concurrency: Int = 1,
        totalBudgetMs: Long = 2_000,
        perMirrorTimeoutMs: Long = 1_000,
        transport: DesktopWarpRegistrationTransport = DesktopWarpRegistrationTransport { _, _, _ ->
            Result.success(response)
        },
    ) = DesktopWarpAutoConfig(
        transport = transport,
        mirrors = mirrors,
        concurrency = concurrency,
        totalBudgetMs = totalBudgetMs,
        perMirrorTimeoutMs = perMirrorTimeoutMs,
    )

    private companion object {
        const val MIRROR = "https://warp-matrix.example/api/warp"
        val validConfig = """
            [Interface]
            PrivateKey = AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=
            Address = 172.16.0.2, 2606:4700:110:8af5:7421:75f0:3c0f:f366
            DNS = 1.1.1.1, 2606:4700:4700::1111
            MTU = 1280

            [Peer]
            PublicKey = ${DesktopWarpAutoConfig.CLOUDFLARE_WARP_PEER_PUBKEY}
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = engage.cloudflareclient.com:4500
            PersistentKeepalive = 25
        """.trimIndent()
    }
}
