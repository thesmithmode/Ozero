package ru.ozero.singboxfmt

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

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
        assertEquals("", canonical.utlsFingerprint)
        assertEquals("chrome", canonical.realityFingerprint)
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
