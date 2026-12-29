package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import java.util.Locale
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction

@OptIn(ExperimentalTestApi::class)
class DesktopProcessPickerLocalizationTest {
    @Test
    fun `process picker displays shared resource translations in every supported language`() = runComposeUiTest {
        val language = mutableStateOf("ru")
        val draft = DesktopRoutingGroupDraft(RoutingGroup("id", "Work", false, RoutingGroupAction.Block))
        setContent {
            OzeroDesktopTheme(languageTag = language.value) {
                Column { DesktopProcessFields(draft, { emptyList() }, {}) }
            }
        }
        onNodeWithText(DesktopStrings.get("desktop_process_pick", "ru")).performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithText(DesktopStrings.getExact("desktop_process_no_results", "ru"))
                .fetchSemanticsNodes().isNotEmpty()
        }
        DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).forEach { tag ->
            runOnIdle { language.value = tag }
            listOf("desktop_process_search_reset", "desktop_process_selection_clear", "desktop_process_no_results")
                .forEach { key -> onNodeWithText(DesktopStrings.getExact(key, tag)).assertExists() }
            val count = DesktopStrings.getExact("desktop_process_selected_count", tag)
            onNodeWithText(String.format(Locale.forLanguageTag(tag), count, 0)).assertExists()
        }
    }
}
