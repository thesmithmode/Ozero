package ru.ozero.desktop.settings

import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopShareImportSafetyRoundTripTest {
    private fun link(host: String, insecure: Boolean = false): String =
        "vless://00000000-0000-4000-8000-000000000000@$host:443?" +
            "encryption=none&security=tls&sni=$host" +
            (if (insecure) "&allowInsecure=1" else "") + "#Server"

    @Test
    fun `one insecure link rejects the entire raw or encoded bundle`() {
        val raw = listOf(link("first.example"), link("second.example", true)).joinToString("\n")
        val encoded = Base64.getEncoder().encodeToString(raw.toByteArray(Charsets.UTF_8))
        listOf(raw, encoded).forEach { input ->
            val failure = assertThrows(DesktopSingboxShareImportException::class.java) {
                DesktopSingboxShareLinkImporter.parse(input)
            }
            assertEquals("insecure_tls", failure.errorCode)
            assertFalse(failure.message.orEmpty().contains("second.example"))
        }
    }

    @Test
    fun `encoded bundle preserves server order and independent endpoints`() {
        val raw = listOf(link("second.example"), link("first.example")).joinToString("\n")
        val encoded = Base64.getEncoder().encodeToString(raw.toByteArray(Charsets.UTF_8))
        val profiles = DesktopSingboxShareLinkImporter.parse(encoded).profiles
        assertEquals(listOf("second.example", "first.example"), profiles.map { it.profile.upstreamHosts.single() })
    }
}
