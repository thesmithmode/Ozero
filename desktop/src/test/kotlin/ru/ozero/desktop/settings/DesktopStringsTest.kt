package ru.ozero.desktop.settings

import java.util.Locale
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import ru.ozero.app.ui.components.TrafficTimeframe

class DesktopStringsTest {
    @Test
    fun `strict translation lookup rejects a missing locale instead of returning the default text`() {
        val key = "desktop_warp_linux_dns_prerequisite"
        assertTrue(DesktopStrings.has(key))
        assertThrows<IllegalStateException> { DesktopStrings.getExact(key, "zz") }
    }

    @Test
    fun `routing group labels exist in each language and format priority`() {
        val keys = setOf(
            "routing_groups_heading", "routing_groups_add", "routing_groups_priority", "routing_groups_unsupported",
            "routing_group_editor_title", "routing_group_name", "routing_group_action", "routing_group_edit",
        )
        val qualifiers = mapOf(
            "ru" to "values", "en" to "values-en", "zh-CN" to "values-zh-rCN", "es" to "values-es",
            "ar" to "values-ar", "fr" to "values-fr", "hi" to "values-hi", "pt" to "values-pt",
            "de" to "values-de", "ja" to "values-ja",
        )
        qualifiers.forEach { (language, qualifier) ->
            val resource = requireNotNull(
                javaClass.classLoader.getResourceAsStream(
                    "ozero-android-strings/$qualifier/strings_routing_groups.xml",
                ),
            )
            val translations = resource.use { DesktopStrings.parse(it.readBytes().decodeToString()) }
            assertEquals(keys, translations.keys, language)
            translations.forEach { (key, value) ->
                assertTrue(value.isNotBlank(), "$language: $key")
                assertEquals(value, DesktopStrings.get(key, language), "$language: $key")
            }
            assertTrue(translations.getValue("routing_groups_priority").contains("%1\$d"), language)
            assertEquals(
                String.format(Locale.forLanguageTag(language), translations.getValue("routing_groups_priority"), 17),
                DesktopStrings.get("routing_groups_priority", language, 17),
                language,
            )
        }
        assertEquals("Rule groups", DesktopStrings.get("routing_groups_heading", "en"))
        assertEquals("Группы правил", DesktopStrings.get("routing_groups_heading", "ru"))
        assertEquals("Редактировать", DesktopStrings.get("routing_group_edit", "ru"))
        assertEquals("Edit", DesktopStrings.get("routing_group_edit", "en"))
    }

    @Test
    fun `bundled Android resources resolve per language with Russian default fallback`() {
        assertEquals("Подключение", DesktopStrings.get("settings_section_connection", "ru"))
        assertEquals("Connection", DesktopStrings.get("settings_section_connection", "en"))
        assertEquals("Verbindung", DesktopStrings.get("settings_section_connection", "de"))
        assertEquals("Kill switch", DesktopStrings.get("settings_killswitch_title", "en"))
        // values-ru overrides the English default of the gfVPN resource file, like Android does.
        assertEquals(
            "VPN с автоматическим или ручным выбором режима подключения. IPv6 и режим прокси недоступны.",
            DesktopStrings.get("gfvpn_summary", "ru"),
        )
        assertEquals(
            "VPN with automatic or manual connection selection. IPv6 and proxy-only mode are unavailable.",
            DesktopStrings.get("gfvpn_summary", "en"),
        )
        assertEquals(
            "P2P network: your IP may relay others' traffic.",
            DesktopStrings.get("urnetwork_consent_short", "en"),
        )
        assertEquals("Активный движок: WARP", DesktopStrings.get("main_active_engine", "ru", "WARP"))
        assertTrue(DesktopStrings.has("settings_language_title"))
        assertFalse(DesktopStrings.has("desktop_missing_resource"))
        val missing = assertThrows<IllegalStateException> { DesktopStrings.get("desktop_missing_resource", "ru") }
        assertEquals("Android string resource is missing: desktop_missing_resource", missing.message)
    }

    @Test
    fun `desktop Opera summary does not promise a single DoH provider`() {
        DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).forEach { language ->
            val summary = desktopOperaSummary(language)
            assertTrue("DoH" in summary, language)
            assertFalse("Cloudflare" in summary, language)
            assertTrue("Cloudflare" in DesktopStrings.get("settings_opera_summary", language), language)
        }
    }

    @Test
    fun `every supported language has its own name and the language title`() {
        DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).forEach { tag ->
            assertTrue(DesktopStrings.get("settings_language_title", tag).isNotBlank(), tag)
            assertTrue(DesktopStrings.get(desktopLanguageLabelKey(tag), tag).isNotBlank(), tag)
        }
        assertEquals("中文 (简体)", DesktopStrings.get(desktopLanguageLabelKey("zh-CN"), "zh-CN"))
        assertEquals("Indonesia", DesktopStrings.get(desktopLanguageLabelKey("id"), "id"))
        assertEquals("Системный", DesktopStrings.get(desktopLanguageLabelKey(null), "ru"))
    }

    @Test
    fun `home and settings use localized desktop labels`() {
        val keys = listOf(
            "desktop_proxy_unavailable",
            "desktop_settings_separate",
            "desktop_traffic_unavailable",
            "desktop_engine_settings",
            "desktop_open_engine_settings",
            "desktop_ip_unknown",
            "desktop_error_message",
            "desktop_details",
            "desktop_hide",
            "desktop_cancel_connect",
            "desktop_stop_byedpi",
            "desktop_removed_engine",
            "desktop_gfvpn_notice",
            "desktop_gfvpn_unavailable",
            "desktop_gfvpn_catalog_notice",
        )
        val cyrillic = Regex("[А-Яа-яЁё]")
        for (key in keys) {
            val russian = DesktopStrings.get(key, "ru")
            for (tag in DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty)) {
                val value = DesktopStrings.get(key, tag)
                assertTrue(value.isNotBlank(), "$key: $tag")
                if (tag != "ru") {
                    assertFalse(cyrillic.containsMatchIn(value), "$key: $tag")
                    assertFalse(value == russian, "$key: $tag")
                }
            }
        }
        assertTrue(DesktopStrings.get("desktop_proxy_unavailable", "en").contains("Only TUN mode"))
        assertEquals("Engine settings", DesktopStrings.get("desktop_engine_settings", "en"))
        assertEquals("Uptime: 00:00", DesktopStrings.get("stats_uptime", "en", "00:00"))
        assertEquals("1m", DesktopStrings.get(TrafficTimeframe.M1.labelKey, "en"))
        assertEquals("Auto", DesktopStrings.get("engine_chip_auto", "en"))
        assertTrue(DesktopStrings.get("routing_region_default_effect", "ru").contains("через VPN"))
        assertTrue(
            DesktopStrings.get("routing_region_default_effect", "en").contains("Other traffic uses the VPN"),
        )
        assertTrue(DesktopStrings.get("routing_region_windows_effect", "ru").contains("Direct недоступен"))
        assertTrue(DesktopStrings.get("routing_region_windows_effect", "en").contains("Direct is unavailable"))
    }

    @Test
    fun `stored preference and system locale resolve like Android LocaleApplier`() {
        assertEquals("ru", DesktopStrings.resolveTag(null, Locale.ROOT))
        assertEquals("ru", DesktopStrings.resolveTag("und", Locale.US))
        assertEquals("en", DesktopStrings.resolveTag(null, Locale.US))
        assertEquals("en", DesktopStrings.resolveTag("", Locale.forLanguageTag("en-GB")))
        assertEquals("ru", DesktopStrings.resolveTag(null, Locale.forLanguageTag("ru-RU")))
        assertEquals("ru", DesktopStrings.resolveTag(null, Locale.ITALY))
        assertEquals("zh-CN", DesktopStrings.resolveTag("zh-CN", Locale.US))
        assertEquals("zh-CN", DesktopStrings.resolveTag(null, Locale.SIMPLIFIED_CHINESE))
        assertEquals("id", DesktopStrings.resolveTag(null, Locale.forLanguageTag("in-ID")))
        assertEquals("id", DesktopStrings.resolveTag("id", Locale.US))
        assertEquals("de", DesktopStrings.resolveTag("de", Locale.US))
        assertEquals("ja", DesktopStrings.resolveTag("ja", Locale.US))
    }

    @Test
    fun `Android escapes, quotes and whitespace are decoded`() {
        val parsed = DesktopStrings.parse(
            """<resources xmlns:xliff="urn:oasis:names:tc:xliff:document:1.2">
                <string name="plain">  a
                    b  </string>
                <string name="escaped">it\'s \"x\"\nnext\tTab \@ \\</string>
                <string name="quoted">"  keep   spaces "</string>
                <string name="xliff">Count: <xliff:g id="count" example="5">%d</xliff:g></string>
            </resources>""",
        )
        assertEquals("a b", parsed["plain"])
        assertEquals("it's \"x\"\nnext\tTab @ \\", parsed["escaped"])
        assertEquals("  keep   spaces ", parsed["quoted"])
        assertEquals("Count: %d", parsed["xliff"])
        assertEquals("", DesktopStrings.unescape("   "))
        assertEquals("trailing\\", DesktopStrings.unescape("trailing\\"))
    }
}
