package ru.ozero.desktop.engines.warp

import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopWarpGeneratorSafetyTest {
    @Test
    fun `only validated generator deliveries are acknowledged and start cooldown`() = runTest {
        val bodies = listOf(
            JSONObject().put("success", false).put("content", JSONObject().put("importText", config)).toString(),
            JSONObject().put("success", true).put("content", JSONObject().put("importText", "invalid")).toString(),
            delivery(config, "../unexpected"),
            delivery(config.replace("0.0.0.0/0, ::/0", "10.0.0.0/8"), "valid-id"),
        )
        for (body in bodies) {
            val transport = GeneratorTransport(listOf(DesktopWarpHttpReply(200, body = body)))
            val generator = DesktopWarpAutoConfig(transport = transport, nowMs = { 10_000L })
            assertTrue(generator.generateFromCyberportal(DesktopWarpGeneratorPreset.DEFAULT).isFailure)
            assertTrue(transport.acknowledgements.isEmpty())
            assertEquals(0L, generator.remainingCooldownMs())
        }
        val transport = GeneratorTransport(listOf(DesktopWarpHttpReply(200, body = delivery(config, ""))))
        val generator = DesktopWarpAutoConfig(transport = transport, nowMs = { 10_000L })
        assertTrue(generator.generateFromCyberportal(DesktopWarpGeneratorPreset.DEFAULT).isSuccess)
        assertEquals(listOf(DesktopWarpAutoConfig.CYBERPORTAL_API_URL + "?ack=1"), transport.acknowledgements)
        assertTrue(generator.remainingCooldownMs() > 0)
        assertTrue(generator.generateFromCyberportal(DesktopWarpGeneratorPreset.DEFAULT).isFailure)
        assertEquals(1, transport.requests)
    }

    @Test
    fun `retryable queue responses are bounded and ordinary errors never retry`() = runTest {
        val retry = DesktopWarpHttpReply(503, retryAfterSeconds = 1, body = """{"retry":true}""")
        val repeated = GeneratorTransport(List(3) { retry })
        val exhausted = DesktopWarpAutoConfig(transport = repeated)
            .generateFromCyberportal(DesktopWarpGeneratorPreset.DEFAULT)
        assertTrue(exhausted.isFailure)
        assertEquals(3, repeated.requests)
        assertTrue(repeated.acknowledgements.isEmpty())

        val failures = listOf(
            DesktopWarpHttpReply(503, body = """{"retry":false}"""),
            DesktopWarpHttpReply(500, body = """{"retry":true}"""),
            DesktopWarpHttpReply(200, body = "malformed"),
        )
        for (reply in failures) {
            val transport = GeneratorTransport(listOf(reply))
            val result = DesktopWarpAutoConfig(transport = transport)
                .generateFromCyberportal(DesktopWarpGeneratorPreset.DEFAULT)
            assertTrue(result.isFailure)
            assertEquals(1, transport.requests)
            assertTrue(transport.acknowledgements.isEmpty())
        }
    }

    @Test
    fun `acknowledgement failure never discards a validated generated profile`() = runTest {
        val transport = GeneratorTransport(listOf(DesktopWarpHttpReply(200, body = delivery(config, "id-1"))))
        val result = DesktopWarpAutoConfig(transport = transport)
            .generateFromCyberportal(DesktopWarpGeneratorPreset.DEFAULT)
        assertTrue(result.isSuccess)
        assertEquals(config, result.getOrThrow().rawIni)
        assertEquals(
            listOf(DesktopWarpAutoConfig.CYBERPORTAL_API_URL + "?ack=1&deliveryId=id-1"),
            transport.acknowledgements,
        )
        assertFalse(result.getOrThrow().toString().contains("PrivateKey"))
    }

    private class GeneratorTransport(
        private val replies: List<DesktopWarpHttpReply>,
    ) : DesktopWarpRegistrationTransport {
        var requests = 0
        val acknowledgements = mutableListOf<String>()

        override suspend fun postJson(url: String, body: String, userAgent: String): Result<String> =
            Result.failure(IOException("unexpected ordinary registration"))

        override suspend fun postJsonReply(
            url: String,
            body: String,
            userAgent: String,
            readTimeoutMs: Int,
        ): Result<DesktopWarpHttpReply> {
            assertEquals(DesktopWarpAutoConfig.CYBERPORTAL_API_URL, url)
            return Result.success(replies[requests++])
        }

        override suspend fun getReply(url: String, userAgent: String): Result<DesktopWarpHttpReply> {
            acknowledgements += url
            return Result.failure(IOException("synthetic acknowledgement failure"))
        }
    }

    private fun delivery(ini: String, id: String): String = JSONObject()
        .put("success", true)
        .put("deliveryId", id)
        .put("content", JSONObject().put("importText", ini))
        .toString()

    private val config = """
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
