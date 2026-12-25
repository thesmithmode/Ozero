package ru.ozero.app.ui.settings.engines

import android.app.Application
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.saveComparisonScreenshot

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OperaComparisonScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var view: View

    @Test
    fun operaChoicesAt360Dp() {
        compose.setContent {
            view = LocalView.current
            OperaComparisonFixture()
        }
        val viewport = compose.onNodeWithTag("opera_comparison_viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "opera-shared-360.png") }
        listOf("Europe", "Asia", "Americas").forEach { label ->
            val chip = compose.onNodeWithText(label).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(chip.left >= size.left && chip.right <= size.right)
        }
        compose.onNodeWithText("Asia").performClick().assertIsSelected()
        compose.onNodeWithText("Random").performClick().assertIsSelected()
    }
}
