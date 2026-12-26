package ru.ozero.desktop.engines.warp

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import java.io.IOException
import java.net.URI
import java.util.Base64
import ru.ozero.desktop.vpn.routing.DesktopWarpRoutePlanFactory

class DesktopWarpAutoConfigTest {
    private val validConf = """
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

    @Test
    fun `unusable mirror profiles never start the registration cooldown`() = runTest {
        val privateKey = validConf.substringAfter("PrivateKey = ").substringBefore('\n')
        val invalidProfiles = listOf(
            validConf.replace(privateKey, "AA=="),
            validConf.replace(privateKey, privateKey.dropLast(1)),
            validConf.replace("MTU = 1280", "MTU = 575"),
            validConf.replace("MTU = 1280", "MTU = 9001"),
            validConf.replace("PersistentKeepalive = 25", "PersistentKeepalive = 65536"),
        )
        invalidProfiles.forEachIndexed { index, invalid ->
            val transport = FakeTransport(responses = listOf(Result.success(invalid), Result.success(validConf)))
            val registration = auto(transport)
            assertTrue(registration.register().isFailure, "mirror case $index")
            assertEquals(0L, registration.remainingCooldownMs())
            assertEquals(validConf, registration.register().getOrThrow().rawIni)
        }
    }

    @Test
    fun `registration skips mirrors whose DNS would break the Linux route plan`() = runTest {
        val numeric = validConf.replace("engage.cloudflareclient.com", "162.159.195.1")
        val invalid = numeric.replace("1.1.1.1", "dns.invalid")
        val excessive = numeric.replace("1.1.1.1", (1..9).joinToString(", ") { "192.0.2.$it" })
        val transport = FakeTransport(
            responses = listOf(invalid, excessive, numeric).map { Result.success(it) },
        )
        val registration = DesktopWarpAutoConfig(
            transport = transport,
            mirrors = (1..3).map { "https://mirror$it.example/api/warp" },
            concurrency = 1,
        )

        val registered = registration.register().getOrThrow()
        val resolved = DesktopWarpRoutePlanFactory.create(registered.profile.config, linux = true, egressOnly = true)
        assertEquals(3, transport.calls.size)
        assertEquals(numeric, registered.rawIni)
        assertEquals("1.1.1.1", resolved.config.dnsServers.first())
        assertEquals(listOf("162.159.195.1/32"), resolved.routePlan.bypassRoutes)
        assertTrue(resolved.routePlan.tunnelRoutes.isEmpty())
    }

    @Test
    fun `registration parses validated full tunnel config and reports progress`() = runTest {
        val transport = FakeTransport(Result.success(validConf))
        val progress = mutableListOf<String>()
        val auto = auto(transport)

        val result = auto.register(progress::add)

        assertTrue(result.isSuccess)
        assertEquals("engage.cloudflareclient.com:4500", result.getOrThrow().profile.config.peerEndpoint)
        assertEquals(validConf, result.getOrThrow().rawIni)
        assertEquals(listOf("1/1"), progress)
        assertEquals(DesktopWarpAutoConfig.PER_MIRROR_TIMEOUT_MS.toInt(), transport.calls.single().readTimeoutMs)
        assertEquals(
            DesktopWarpAutoConfig.requestBodyFor(transport.calls.single().url),
            transport.calls.single().body,
        )
        assertFalse(transport.calls.single().body.contains("\"key\""))
        assertTrue(auto.remainingCooldownMs() > 0L)
    }

    @Test
    fun `Cyberportal generation retries queue and acknowledges while retaining AWG settings`() = runTest {
        val blob = "ab".repeat(1200)
        val awgConf = validConf.replace(
            "MTU = 1280",
            """MTU = 1280
            S1 = 0
            S2 = 0
            Jc = 5
            Jmin = 100
            Jmax = 200
            H1 = 1
            H2 = 2
            H3 = 3
            H4 = 4
            I1 = <b 0x$blob>
            """.trimIndent(),
        )
        val transport = FakeTransport(
            replyResponses = listOf(
                Result.success(DesktopWarpHttpReply(503, 1, """{"success":false,"retry":true}""")),
                Result.success(
                    DesktopWarpHttpReply(
                        200,
                        body = JSONObject().put("success", true).put("deliveryId", "delivery-abc")
                            .put("content", JSONObject().put("importText", awgConf)).toString(),
                    ),
                ),
            ),
            ackResponses = listOf(Result.success(DesktopWarpHttpReply(200))),
        )

        val registered = DesktopWarpAutoConfig(transport = transport).generateFromCyberportal(
            DesktopWarpGeneratorPreset.AMNEZIA_ADVANCED,
        ).getOrThrow()

        assertEquals(2, transport.calls.size)
        assertEquals(75_000, transport.calls.first().readTimeoutMs)
        assertEquals("https://warp-gen.cyb-portal.org/api/warp", transport.calls.first().url)
        val body = JSONObject(transport.calls.first().body)
        assertEquals("computer", body.getString("deviceType"))
        assertEquals("wireguard", body.getString("configFormat"))
        assertEquals("advanced", body.getString("amneziaMode"))
        assertEquals("alt2408", body.getString("endpointId"))
        assertFalse(transport.calls.first().body.contains("PrivateKey"))
        val expectedAck = "https://warp-gen.cyb-portal.org/api/warp?ack=1&deliveryId=delivery-abc"
        assertEquals(listOf(expectedAck), transport.getCalls)
        assertEquals(blob, registered.profile.config.awgParams.payloadHexI1)
        assertEquals(5, registered.profile.config.awgParams.junkPacketCount)
        assertTrue(registered.profile.render().contains("I1 = <b 0x$blob>"))
        assertFalse(registered.toString().contains(registered.profile.config.privateKey))
        assertFalse(registered.toString().contains("PrivateKey"))
    }

    @Test
    fun `Cyberportal generation keeps validated config when acknowledgement returns an error`() = runTest {
        val transport = FakeTransport(
            replyResponses = listOf(
                Result.success(
                    DesktopWarpHttpReply(
                        200,
                        body = JSONObject().put("success", true).put("deliveryId", "delivery-abc")
                            .put("content", JSONObject().put("importText", validConf)).toString(),
                    ),
                ),
            ),
            ackResponses = listOf(Result.success(DesktopWarpHttpReply(503))),
        )

        val result = DesktopWarpAutoConfig(transport = transport).generateFromCyberportal(
            DesktopWarpGeneratorPreset.DEFAULT,
        )

        assertTrue(result.isSuccess)
    }

    @Test
    fun `Cyberportal rejects Amnezia parameters outside helper limits before acknowledgement`() = runTest {
        val invalid = validConf.replace("MTU = 1280", "MTU = 1280\nS3 = 1501")
        val body = JSONObject().put("success", true).put("deliveryId", "delivery-invalid-s3")
            .put("content", JSONObject().put("importText", invalid)).toString()
        val transport = FakeTransport(replyResponses = listOf(Result.success(DesktopWarpHttpReply(200, body = body))))

        val result = DesktopWarpAutoConfig(transport = transport).generateFromCyberportal(
            DesktopWarpGeneratorPreset.DEFAULT,
        )

        assertTrue(result.isFailure)
        assertTrue(transport.getCalls.isEmpty())
    }

    @Test
    fun `Cyberportal advanced preset rejects a vanilla WireGuard response`() = runTest {
        val body = JSONObject().put("success", true)
            .put("content", JSONObject().put("importText", validConf)).toString()
        val transport = FakeTransport(replyResponses = listOf(Result.success(DesktopWarpHttpReply(200, body = body))))

        val result = DesktopWarpAutoConfig(transport = transport).generateFromCyberportal(
            DesktopWarpGeneratorPreset.AMNEZIA_ADVANCED,
        )

        assertTrue(result.isFailure)
        assertTrue(transport.getCalls.isEmpty())
    }

    @Test
    fun `Cyberportal acknowledgement timeout is best effort but external cancellation remains active`() = runTest {
        val profileBody = JSONObject().put("success", true)
            .put("content", JSONObject().put("importText", validConf)).toString()
        val transport = FakeTransport(
            replyResponses = listOf(Result.success(DesktopWarpHttpReply(200, body = profileBody))),
            ackDelayMs = 30_000L,
        )
        val timeoutResult = DesktopWarpAutoConfig(transport = transport).generateFromCyberportal(
            DesktopWarpGeneratorPreset.DEFAULT,
        )
        assertTrue(timeoutResult.isSuccess)

        val cancelledTransport = FakeTransport(
            replyResponses = listOf(Result.success(DesktopWarpHttpReply(200, body = profileBody))),
            ackDelayMs = 30_000L,
        )
        val request = launch(start = CoroutineStart.UNDISPATCHED) {
            DesktopWarpAutoConfig(transport = cancelledTransport).generateFromCyberportal(
                DesktopWarpGeneratorPreset.DEFAULT,
            )
        }
        assertEquals(1, cancelledTransport.getCalls.size)
        request.cancel()
        request.join()
        assertTrue(request.isCancelled)
    }

    @Test
    fun `validated Cyberportal profile survives generation budget expiring during acknowledgement`() = runTest {
        val profileBody = JSONObject().put("success", true)
            .put("content", JSONObject().put("importText", validConf)).toString()
        val transport = FakeTransport(
            replyResponses = listOf(Result.success(DesktopWarpHttpReply(200, body = profileBody))),
            ackDelayMs = 30_000L,
            postDelayMs = 74_999L,
        )

        val result = DesktopWarpAutoConfig(transport = transport).generateFromCyberportal(
            DesktopWarpGeneratorPreset.DEFAULT,
        )

        assertTrue(result.isSuccess)
        assertEquals(1, transport.getCalls.size)
    }

    @Test
    fun `registration rejects unexpected Cloudflare peer key`() = runTest {
        val altered = validConf.replace(
            DesktopWarpAutoConfig.CLOUDFLARE_WARP_PEER_PUBKEY,
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        )

        val result = auto(FakeTransport(Result.success(altered))).register()

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("peer key"))
    }

    @Test
    fun `registration rejects selective routes which could bypass full tunnel`() = runTest {
        val selective = validConf.replace("AllowedIPs = 0.0.0.0/0, ::/0", "AllowedIPs = 10.0.0.0/8")

        val result = auto(FakeTransport(Result.success(selective))).register()

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("full-tunnel"))
    }

    @Test
    fun `registration accepts an automatically generated IPv4-only full tunnel profile`() = runTest {
        val ipv4OnlyProfile = validConf
            .replace(
                "Address = 172.16.0.2, 2606:4700:110:8af5:7421:75f0:3c0f:f366",
                "Address = 172.16.0.2",
            )
            .replace("AllowedIPs = 0.0.0.0/0, ::/0", "AllowedIPs = 0.0.0.0/0")

        val result = auto(FakeTransport(Result.success(ipv4OnlyProfile))).register()

        assertTrue(result.isSuccess)
        val generated = result.getOrThrow().profile.config
        assertTrue(generated.interfaceAddressV6.isBlank())
        listOf(true, false).forEach { linux ->
            val runtimeConfig = generated.copy(peerEndpoint = "198.51.100.1:4500")
            val routePlan = DesktopWarpRoutePlanFactory.create(
                runtimeConfig,
                linux = linux,
                egressOnly = true,
            ).routePlan
            assertTrue(routePlan.egressOnly)
            assertTrue(routePlan.tunnelRoutes.isEmpty())
            assertEquals(listOf("172.16.0.2/32"), routePlan.addresses)
            assertEquals(listOf("198.51.100.1/32"), routePlan.bypassRoutes)
            assertEquals(if (linux) 438 else null, routePlan.fwmark)

            val fullTunnelPlan = DesktopWarpRoutePlanFactory.create(runtimeConfig, linux = linux).routePlan
            assertFalse(fullTunnelPlan.egressOnly)
            assertEquals(listOf("0.0.0.0/1", "128.0.0.0/1"), fullTunnelPlan.tunnelRoutes)
            assertEquals(listOf("172.16.0.2/32"), fullTunnelPlan.addresses)
            assertEquals(listOf("198.51.100.1/32"), fullTunnelPlan.bypassRoutes)
            assertEquals(if (linux) 438 else null, fullTunnelPlan.fwmark)
        }
    }

    @Test
    fun `registration accepts only known Cloudflare anycast endpoint ranges`() = runTest {
        val knownAddress = validConf.replace("engage.cloudflareclient.com:4500", "162.159.195.1:4500")
        val knownResult = auto(FakeTransport(Result.success(knownAddress))).register()
        assertTrue(knownResult.isSuccess)

        val untrustedAddress = validConf.replace("engage.cloudflareclient.com:4500", "8.8.8.8:4500")
        val untrustedResult = auto(FakeTransport(Result.success(untrustedAddress))).register()
        assertTrue(untrustedResult.isFailure)
        assertTrue(untrustedResult.exceptionOrNull()?.message.orEmpty().contains("peer endpoint"))
    }

    @Test
    fun `registration accepts nested JSON and base64 mirror response`() = runTest {
        val encoded = Base64.getEncoder().encodeToString(validConf.toByteArray(Charsets.UTF_8))
        val response = """{"success":true,"content":{"configBase64":"$encoded"}}"""

        val result = auto(FakeTransport(Result.success(response))).register()

        assertTrue(result.isSuccess)
        assertEquals("engage.cloudflareclient.com:4500", result.getOrThrow().profile.config.peerEndpoint)
    }

    @Test
    fun `registration rejects mirror response that reports failure`() = runTest {
        val result = auto(FakeTransport(Result.success("""{"success":false,"message":"busy"}"""))).register()

        assertTrue(result.isFailure)
    }

    @Test
    fun `registration tries next bounded mirror after invalid result`() = runTest {
        val transport = FakeTransport(
            responses = listOf(
                Result.success("not a config"),
                Result.success(validConf),
            ),
        )
        val progress = mutableListOf<String>()
        val auto = DesktopWarpAutoConfig(
            transport = transport,
            mirrors = listOf("https://first.example/api/warp", "https://second.example/api/warp"),
            concurrency = 1,
            totalBudgetMs = 2_000,
            perMirrorTimeoutMs = 1_000,
        )

        val result = auto.register(progress::add)

        assertTrue(result.isSuccess)
        assertEquals(2, transport.calls.size)
        assertEquals(listOf("1/2", "2/2"), progress)
    }

    @Test
    fun `registration only accepts fixed HTTPS mirror endpoints`() {
        assertThrows(IllegalArgumentException::class.java) {
            DesktopWarpAutoConfig(
                transport = FakeTransport(Result.success(validConf)),
                mirrors = listOf("http://mirror.example/api/warp"),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopWarpAutoConfig(
                transport = FakeTransport(Result.success(validConf)),
                mirrors = listOf("https://mirror.example/other-path"),
            )
        }
    }

    @Test
    fun `default mirrors use unique HTTPS endpoints and canonical request body`() {
        assertEquals(8, DesktopWarpAutoConfig.DEFAULT_CONCURRENCY)
        val uris = DesktopWarpAutoConfig.DEFAULT_MIRRORS.map(::URI)
        assertEquals(DesktopWarpAutoConfig.DEFAULT_MIRRORS.size, uris.distinct().size)
        assertTrue(uris.all { it.scheme == "https" && !it.host.isNullOrBlank() && it.rawQuery == null })
        assertTrue(uris.all { it.rawPath == "/api/warp" || it.rawPath == "/api/generate" })
        assertTrue(uris.none { it.host.trimEnd('.').equals("warp-gen.cyb-portal.org", ignoreCase = true) })
        assertTrue(uris.any { it.rawPath == "/api/warp" })
        assertTrue(uris.any { it.rawPath == "/api/generate" })
        assertTrue(
            DesktopWarpAutoConfig.requestBodyFor("https://mirror.example/api/generate")
                .contains("\"configFormat\":\"wireguard\""),
        )
        assertTrue(
            DesktopWarpAutoConfig.requestBodyFor("https://mirror.example/api/warp")
                .contains("\"deviceType\":\"computer\""),
        )
    }

    @ParameterizedTest(name = "envelope={0}, rejected peer={1}, accepted peer={2}")
    @MethodSource("mirrorCases")
    fun `registration falls back across range boundaries and activates cooldown only after validation`(
        envelope: String,
        rejected: String,
        accepted: String,
    ) = runTest {
        fun response(host: String): String {
            val ini = validConf.replace(DesktopWarpAutoConfig.CLOUDFLARE_WARP_PEER_HOST, host)
            val root = JSONObject().put("success", true)
            val content = JSONObject().put("amQuick", "missing").put("wgQuick", "")
            root.put("content", content)
            when (envelope) {
                "amQuick", "wgQuick" -> content.put(envelope, "header\n$ini")
                "configBase64" -> content.put(envelope, Base64.getEncoder().encodeToString(ini.toByteArray()))
                "nested" -> root.put("data", JSONObject()).put("configs", JSONObject().put("profile", ini))
                else -> root.put(envelope, ini)
            }
            return root.toString()
        }

        val transport = FakeTransport(responses = listOf(rejected, accepted).map { Result.success(response(it)) })
        val mirrors = listOf("https://first.example/api/warp", "https://second.example:443/api/generate")
        var now = 100L
        val registration = DesktopWarpAutoConfig(transport, mirrors, concurrency = 1, nowMs = { now })
        val progress = mutableListOf<String>()

        val selected = registration.register(progress::add).getOrThrow()

        assertEquals("$accepted:4500", selected.profile.config.peerEndpoint)
        assertEquals(listOf("1/2", "2/2"), progress)
        assertEquals(mirrors, transport.calls.map { it.url })
        assertEquals(mirrors.map { DesktopWarpAutoConfig.requestBodyFor(it) }, transport.calls.map { it.body })
        now--
        assertEquals(DesktopWarpAutoConfig.COOLDOWN_MS, registration.remainingCooldownMs())
        assertTrue(registration.register().isFailure)
        assertEquals(2, transport.calls.size)
        now = 100L + DesktopWarpAutoConfig.COOLDOWN_MS
        assertEquals(0L, registration.remainingCooldownMs())
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "https:///api/warp", "https://mirror.example/api/warp?", "https://mirror.example/api/warp#",
            "https://mirror.example:444/api/warp", "https://@mirror.example/api/generate",
            "https://mirror.example/api/%77arp", "https://mirror.example/api/warp/../warp",
            "https://bad host.example/api/warp",
            "https://warp-gen.cyb-portal.org/api/warp",
            "https://WARP-GEN.Cyb-Portal.org.:443/api/generate",
        ],
    )
    fun `one invalid registration endpoint rejects the entire mirror set before any calls`(url: String) {
        val transport = FakeTransport(Result.success(validConf))
        assertThrows(IllegalArgumentException::class.java) {
            DesktopWarpAutoConfig(transport, listOf("https://valid.example/api/warp", url))
        }
        assertTrue(transport.calls.isEmpty())
    }

    companion object {
        @JvmStatic
        fun mirrorCases() = listOf(
            "amQuick", "wgQuick", "configBase64", "nested", "data", "config", "wireguard", "conf",
        ).flatMap { envelope ->
            mapOf(
                "162.159.191.255" to "162.159.192.1",
                "162.159.196.1" to "162.159.195.254",
                "188.114.95.255" to "188.114.96.1",
                "188.114.100.1" to "188.114.99.254",
                "162.158.192.1" to "162.159.193.1",
                "188.115.96.1" to "188.114.98.1",
                "a.b.c.example" to "162.159.194.1",
            ).map { (bad, good) -> Arguments.of(envelope, bad, good) }
        }
    }

    private fun auto(transport: DesktopWarpRegistrationTransport) = DesktopWarpAutoConfig(
        transport = transport,
        mirrors = listOf("https://test-mirror.example/api/warp"),
        concurrency = 1,
        totalBudgetMs = 2_000,
        perMirrorTimeoutMs = 1_000,
    )

    private class FakeTransport(
        private val result: Result<String>? = null,
        private val responses: List<Result<String>> = emptyList(),
        private val replyResponses: List<Result<DesktopWarpHttpReply>> = emptyList(),
        private val ackResponses: List<Result<DesktopWarpHttpReply>> = emptyList(),
        private val ackDelayMs: Long = 0L,
        private val postDelayMs: Long = 0L,
    ) : DesktopWarpRegistrationTransport {
        data class Call(val url: String, val body: String, val userAgent: String, val readTimeoutMs: Int)
        val calls = mutableListOf<Call>()
        val getCalls = mutableListOf<String>()
        private var responseIndex = 0
        private var replyIndex = 0
        private var ackIndex = 0

        override suspend fun postJson(url: String, body: String, userAgent: String): Result<String> {
            calls += Call(url, body, userAgent, DesktopWarpAutoConfig.PER_MIRROR_TIMEOUT_MS.toInt())
            return result ?: responses.getOrNull(responseIndex++) ?: Result.failure(IOException("no fake response"))
        }

        override suspend fun postJsonReply(
            url: String,
            body: String,
            userAgent: String,
            readTimeoutMs: Int,
        ): Result<DesktopWarpHttpReply> {
            calls += Call(url, body, userAgent, readTimeoutMs)
            if (postDelayMs > 0L) delay(postDelayMs)
            return replyResponses.getOrNull(replyIndex++)
                ?: (result ?: responses.getOrNull(responseIndex++) ?: Result.failure(IOException("no fake response")))
                    .map { DesktopWarpHttpReply(200, body = it) }
        }

        override suspend fun getReply(url: String, userAgent: String): Result<DesktopWarpHttpReply> {
            getCalls += url
            if (ackDelayMs > 0L) delay(ackDelayMs)
            return ackResponses.getOrNull(ackIndex++) ?: Result.failure(IOException("no fake acknowledgement"))
        }
    }
}
