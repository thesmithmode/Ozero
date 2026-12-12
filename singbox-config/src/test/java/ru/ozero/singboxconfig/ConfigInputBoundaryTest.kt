package ru.ozero.singboxconfig

import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.BeanBlobSchema
import ru.ozero.singboxfmt.DecodedCandidate
import ru.ozero.singboxfmt.VLESSBean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

class ConfigInputBoundaryTest {
    private fun profile() = VLESSBean().apply {
        serverAddress = "edge.example"
        uuid = "00000000-0000-0000-0000-000000000001"
    }

    private fun outbound(bean: AbstractBean) = JSONObject(
        ConfigBuilder.buildSingboxConfigFromCanonical(ConfigBuilder.CanonicalBean(bean)),
    ).getJSONArray("outbounds").getJSONObject(0)

    @Test
    fun `invalid endpoints do not displace local DNS or leave gaps before valid literals`() {
        val invalid = listOf(
            " ", "https:///path", "https://under_score.example", "relative/path://host", "1..2.3",
            "1.2.3.999999999999", "2001:DB8::12345", "1:2:3:4:5:6:7:8::", "fe80::a%2",
            "ABCD:EF01:2", "2001:db8::G", "2001:db8::1.2.3.4:192.0.2.300",
        )
        fun dns(values: List<String>) = JSONObject(
            ConfigBuilder.buildSingboxConfig(profile(), dnsServers = values),
        ).getJSONObject("dns")
        val local = dns(invalid)
        assertEquals("dns-local", local.getString("final"))
        assertEquals(1, local.getJSONArray("servers").length())

        val valid = listOf("ABCD:EF01:2:3:4:5:6:7", "::FFFF:192.0.2.1")
        val mixed = dns(invalid + valid)
        assertEquals("dns-0", mixed.getString("final"))
        val servers = mixed.getJSONArray("servers")
        assertEquals(3, servers.length())
        valid.forEachIndexed { index, address ->
            val server = servers.getJSONObject(index + 1)
            assertEquals(address, server.getString("server"))
            assertFalse(server.has("domain_resolver"))
        }
    }

    @Test
    fun `malformed SNI labels fall back to the server and valid label boundaries survive`() {
        val invalid = listOf(
            "a".repeat(254), "a".repeat(64) + ".example", "a..example",
            "-bad.example", "bad-.example", "bad_name.example", "[2001:db8::1]",
        )
        for (candidate in invalid + "a".repeat(63)) {
            val tls = outbound(
                profile().apply {
                    security = "tls"
                    host = candidate
                },
            ).getJSONObject("tls")
            assertEquals(if (candidate in invalid) "edge.example" else candidate, tls.getString("server_name"))
        }
    }

    @Test
    fun `reality short ids accept mixed case hex and reject characters around the allowed ranges`() {
        val bean = profile().apply {
            security = "reality"
            realityPublicKey = "A".repeat(43)
            realityFingerprint = ""
            realityShortId = "09afAF"
            serverAddress = "[2001:db8::a]"
            sni = "edge.example"
        }
        val tls = outbound(bean).getJSONObject("tls")
        assertEquals("chrome", tls.getJSONObject("utls").getString("fingerprint"))
        assertEquals("09afAF", tls.getJSONObject("reality").getString("short_id"))
        for (invalid in listOf("/0", ":0", "@0", "G0", "g0", "`0")) {
            bean.realityShortId = invalid
            assertEquals(
                BeanSupportDecision.Unsupported(BeanSupportError.INVALID_REALITY_SHORT_ID),
                ConfigBuilder.supportDecision(bean),
            )
        }
        bean.realityShortId = ""
        bean.realityPublicKey = "not valid!"
        assertEquals(
            BeanSupportDecision.Unsupported(BeanSupportError.INVALID_REALITY_PUBLIC_KEY),
            ConfigBuilder.supportDecision(bean),
        )
    }

    @Test
    fun `unsupported features reject a profile before outbound generation`() {
        val ech = BeanSupportDecision.Unsupported(BeanSupportError.UNSUPPORTED_ECH)
        assertEquals(ech, ConfigBuilder.supportDecision(profile().apply { echEnabled = true }))
        assertEquals(ech, ConfigBuilder.supportDecision(profile().apply { echConfig = "config" }))
        for (mode in listOf("none", "aes-128-gcm")) {
            val bean = profile().apply {
                type = "quic"
                quicSecurity = mode
            }
            assertEquals(
                BeanSupportDecision.Unsupported(BeanSupportError.UNSUPPORTED_TRANSPORT),
                ConfigBuilder.supportDecision(bean),
            )
        }
        val unknown = object : AbstractBean() {}.apply { serverAddress = "edge.example" }
        assertEquals(
            BeanSupportDecision.Unsupported(BeanSupportError.UNSUPPORTED_BEAN_TYPE),
            ConfigBuilder.supportDecisionCanonical(ConfigBuilder.CanonicalBean(unknown)),
        )
    }

    @Test
    fun `empty optional fields and explicit none omit transport tls encoding and flow`() {
        val result = outbound(
            profile().apply {
                type = ""
                security = ""
                packetEncoding = ""
                flow = " NONE "
            },
        )
        for (key in listOf("transport", "tls", "packet_encoding", "flow")) {
            assertFalse(result.has(key), key)
        }
    }

    @Test
    fun `chain and probe reject the first value past their limits`() {
        val beans = List(50) { profile() }
        val chain = JSONObject(ConfigBuilder.buildAutoChainConfig(beans, 1080))
        assertEquals(50, chain.getJSONArray("outbounds").getJSONObject(0).getJSONArray("outbounds").length())
        assertFailsWith<IllegalArgumentException> { ConfigBuilder.buildAutoChainConfig(beans + profile(), 1080) }
        for (port in listOf(0, 65536)) {
            assertFailsWith<IllegalArgumentException> {
                ConfigBuilder.buildProbeConfig(listOf(ConfigBuilder.ProbeTarget(profile(), port)))
            }
        }
    }

    @Test
    fun `recovery distinguishes empty input from unknown protocol and malformed generated JSON`() {
        val invalid = profile().apply {
            type = "grpc"
            grpcServiceName = "{invalid"
        }
        val candidate = DecodedCandidate(BeanBlobSchema.CURRENT_RAW_V2, invalid, 12, 12)
        fun failure(candidates: List<DecodedCandidate>, id: Int) =
            assertIs<RecoveryResult.Failure>(PersistedProfileRecovery.recoverCandidates(candidates, id))
        assertEquals(RecoveryFailureCategory.DECODE_FAILED, failure(emptyList(), -1).category)
        val mismatch = failure(listOf(candidate), -1)
        assertEquals(RecoveryFailureCategory.PROTOCOL_MISMATCH, mismatch.category)
        assertEquals(listOf(candidate.schema), mismatch.detectedSchemas)
        assertEquals(RecoveryFailureCategory.CONFIG_GENERATION_FAILED, failure(listOf(candidate), 0).category)
    }
}
