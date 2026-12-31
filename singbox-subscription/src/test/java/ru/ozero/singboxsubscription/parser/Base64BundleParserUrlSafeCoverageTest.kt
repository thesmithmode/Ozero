package ru.ozero.singboxsubscription.parser

import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.VLESSBean
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Base64BundleParserUrlSafeCoverageTest {

    private val link = "vless://id@node.example:443?type=tcp"

    @Test
    fun `BOM outside and inside both base64 alphabets preserves decoded profiles`() {
        listOf("x~" to '-', "xy\u083f" to '_').forEach { (name, alphabetCharacter) ->
            val link = "hy2://secret@hy.example:443#$name"
            val urlEncoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(link.toByteArray(Charsets.UTF_8))
            assertTrue(alphabetCharacter in urlEncoded)
            listOf(Base64.getEncoder(), Base64.getUrlEncoder()).forEach { encoder ->
                assertBomCombinations(encoder, link, name)
            }
        }
    }

    private fun assertBomCombinations(encoder: Base64.Encoder, link: String, name: String) {
        val encoded = encoder.withoutPadding().encodeToString(link.toByteArray(Charsets.UTF_8))
        val withInnerBom = encoder.withoutPadding()
            .encodeToString("\uFEFF$link".toByteArray(Charsets.UTF_8))
        listOf(encoded, withInnerBom).forEach { payload ->
            listOf("\uFEFF", " \t\uFEFF", "\uFEFF \t").forEach { prefix ->
                assertEquals(name, Base64BundleParser.parse(prefix + payload).single().name)
            }
        }
    }

    @Test
    fun `multiple external BOMs do not get stripped from URL safe bundles`() {
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("hy2://secret@hy.example:443#x~".toByteArray(Charsets.UTF_8))
        assertTrue('-' in encoded)
        assertTrue(Base64BundleParser.parse("\uFEFF\uFEFF$encoded").isEmpty())
    }

    @Test
    fun `wrapped URL safe bundles retain hyphen and underscore characters`() {
        listOf("x~" to '-', "xy\u083f" to '_').forEach { (name, alphabetCharacter) ->
            val encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("hy2://secret@hy.example:443#$name".toByteArray(Charsets.UTF_8))
            assertTrue(alphabetCharacter in encoded)
            val wrapped = encoded.take(8) + "\r\n" + encoded.drop(8)
            assertEquals(name, Base64BundleParser.parse(wrapped).single().name)
        }
    }

    @Test
    fun `ASCII whitespace inside both base64 alphabets preserves decoded profiles`() {
        val name = "x~"
        val bytes = "hy2://secret@hy.example:443#$name".toByteArray(Charsets.UTF_8)
        listOf(Base64.getEncoder(), Base64.getUrlEncoder()).forEach { encoder ->
            val encoded = encoder.withoutPadding().encodeToString(bytes)
            listOf(" ", "\t", "\r\n ", "\r\n\t", "\u000b", "\u000c").forEach { whitespace ->
                val wrapped = encoded.take(8) + whitespace + encoded.drop(8)
                assertEquals(name, Base64BundleParser.parse(wrapped).single().name)
            }
        }
    }

    @Test
    fun `invalid URL safe bundles never fall back to MIME and lose alphabet characters`() {
        listOf("x~", "xy\u083f").forEach { name ->
            val encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("hy2://secret@hy.example:443#$name".toByteArray(Charsets.UTF_8))
            assertTrue(Base64BundleParser.parse(encoded.take(8) + "!" + encoded.drop(8)).isEmpty())
        }
    }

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
