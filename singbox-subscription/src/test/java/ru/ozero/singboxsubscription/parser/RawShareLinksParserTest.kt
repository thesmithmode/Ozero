package ru.ozero.singboxsubscription.parser

import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.VLESSBean
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RawShareLinksParserTest {

    private val sampleVless =
        "vless://12345678-1234-1234-1234-123456789abc@proxy.example.com:443" +
            "?type=tcp&security=none#Test+Server"

    @Test
    fun `subscription strips one leading BOM including inside base64`() {
        val input = "\uFEFFhy2://secret@hy.example:443#A\nhy2://secret@hy.example:443#B\uFEFF"
        val encoded = java.util.Base64.getEncoder().encodeToString(input.toByteArray(Charsets.UTF_8))
        assertEquals(listOf("A", "B\uFEFF"), RawShareLinksParser.parse(input).map { it.name })
        assertEquals(listOf("A", "B\uFEFF"), RawShareLinksParser.parseSubscription(input).map { it.name })
        assertEquals(listOf("A", "B\uFEFF"), Base64BundleParser.parse(encoded).map { it.name })
        assertEquals(listOf("B\uFEFF"), RawShareLinksParser.parseSubscription("\uFEFF$input").map { it.name })
    }

    @Test
    fun `should return empty list for empty input`() {
        val result = RawShareLinksParser.parse("")
        assertTrue(result.isEmpty())
    }

    @Test
    fun `should return empty list for blank lines only`() {
        val result = RawShareLinksParser.parse("   \n\n   \n")
        assertTrue(result.isEmpty())
    }

    @Test
    fun `should skip comment lines starting with hash`() {
        val text = "# This is a comment\n$sampleVless"
        val result = RawShareLinksParser.parse(text)
        assertEquals(1, result.size)
    }

    @Test
    fun `should parse single valid vless uri`() {
        val result = RawShareLinksParser.parse(sampleVless)
        assertEquals(1, result.size)
    }

    @Test
    fun `should parse multiple valid vless uris`() {
        val vless1 = "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@server1.example.com:443" +
            "?type=tcp&security=none#Server1"
        val vless2 = "vless://bbbbbbbb-2222-2222-2222-bbbbbbbbbbbb@server2.example.com:8443" +
            "?type=tcp&security=none#Server2"
        val text = "$vless1\n$vless2"

        val result = RawShareLinksParser.parse(text)
        assertEquals(2, result.size)
    }

    @Test
    fun `should skip unknown scheme lines silently`() {
        val text = "shadowsocks://unknown@host:1080\n$sampleVless"
        val result = RawShareLinksParser.parse(text)
        assertEquals(1, result.size)
    }

    @Test
    fun `should skip malformed vless uri without throwing`() {
        val text = "vless://not-a-valid-uri-#@@@\n$sampleVless"
        val result = RawShareLinksParser.parse(text)
        assertTrue(result.isNotEmpty())
    }

    @Test
    fun `should trim whitespace from each line`() {
        val text = "  $sampleVless  "
        val result = RawShareLinksParser.parse(text)
        assertEquals(1, result.size)
    }

    @Test
    fun `should handle mixed valid and invalid lines`() {
        val text = buildString {
            appendLine("# comment")
            appendLine("")
            appendLine("vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@s1.example.com:443?type=tcp#S1")
            appendLine("not-a-link")
            appendLine("vless://bbbbbbbb-2222-2222-2222-bbbbbbbbbbbb@s2.example.com:443?type=tcp#S2")
        }

        val result = RawShareLinksParser.parse(text)
        assertEquals(2, result.size)
    }

    @Test
    fun `should parse space-separated links on the same line`() {
        val vless1 = "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@s1.example.com:443?type=tcp#S1"
        val vless2 = "vless://bbbbbbbb-2222-2222-2222-bbbbbbbbbbbb@s2.example.com:443?type=tcp#S2"
        val vless3 = "vless://cccccccc-3333-3333-3333-cccccccccccc@s3.example.com:443?type=tcp#S3"
        val text = "$vless1 $vless2\n$vless3"

        val result = RawShareLinksParser.parse(text)
        assertEquals(3, result.size)
    }

    @Test
    fun `should preserve unescaped spaces in share link names`() {
        val vless = "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@s1.example.com:443" +
            "?type=tcp&security=none#Aetris Netherlands 01"
        val trojan = "trojan://secret@trojan.example.com:443?security=tls#Trojan City Node"
        val text = "$vless\n$trojan"

        val result = RawShareLinksParser.parse(text)

        assertEquals(2, result.size)
        assertEquals("Aetris Netherlands 01", result[0].name)
        assertEquals("Trojan City Node", result[1].name)
    }

    @Test
    fun `should split adjacent share links without cutting fragment words`() {
        val vless1 = "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@s1.example.com:443" +
            "?type=tcp&security=none#First Node"
        val vless2 = "vless://bbbbbbbb-2222-2222-2222-bbbbbbbbbbbb@s2.example.com:443" +
            "?type=tcp&security=none#Second Node"

        val result = RawShareLinksParser.parse("$vless1 $vless2")

        assertEquals(2, result.size)
        assertEquals("First Node", result[0].name)
        assertEquals("Second Node", result[1].name)
    }

    @Test
    fun `should stop bare share link before trailing label`() {
        val text = "vless://12345678-1234-1234-1234-123456789abc@proxy.example.com:443 backup"

        val result = RawShareLinksParser.parse(text)

        assertEquals(1, result.size)
        val bean = result.first() as VLESSBean
        assertEquals("proxy.example.com", bean.serverAddress)
        assertEquals(443, bean.serverPort)
    }

    @Test
    fun `should extract server address from parsed vless bean`() {
        val result = RawShareLinksParser.parse(sampleVless)
        val bean = result.first() as VLESSBean
        assertEquals("proxy.example.com", bean.serverAddress)
    }
}
