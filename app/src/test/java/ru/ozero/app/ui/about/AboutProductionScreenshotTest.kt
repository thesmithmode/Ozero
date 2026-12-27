package ru.ozero.app.ui.about

import android.app.Application
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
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
import ru.ozero.app.ui.saveComparisonScreenshot
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-rRU-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AboutProductionScreenshotTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun aboutAt360Dp() {
        lateinit var view: View
        var backs = 0
        rule.setContent {
            view = LocalView.current
            OzeroTheme(darkTheme = true) {
                Box(Modifier.size(360.dp, 640.dp)) {
                    AboutScreen(appVersionName = "1.2.3", onBack = { backs++ })
                }
            }
        }
        val viewport = rule.onNodeWithTag("about").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        assertEquals(640.dp, size.bottom - size.top)
        rule.onNodeWithText("О приложении").assertIsDisplayed()
        rule.onNodeWithText("Версия 1.2.3").assertIsDisplayed().assertHasNoClickAction()
        rule.onNodeWithText("Telegram-канал Ozero").assertIsDisplayed()
        val channel = hasAnyAncestor(hasTestTag("about_telegram"))
        rule.onAllNodes(channel and hasClickAction()).assertCountEquals(2)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "about-production-360.png") }
        rule.onNode(hasClickAction() and !channel).performClick()
        rule.runOnIdle { assertEquals(1, backs) }
    }
}
