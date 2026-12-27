package ru.ozero.shared.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RoutingEditorTranslationsTest {
    @Test
    fun `routing editor fields use the selected language`() {
        val languages = listOf("ru", "en", "zh-CN", "es", "ar", "fr", "hi", "pt", "de", "ja")
        val keys = listOf("match", "any", "all", "catalog", "search", "domains", "suffixes", "keywords", "regex", "ip", "ports", "network", "protocols", "save", "cancel")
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
}
