package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.LanguageScreenTestTags
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.saveComparisonScreenshot

@OptIn(ExperimentalTestApi::class)
class LanguageComparisonScreenshotTest {
    @Test
    fun systemAndRussianSelectionAt360Dp() = runComposeUiTest {
        val selected = mutableStateOf<String?>(null)
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                Box(Modifier.size(360.dp, 640.dp).testTag("language_comparison_viewport")) {
                    DesktopLanguageScreen(currentTag = selected.value, onSelect = { selected.value = it })
                }
            }
        }
        val viewport = onNodeWithTag("language_comparison_viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        assertEquals(640.dp, size.bottom - size.top)
        onNodeWithText("Язык").assertIsDisplayed()
        onNodeWithText("Системный").assertIsDisplayed()
        onNodeWithText("Русский").assertIsDisplayed()
        onNodeWithTag(LanguageScreenTestTags.rowTag(null)).assertIsSelected()
        onNodeWithTag(LanguageScreenTestTags.rowTag("ru")).assertIsNotSelected()
        saveComparisonScreenshot(viewport, "language-system-360.png")
        onNodeWithTag(LanguageScreenTestTags.rowTag("ru")).performClick().assertIsSelected()
        onNodeWithTag(LanguageScreenTestTags.rowTag(null)).assertIsNotSelected()
        runOnIdle { assertEquals("ru", selected.value) }
        saveComparisonScreenshot(viewport, "language-russian-360.png")
    }
}
