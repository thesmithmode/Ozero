package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class RoutingGroupEditResourceTest {
    @Test
    fun `group edit label exists in every supported language`() {
        val expected = mapOf(
            "values" to "Редактировать", "values-en" to "Edit", "values-zh-rCN" to "编辑",
            "values-es" to "Editar", "values-ar" to "تعديل", "values-fr" to "Modifier",
            "values-hi" to "संपादित करें", "values-pt" to "Editar", "values-de" to "Bearbeiten",
            "values-ja" to "編集",
        )
        expected.forEach { (qualifier, text) ->
            val path = "ozero-android-strings/$qualifier/strings_routing_groups.xml"
            val xml = requireNotNull(javaClass.classLoader.getResourceAsStream(path))
                .bufferedReader().use { it.readText() }
            assertEquals(text, DesktopStrings.parse(xml)["routing_group_edit"], qualifier)
        }
    }
}
