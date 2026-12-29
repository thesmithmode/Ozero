package ru.ozero.shared.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RoutingEditorTranslationsTest {
    @Test
    fun `policy labels are translated for every supported language`() {
        val keys = listOf(
            "policy_title", "policy_default", "policy_private", "policy_russia", "policy_full",
            "policy_preset_title", "policy_preset_russia_detail", "policy_preset_full_detail", "policy_replace",
            "policy_preset_changed",
            "policy_loading", "policy_reset", "policy_auto", "policy_direct", "policy_block", "policy_unavailable",
            "preview_title", "preview_input", "preview_desktop_title",
            "preview_desktop_input", "preview_check", "preview_error",
            "preview_invalid", "preview_match", "preview_default", "preview_uncertain", "preview_group",
            "preview_fallback", "check_match", "check_default", "check_priority", "check_missing",
            "check_uncertain", "group_invalid", "group_name_required", "engine_required", "invalid_port",
            "invalid_uid", "invalid_domain", "invalid_suffix", "invalid_cidr",
        )
        val languages = listOf("ru", "en", "zh-CN", "es", "ar", "fr", "hi", "pt", "de", "ja")
        keys.forEach { key ->
            languages.forEach { language ->
                val value = routingEditorText(key, language)
                assertTrue(value.isNotBlank(), "$key $language")
                if (language != "ru") assertFalse(value == routingEditorText(key, "ru"), "$key $language")
            }
        }
        assertEquals("Routing and DNS", routingEditorText("policy_title", "en"))
        assertEquals("Маршрутизация и DNS", routingEditorText("policy_title", "ru"))
    }

    @Test
    fun `remote rule set editor labels and errors are translated`() {
        val keys = listOf(
            "remote_title", "remote_hint", "remote_edit", "remote_remove", "remote_add", "remote_apply",
            "remote_cancel", "remote_id", "remote_domain", "remote_ip", "remote_error_id", "remote_error_url",
            "remote_error_missing", "remote_error_duplicate", "remote_error_limit",
        )
        for (key in keys) {
            val russian = routingEditorText(key, "ru")
            for (language in listOf("en", "zh-CN", "es", "ar", "fr", "hi", "pt", "de", "ja")) {
                val translated = routingEditorText(key, language)
                assertTrue(translated.isNotBlank(), "$key $language")
                assertFalse(translated == russian, "$key $language")
            }
        }
        assertEquals("Custom rule sets", routingEditorText("remote_title", "en"))
    }

    @Test
    fun `routing editor fields use the selected language`() {
        val languages = listOf("ru", "en", "zh-CN", "es", "ar", "fr", "hi", "pt", "de", "ja")
        val keys = listOf(
            "match", "any", "all", "catalog", "search", "domains", "suffixes", "keywords", "regex", "ip", "ports",
            "network", "protocols", "save", "cancel",
        )
        for (key in keys) {
            val russian = routingEditorText(key, "ru")
            for (language in languages) {
                val text = routingEditorText(key, language)
                assertTrue(text.isNotBlank(), "$key $language")
                if (language != "ru") assertFalse(text == russian, "$key $language")
            }
        }
        assertEquals("Search catalog", routingEditorText("search", "en"))
        assertEquals("Katalog durchsuchen", routingEditorText("search", "de"))
        assertEquals("Search catalog", routingEditorText("search", "unknown"))
    }

    @Test
    fun `process and catalog labels are translated for supported languages`() {
        val keys = listOf(
            "catalog_heading", "catalog_selected", "catalog_more", "catalog_none", "process_name", "process_path",
            "process_uid", "package_names", "app_search", "app_selected", "app_none", "app_version",
            "transfer_warning", "export_hide", "export_failed", "export_title", "export_warning", "export_show",
            "close", "json_size", "json_invalid", "json_unsupported",
            "packages_remove", "desktop_only", "desktop_remove", "transfer", "import", "export", "paste", "check",
            "replace_title", "replace_body", "replace_changed", "copied", "copy_failed", "mode_failed",
            "sets", "updated", "packaged", "hide", "show", "updated_count", "update_failed", "updating", "update",
            "summary", "cached", "bundled", "missing", "partial", "cache_full", "dns_provider", "dns_engine",
            "dns_group", "dns_auto", "dns_direct", "dns_tunnel", "dns_auto_direct", "dns_auto_tunnel",
            "dns_restricted", "move_up", "move_down", "engine_missing", "direct_missing",
            "size_unit", "dns_warning", "probe", "probe_details", "probe_conflict", "group_changed",
        )
        for (key in keys) {
            for (language in listOf("en", "zh-CN", "es", "ar", "fr", "hi", "pt", "de", "ja")) {
                assertFalse(routingEditorText(key, language) == routingEditorText(key, "ru"), "$key $language")
            }
        }
        assertEquals("Processes (file name)", routingEditorText("process_name", "en"))
        assertEquals("4 more — refine the search", routingEditorText("catalog_more", "en").replace("{count}", "4"))
    }
}
