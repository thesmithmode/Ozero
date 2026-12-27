package ru.ozero.app.ui

import android.app.Application
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.settings.LanguageScreenContent
import ru.ozero.app.ui.settings.LanguageScreenTestTags
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-rRU-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LanguageComparisonScreenshotTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun systemAndRussianSelectionAt360Dp() {
        lateinit var view: View
        val selected = mutableStateOf<String?>(null)
        rule.setContent {
            view = LocalView.current
            OzeroTheme {
                Box(Modifier.size(360.dp, 640.dp).testTag("language_comparison_viewport")) {
                    LanguageScreenContent(currentTag = selected.value, onBack = {}, onSelect = { selected.value = it })
                }
            }
        }
        val viewport = rule.onNodeWithTag("language_comparison_viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        assertEquals(640.dp, size.bottom - size.top)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.onNodeWithText("Язык").assertIsDisplayed()
        rule.onNodeWithText("Системный").assertIsDisplayed()
        rule.onNodeWithText("Русский").assertIsDisplayed()
        rule.onNodeWithTag(LanguageScreenTestTags.rowTag(null)).assertIsSelected()
        rule.onNodeWithTag(LanguageScreenTestTags.rowTag("ru")).assertIsNotSelected()
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "language-system-360.png") }
        rule.onNodeWithTag(LanguageScreenTestTags.rowTag("ru")).performClick().assertIsSelected()
        rule.onNodeWithTag(LanguageScreenTestTags.rowTag(null)).assertIsNotSelected()
        rule.runOnIdle {
            assertEquals("ru", selected.value)
            saveComparisonScreenshot(view, bounds, "language-russian-360.png")
        }
    }
}
