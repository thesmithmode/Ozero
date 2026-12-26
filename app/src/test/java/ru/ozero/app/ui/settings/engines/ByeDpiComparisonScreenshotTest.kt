package ru.ozero.app.ui.settings.engines

import android.app.Application
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.saveComparisonScreenshot

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ByeDpiComparisonScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var view: View

    @Test
    fun bothModesAt360Dp() {
        compose.setContent {
            view = LocalView.current
            ByeDpiComparisonFixture(
                stringResource(R.string.byedpi_mode_title),
                stringResource(R.string.byedpi_mode_segment_ui),
                stringResource(R.string.byedpi_mode_segment_cmd),
            ) { androidByeDpiUiLabels(it) }
        }
        val viewport = compose.onNodeWithTag("byedpi_comparison_viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("byedpi_mode_ui_segment").assertIsSelected()
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "byedpi-simple-360.png") }
        compose.onNodeWithTag("byedpi_mode_cmd_segment").performClick().assertIsSelected()
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "byedpi-command-360.png") }
    }
}
