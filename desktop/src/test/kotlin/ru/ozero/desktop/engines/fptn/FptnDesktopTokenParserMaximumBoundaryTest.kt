package ru.ozero.desktop.engines.fptn

import java.nio.charset.StandardCharsets
import java.util.Base64
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FptnDesktopTokenParserMaximumBoundaryTest {
    @Test
    fun `accepts a raw token exactly at the encoded character limit`() {
        val json = """{"username":"u","password":"p","servers":[{"name":"n","host":"h","port":443}]}"""
        val compactToken = "fptn:" + Base64.getEncoder().encodeToString(json.toByteArray(StandardCharsets.UTF_8))
        val token = compactToken + " ".repeat(MAX_ENCODED_CHARS - compactToken.length)

        assertTrue(token.length == MAX_ENCODED_CHARS)
        assertTrue(FptnDesktopTokenParser.parse(token) is FptnTokenParseResult.Parsed)
    }

    @Test
    fun `accepts decoded JSON exactly at the one mebibyte bound`() {
        val prefix = "{\"username\":\"u\",\"password\":\"p\",\"servers\":[{\"name\":\"n\"," +
            "\"host\":\"h\",\"port\":443}],\"padding\":\""
        val suffix = "\"}"
        val paddingLength = MAX_DECOMPRESSED_BYTES - prefix.toByteArray(StandardCharsets.UTF_8).size - suffix.length
        val json = prefix + "x".repeat(paddingLength) + suffix
        val token = "fptn:" + Base64.getEncoder().encodeToString(json.toByteArray(StandardCharsets.UTF_8))

        assertTrue(json.toByteArray(StandardCharsets.UTF_8).size == MAX_DECOMPRESSED_BYTES)
        assertTrue(FptnDesktopTokenParser.parse(token) is FptnTokenParseResult.Parsed)
    }

    private companion object {
        const val MAX_ENCODED_CHARS = 2 * 1024 * 1024
        const val MAX_DECOMPRESSED_BYTES = 1024 * 1024
    }
}
