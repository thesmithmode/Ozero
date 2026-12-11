package ru.ozero.singboxsubscription.parser

import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.VLESSBean
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Base64BundleParserUrlSafeCoverageTest {

    private val link = "vless://id@node.example:443?type=tcp"

    @Test
    fun `URL safe alphabet selects URL safe decoder and ignores comment content`() {
        val encoded = Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString("$link\n# 🌀".toByteArray())

        assertTrue(encoded.any { it == '-' || it == '_' })
        val parsed = Base64BundleParser.parse(encoded)

        assertEquals(1, parsed.size)
        assertEquals("node.example", (parsed.single() as VLESSBean).serverAddress)
    }

    @Test
    fun `URL safe decode failure falls back to MIME decoder`() {
        val standardEncoded = Base64.getEncoder()
            .encodeToString("$link\n# 🌀".toByteArray())
        // The underscore makes URL-safe decoding the first attempt; the noise after padding makes it fail.
        // MIME decoding ignores both characters and still sees the complete, valid standard Base64 payload.
        val withIgnoredMimeCharacters = "$standardEncoded!_"

        assertTrue(withIgnoredMimeCharacters.endsWith("!_"))
        val parsed = Base64BundleParser.parse(withIgnoredMimeCharacters)

        assertEquals(1, parsed.size)
        assertEquals("node.example", (parsed.single() as VLESSBean).serverAddress)
    }
}
