package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class SingboxQuickActionTranslationsTest {
    @Test
    fun `quick actions use translated Android resources in every supported language`() {
        val keys = listOf("singbox_actions_section", "singbox_ping_all_button", "singbox_refresh_all_button")
        for (key in keys) {
            val russian = DesktopStrings.get(key, "ru")
            for (tag in DesktopStrings.SUPPORTED_TAGS.filter { it.isNotEmpty() && it != "ru" }) {
                assertFalse(DesktopStrings.get(key, tag) == russian, "$key $tag")
            }
        }
        assertEquals("操作", DesktopStrings.get("singbox_actions_section", "zh-CN"))
        assertEquals("すべて更新", DesktopStrings.get("singbox_refresh_all_button", "ja"))
    }

    @Test
    fun `region controls use the selected language`() {
        val keys = listOf(
            "routing_region_title", "routing_region_none", "routing_region_choose", "routing_region_dialog_title",
            "routing_region_search_hint", "routing_region_no_results", "routing_region_cancel",
        )
        for (key in keys) {
            val russian = DesktopStrings.get(key, "ru")
            for (tag in DesktopStrings.SUPPORTED_TAGS.filter { it.isNotEmpty() && it != "ru" }) {
                assertFalse(DesktopStrings.get(key, tag) == russian, "$key $tag")
            }
        }
        assertEquals("地域を選択", DesktopStrings.get("routing_region_dialog_title", "ja"))
    }
}
