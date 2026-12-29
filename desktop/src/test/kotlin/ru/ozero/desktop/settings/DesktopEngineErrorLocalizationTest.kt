package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class DesktopEngineErrorLocalizationTest {
    @Test
    fun `FPTN and MASQUE errors have translations in all supported languages`() {
        val keys = setOf(
            "desktop_engine_fptn_busy_token", "desktop_engine_fptn_size", "desktop_engine_fptn_scheme",
            "desktop_engine_fptn_invalid", "desktop_engine_fptn_save", "desktop_engine_fptn_file_size",
            "desktop_engine_fptn_file_type", "desktop_engine_fptn_file_encoding", "desktop_engine_fptn_import",
            "desktop_engine_fptn_busy_server", "desktop_engine_fptn_server_save",
            "desktop_engine_fptn_bypass_save", "desktop_engine_fptn_settings_save", "desktop_engine_fptn_load",
            "desktop_engine_fptn_disconnect", "desktop_engine_fptn_sni_invalid", "desktop_engine_fptn_sni_save",
            "desktop_engine_masque_load", "desktop_engine_masque_register", "desktop_engine_masque_delete",
            "desktop_engine_masque_busy", "desktop_engine_masque_transport", "desktop_engine_masque_priority",
        )
        val qualifiers = mapOf(
            "ru" to "values", "en" to "values-en", "zh-CN" to "values-zh-rCN", "es" to "values-es",
            "ar" to "values-ar", "fr" to "values-fr", "hi" to "values-hi", "pt" to "values-pt",
            "de" to "values-de", "ja" to "values-ja",
        )
        qualifiers.forEach { (tag, qualifier) ->
            val stream = requireNotNull(
                javaClass.classLoader.getResourceAsStream(
                    "ozero-android-strings/$qualifier/strings_desktop_engines.xml",
                ),
            )
            val entries = stream.use { DesktopStrings.parse(it.readBytes().decodeToString()) }
            assertEquals(keys, entries.keys, tag)
            entries.forEach { (key, value) ->
                assertTrue(value.isNotBlank(), "$tag: $key")
                assertEquals(value, DesktopStrings.get(key, tag), "$tag: $key")
            }
        }
    }
}
