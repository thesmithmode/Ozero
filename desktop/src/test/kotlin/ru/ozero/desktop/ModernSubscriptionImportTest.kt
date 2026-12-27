package ru.ozero.desktop

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.cachedAutomaticOutbound
import ru.ozero.desktop.engines.singbox.createDesktopSingboxAutomaticPlan
import ru.ozero.desktop.settings.DesktopSingboxShareImportException
import ru.ozero.desktop.settings.DesktopSingboxShareLinkImporter
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile

class ModernSubscriptionImportTest {
    @Test
    fun `manual import failures keep their localized error category`() {
        val categories = mapOf(
            "empty" to "empty",
            "unsupported" to "unsupported",
            "insecure_tls" to "unsupported",
            "invalid" to "parse",
            "too_large" to "parse",
            "too_many" to "parse",
        )
        for ((code, category) in categories) {
            val key = manualSingboxImportErrorKey(DesktopSingboxShareImportException(code, "failure"))
            assertEquals("singbox_manual_links_error_$category", key)
            assertNotEquals(key, DesktopStrings.get(key, "en"))
            assertNotEquals(key, DesktopStrings.get(key, "ru"))
        }
        assertEquals("singbox_manual_links_error_storage", manualSingboxImportErrorKey(IllegalStateException()))
    }

    @Test
    fun `desktop shares and automatic cached profiles preserve all modern protocols`() {
        val links = listOf(
            "hy2://secret@hy.example:443?sni=cert.example",
            "tuic://12345678-1234-1234-1234-123456789abc:secret@tuic.example:443?congestion_control=bbr",
            "anytls://secret@any.example:443?sni=cert.example",
        )
        val imported = DesktopSingboxShareLinkImporter.parse(links.joinToString("\n")).profiles
        assertEquals(3, imported.size)
        val profiles = imported.mapIndexed { i, item ->
            DesktopSubscriptionProfile("id-$i", item.name, item.profile.sourceJson)
        }
        val group = DesktopSubscriptionGroup(
            "group", "Source", "https://source.example/list", autoUpdate = false, userOrder = 0,
            serverCount = 3, profiles = profiles,
        )
        val plan = createDesktopSingboxAutomaticPlan(listOf(group), emptyList(), false)
        assertEquals(3, plan.candidateCount)
        val types = (0 until 3).map { cachedAutomaticOutbound(profiles[it], false).getString("type") }
        assertEquals(listOf("hysteria2", "tuic", "anytls"), types)
    }

    @Test
    fun `automatic candidate refuses insecure or unknown modern fields`() {
        val profile = DesktopSingboxShareLinkImporter.parse("anytls://secret@any.example:443").profiles.single()
        fun mutate(block: (JSONObject) -> Unit): DesktopSubscriptionProfile {
            val json = JSONObject(profile.profile.sourceJson)
            block(json.getJSONArray("outbounds").getJSONObject(0))
            return DesktopSubscriptionProfile("id", profile.name, json.toString())
        }
        assertThrows(IllegalArgumentException::class.java) {
            cachedAutomaticOutbound(mutate { it.getJSONObject("tls").put("insecure", true) }, false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            cachedAutomaticOutbound(mutate { it.put("unknown", "lost") }, false)
        }
    }
}
