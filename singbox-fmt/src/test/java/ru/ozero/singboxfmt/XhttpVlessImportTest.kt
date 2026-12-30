package ru.ozero.singboxfmt

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFailsWith

class XhttpVlessImportTest {
    @Test
    fun `xhttp values survive import and canonicalization without interpreting extra`() {
        val extras = listOf(
            "" to "",
            "null" to "null",
            "%7B%22headers%22%3A%7B%22X-Test%22%3A%22%252F%22%7D%7D" to
                """{"headers":{"X-Test":"%2F"}}""",
            "%7Bbroken" to "{broken",
            "%7B%22unsupported%22%3Atrue%7D" to """{"unsupported":true}""",
        )
        for (transport in listOf("xhttp", "splithttp")) {
            for (mode in listOf("auto", "stream-one", "packet-up", "stream-up", "unknown")) {
                for ((encoded, expected) in extras) {
                    val bean = V2RayFmt.parseVLESS(
                        "vless://id@example.invalid:443?type=$transport&mode=$mode&host=front.invalid" +
                            "&path=%2Froute%3Fa%3D1%26b%3D2&extra=$encoded" +
                            "&security=reality&sni=sni.invalid&fp=firefox&pbk=key&sid=ab",
                    )
                    val copy = assertIs<CanonicalizationResult.Canonical>(BeanCanonicalizer.canonicalize(bean))
                        .bean as VLESSBean
                    assertEquals("splithttp", copy.type)
                    assertEquals(mode, copy.splithttpMode)
                    assertEquals(expected, copy.splithttpExtra)
                    assertEquals("front.invalid", copy.host)
                    assertEquals("/route?a=1&b=2", copy.path)
                    assertEquals("reality", copy.security)
                    assertEquals("sni.invalid", copy.sni)
                    assertEquals("firefox", copy.utlsFingerprint)
                    assertEquals("firefox", copy.realityFingerprint)
                    assertEquals("key", copy.realityPublicKey)
                    assertEquals("ab", copy.realityShortId)
                }
            }
        }
        val default = V2RayFmt.parseVLESS("vless://id@example.invalid?type=xhttp")
        assertEquals("auto", default.splithttpMode)
        assertEquals("", default.splithttpExtra)
        assertEquals("http", V2RayFmt.parseVLESS("vless://id@example.invalid?type=h2").type)
        val unknownFingerprint = V2RayFmt.parseVLESS(
            "vless://id@example.invalid?type=xhttp&security=reality&fp=future-fingerprint",
        )
        val canonical = assertIs<CanonicalizationResult.Canonical>(
            BeanCanonicalizer.canonicalize(unknownFingerprint),
        ).bean as VLESSBean
        assertEquals("future-fingerprint", canonical.utlsFingerprint)
        assertEquals("future-fingerprint", canonical.realityFingerprint)
    }

    @Test
    fun `ambiguous or unsupported xhttp query parameters are rejected`() {
        for (query in listOf(
            "type=xhttp&mode=auto&mode=packet-up",
            "type=xhttp&extra=%7B%7D&extra=null",
            "type=xhttp&xPaddingBytes=100",
            "type=xhttp&futureSetting=value",
            "type=xhttp&type=tcp",
            "type=tcp&network=xhttp",
            "type=xhttp&security=tls&security=none",
            "type=xhttp&sni=first&serverName=second",
        )) {
            assertFailsWith<IllegalArgumentException>(query) {
                V2RayFmt.parseVLESS("vless://id@example.invalid?$query")
            }
        }
        assertEquals("tcp", V2RayFmt.parseVLESS("vless://id@example.invalid?type=tcp&custom=value").type)
    }

    @Test
    fun `xhttp rejects conflicting reality and invalid certificate verification settings`() {
        for (query in listOf(
            "security=tls&pbk=key", "security=none&publicKey=key", "security=tls&sid=ab",
            "security=none&shortId=ab", "security=reality&allowInsecure=maybe",
            "security=tls&skip-cert-verify=unexpected", "security=tls&skip_cert_verify=",
        )) {
            assertFailsWith<IllegalArgumentException>(query) {
                V2RayFmt.parseVLESS("vless://id@example.invalid?type=xhttp&$query")
            }
        }
        for (value in listOf("true", "false", "1", "0", "yes", "no")) {
            val bean = V2RayFmt.parseVLESS("vless://id@example.invalid?type=xhttp&allowInsecure=$value")
            assertEquals(value in setOf("true", "1", "yes"), bean.allowInsecure)
        }
        val reality = V2RayFmt.parseVLESS("vless://id@example.invalid?type=xhttp&public_key=key&short_id=ab")
        assertEquals("reality", reality.security)
        assertEquals("ab", reality.realityShortId)
        val tcpReality = V2RayFmt.parseVLESS("vless://id@example.invalid?type=tcp&security=tls&pbk=key")
        assertEquals("reality", tcpReality.security)
        val tcpInsecure = V2RayFmt.parseVLESS("vless://id@example.invalid?type=tcp&allowInsecure=maybe")
        assertEquals(false, tcpInsecure.allowInsecure)
    }

    @Test
    fun `imported xhttp settings survive persistence round trip`() {
        val bean = V2RayFmt.parseVLESS(
            "vless://id@example.invalid?type=xhttp&mode=packet-up&host=front.invalid" +
                "&path=%2Fr%3Fx%3D1&extra=%7B%22headers%22%3A%7B%22X%22%3A%22y%22%7D%7D" +
                "&security=reality&sni=sni.invalid&fp=firefox&pbk=key&sid=ab",
        )
        val restored = KryoSerializer.deserialize<VLESSBean>(KryoSerializer.serialize(bean))
        assertEquals("splithttp", restored.type)
        assertEquals("packet-up", restored.splithttpMode)
        assertEquals("front.invalid", restored.host)
        assertEquals("/r?x=1", restored.path)
        assertEquals("""{"headers":{"X":"y"}}""", restored.splithttpExtra)
        assertEquals("reality", restored.security)
        assertEquals("sni.invalid", restored.sni)
        assertEquals("firefox", restored.realityFingerprint)
        assertEquals("key", restored.realityPublicKey)
        assertEquals("ab", restored.realityShortId)
    }
}
