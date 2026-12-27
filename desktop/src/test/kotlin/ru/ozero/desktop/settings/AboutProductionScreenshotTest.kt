package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.saveComparisonScreenshot

@OptIn(ExperimentalTestApi::class)
class AboutProductionScreenshotTest {
    @Test
    fun aboutAt360Dp() = runComposeUiTest {
        var backs = 0
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                Box(Modifier.size(360.dp, 640.dp)) {
                    DesktopAboutScreen(appVersionName = "1.2.3", onBack = { backs++ })
                }
            }
        }
        val viewport = onNodeWithTag("about").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        assertEquals(640.dp, size.bottom - size.top)
        onNodeWithText("О приложении").assertIsDisplayed()
        onNodeWithText("Версия 1.2.3").assertIsDisplayed().assertHasNoClickAction()
        onNodeWithText("Telegram-канал Ozero").assertIsDisplayed()
        val channel = hasAnyAncestor(hasTestTag("about_telegram"))
        onAllNodes(channel and hasClickAction()).assertCountEquals(2)
        saveComparisonScreenshot(viewport, "about-production-360.png")
        onNode(hasClickAction() and !channel).performClick()
        runOnIdle { assertEquals(1, backs) }
    }
}
