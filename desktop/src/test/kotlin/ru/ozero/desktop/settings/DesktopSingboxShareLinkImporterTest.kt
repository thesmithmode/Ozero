package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopSingboxShareLinkImporterTest {
    @Test
    fun `imports one supported VLESS link into a validated desktop SOCKS profile`() {
        val imported = DesktopSingboxShareLinkImporter.parse(vlessLink("edge.example", "Primary"))

        assertEquals(1, imported.size)
        assertEquals("Primary", imported.single().name)
        assertEquals("127.0.0.1", imported.single().profile.socksHost)
        assertEquals(10_818, imported.single().profile.socksPort)
        assertEquals(listOf("edge.example"), imported.single().profile.upstreamHosts)
    }

    @Test
    fun `imports multiple server links for explicit selection`() {
        val imported = DesktopSingboxShareLinkImporter.parse(
            listOf(vlessLink("one.example", "One"), vlessLink("two.example", "Two")).joinToString("\n"),
        )

        assertEquals(listOf("One", "Two"), imported.map { it.name })
        assertEquals(listOf("one.example", "two.example"), imported.map { it.profile.upstreamHosts.single() })
    }

    @Test
    fun `imports VLESS VMess Trojan and Shadowsocks links through the shared parser`() {
        val vmessJson = """
            {"add":"vmess.example","port":"443","id":"00000000-0000-4000-8000-000000000000",
             "aid":"0","scy":"auto","net":"tcp","tls":"tls","ps":"VMess"}
        """.trimIndent()
        val vmess = "vmess://" + java.util.Base64.getEncoder()
            .encodeToString(vmessJson.toByteArray(Charsets.UTF_8))
        val links = listOf(
            vlessLink("vless.example", "VLESS"),
            vmess,
            "trojan://p@trojan.example:443#Trojan",
            "ss://YWVzLTI1Ni1nYzp4@ss.example:443#Shadowsocks",
        ).joinToString("\n")

        val imported = DesktopSingboxShareLinkImporter.parse(links)

        assertEquals(listOf("VLESS", "VMess", "Trojan", "Shadowsocks"), imported.map { it.name })
        assertEquals(
            listOf("vless.example", "vmess.example", "trojan.example", "ss.example"),
            imported.map { it.profile.upstreamHosts.single() },
        )
    }

    @Test
    fun `accepts a base64 bundle using the existing share link parser`() {
        val raw = listOf(vlessLink("one.example", "One"), vlessLink("two.example", "Two")).joinToString("\n")
        val bundle = java.util.Base64.getEncoder().encodeToString(raw.toByteArray(Charsets.UTF_8))

        assertEquals(2, DesktopSingboxShareLinkImporter.parse(bundle).size)
    }

    @Test
    fun `rejects empty and unsupported text with safe messages`() {
        val empty = assertThrows(DesktopSingboxShareImportException::class.java) {
            DesktopSingboxShareLinkImporter.parse(" \n ")
        }
        val unsupported = assertThrows(DesktopSingboxShareImportException::class.java) {
            DesktopSingboxShareLinkImporter.parse("not-a-share-link")
        }

        assertEquals("empty", empty.errorCode)
        assertEquals("unsupported", unsupported.errorCode)
        assertFalse(unsupported.message.orEmpty().contains("not-a-share-link"))
    }

    @Test
    fun `rejects input exceeding the byte limit before parsing`() {
        val tooLarge = assertThrows(DesktopSingboxShareImportException::class.java) {
            DesktopSingboxShareLinkImporter.parse("x".repeat(256 * 1024 + 1))
        }

        assertEquals("too_large", tooLarge.errorCode)
    }

    @Test
    fun `rejects an oversized server list instead of silently truncating it`() {
        val links = (0..50).joinToString("\n") { index ->
            vlessLink("node$index.example", "Node$index")
        }

        val tooMany = assertThrows(DesktopSingboxShareImportException::class.java) {
            DesktopSingboxShareLinkImporter.parse(links)
        }

        assertEquals("too_many", tooMany.errorCode)
        assertTrue(tooMany.message.orEmpty().contains("50"))
    }

    private fun vlessLink(host: String, name: String): String =
        "vless://00000000-0000-4000-8000-000000000000@$host:443?" +
            "encryption=none&security=tls&sni=$host#$name"
}
