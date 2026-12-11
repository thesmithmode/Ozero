package ru.ozero.singboxfmt

import com.esotericsoftware.kryo.KryoException
import java.util.Base64
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CoverageRegressionMatrixTest {
    @Test
    fun `credential validation accepts each protocol only with its required values`() {
        val cases = listOf(
            VLESSBean().apply { uuid = "" } to false,
            VLESSBean().apply { uuid = "id" } to true,
            VMessBean().apply { uuid = " " } to false,
            VMessBean().apply { uuid = "id" } to true,
            TrojanBean().apply { password = "" } to false,
            TrojanBean().apply { password = "secret" } to true,
            ShadowsocksBean().apply {
                method = ""
                password = "secret"
            } to false,
            ShadowsocksBean().apply {
                method = "aes-128-gcm"
                password = ""
            } to false,
            ShadowsocksBean().apply {
                method = "aes-128-gcm"
                password = "secret"
            } to true,
            OtherBean() to true,
        )

        cases.forEach { (bean, expected) ->
            assertEquals(expected, bean.hasRequiredOutboundCredentials(), bean.protocolLabel())
        }
    }

    @Test
    fun `unknown protocol label handles named and anonymous extension beans`() {
        assertEquals("OtherBean", OtherBean().protocolLabel())
        assertEquals("UNKNOWN", object : AbstractBean() {}.protocolLabel())
    }

    @Test
    fun `canonical defaults normalize blank fields and invalid fingerprints`() {
        val bean = VLESSBean().apply {
            type = "   "
            security = "   "
            headerType = ""
            packetEncoding = "  "
            muxPacketEncoding = "\t"
            utlsFingerprint = "not-supported"
            realityFingerprint = "not-supported"
        }

        val canonical = BeanCanonicalizer.canonicalizeOrError(bean) as CanonicalizationResult.Canonical
        val result = canonical.bean as VLESSBean

        assertEquals("tcp", result.type)
        assertEquals("none", result.security)
        assertEquals("none", result.headerType)
        assertEquals("none", result.packetEncoding)
        assertEquals("none", result.muxPacketEncoding)
        assertEquals("", result.utlsFingerprint)
        assertEquals("chrome", result.realityFingerprint)
        assertEquals("   ", bean.type)
    }

    @Test
    fun `vmess insecure json accepts booleans numbers known strings and ignores invalid aliases`() {
        val cases = listOf(
            "true" to true,
            "false" to false,
            "1" to true,
            "0" to false,
            "-1" to true,
            "\"yes\"" to true,
            "\"NO\"" to false,
            "\"maybe\"" to false,
            "null" to false,
            "{}" to false,
        )

        cases.forEach { (rawValue, expected) ->
            assertEquals(expected, parseVmessInsecure("\"allowInsecure\":$rawValue"), rawValue)
        }
        assertEquals(
            true,
            parseVmessInsecure("\"allowInsecure\":true,\"skip-cert-verify\":\"maybe\""),
        )
        assertEquals(
            false,
            parseVmessInsecure("\"allowInsecure\":true,\"skip-cert-verify\":false"),
        )
    }

    @Test
    fun `query aliases skip blank values and valid URI parser fields take precedence`() {
        val parsed = UriCompat.parse("vless://user@example.com:443?type=&network=ws")
        assertEquals("ws", parsed.firstQueryParameter("type", "network"))
        assertNull(parsed.firstQueryParameter("missing", "blank"))

        val standardUri = UriCompat.parse("vless://user@example.com:443")
        assertEquals("user", standardUri.userInfo)
        assertEquals("example.com", standardUri.host)
        assertEquals(443, standardUri.port)
    }

    @Test
    fun `serializer rejects unsupported protocol and corrupted version headers`() {
        assertFailsWith<KryoException> { KryoSerializer.serialize(OtherBean()) }

        val valid = KryoSerializer.serialize(VLESSBean().apply { uuid = "id" })
        val unsupportedVersion = valid.copyOf().apply { this[4] = 2 }
        val mismatchedProtocol = valid.copyOf().apply { this[5] = 1 }

        assertNull(KryoSerializer.decodeCandidates(unsupportedVersion).singleOrNull())
        assertNull(KryoSerializer.decodeCandidates(mismatchedProtocol).singleOrNull())
    }

    private fun parseVmessInsecure(fields: String): Boolean {
        val json = "{\"add\":\"server.example\",\"id\":\"id\",$fields}"
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
        return VMessFmt.parse("vmess://$payload").allowInsecure
    }

    private class OtherBean : AbstractBean()
}
