package ru.ozero.singboxfmt

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class BeanCanonicalizerNormalizationMatrixTest {
    @Test
    fun `transport aliases and whitespace normalize to canonical values`() {
        val cases = listOf(
            "" to "tcp",
            "  RAW  " to "tcp",
            "WebSocket" to "ws",
            " h2 " to "http",
            "XHTTP" to "splithttp",
            "grpc" to "grpc",
        )

        cases.forEach { (input, expected) ->
            assertEquals(expected, normalizeSingboxTransport(input), "transport=$input")
        }
    }

    @Test
    fun `every supported fingerprint aliases and rejected values follow the canonical list`() {
        val supported = listOf(
            "chrome", "chrome_psk", "chrome_psk_shuffle", "chrome_padding_psk_shuffle",
            "chrome_pq", "chrome_pq_psk", "firefox", "edge", "safari", "360", "qq",
            "ios", "android", "random", "randomized",
        )
        supported.forEach { fingerprint ->
            assertEquals(fingerprint, normalizeSingboxUtlsFingerprint("  ${fingerprint.uppercase()}  "))
        }
        listOf("", "unknown", "Chrome-PSK", "chrome psk", "null").forEach { fingerprint ->
            assertEquals("", normalizeSingboxUtlsFingerprint(fingerprint), "fingerprint=$fingerprint")
        }
    }

    @Test
    fun `canonicalization copies the bean and normalizes its independent defaults`() {
        val original = VLESSBean().apply {
            type = " XHTTP "
            security = " TLS "
            headerType = " HTTP "
            packetEncoding = " XUDP "
            muxPacketEncoding = " NONE "
            utlsFingerprint = " FIREFOX "
            realityFingerprint = "unknown"
        }

        val canonical = assertIs<CanonicalizationResult.Canonical>(
            BeanCanonicalizer.canonicalizeOrError(original),
        ).bean as VLESSBean

        assertEquals("splithttp", canonical.type)
        assertEquals("tls", canonical.security)
        assertEquals("http", canonical.headerType)
        assertEquals("xudp", canonical.packetEncoding)
        assertEquals("none", canonical.muxPacketEncoding)
        assertEquals("firefox", canonical.utlsFingerprint)
        assertEquals("chrome", canonical.realityFingerprint)
        assertEquals(" XHTTP ", original.type)
        assertEquals(" TLS ", original.security)
        assertEquals("unknown", original.realityFingerprint)
    }

    @Test
    fun `non-standard bean canonicalization leaves it intact`() {
        val bean = ShadowsocksBean().apply { method = " CHACHA20 " }

        val canonical = assertIs<CanonicalizationResult.Canonical>(BeanCanonicalizer.canonicalize(bean)).bean

        assertEquals(" CHACHA20 ", (canonical as ShadowsocksBean).method)
        assertEquals(" CHACHA20 ", bean.method)
    }

    @Test
    fun `fingerprints retain unknown active xhttp values and normalize ordinary transports`() {
        for (transport in listOf("tcp", "xhttp")) {
            val bean = VLESSBean().apply {
                type = transport
                security = "reality"
                utlsFingerprint = "future-fingerprint"
                realityFingerprint = "future-fingerprint"
            }
            val canonical = assertIs<CanonicalizationResult.Canonical>(BeanCanonicalizer.canonicalize(bean))
                .bean as VLESSBean
            assertEquals(if (transport == "xhttp") "future-fingerprint" else "", canonical.utlsFingerprint)
            assertEquals(if (transport == "xhttp") "future-fingerprint" else "chrome", canonical.realityFingerprint)
        }
        val tls = VLESSBean().apply {
            type = "xhttp"
            security = "tls"
            utlsFingerprint = "future-fingerprint"
            realityFingerprint = "future-fingerprint"
        }
        val canonicalTls = assertIs<CanonicalizationResult.Canonical>(BeanCanonicalizer.canonicalize(tls))
            .bean as VLESSBean
        assertEquals("future-fingerprint", canonicalTls.utlsFingerprint)
        assertEquals("chrome", canonicalTls.realityFingerprint)
    }
}
