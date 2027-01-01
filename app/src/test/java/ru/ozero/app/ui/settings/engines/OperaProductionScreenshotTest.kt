package ru.ozero.app.ui.settings.engines

import android.app.Application
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.saveComparisonScreenshot
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.settings.SettingsModel

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-rRU-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OperaProductionScreenshotTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun emptyEuropeanServerListAt360Dp() {
        lateinit var view: View
        val model = mockk<OperaEngineSettingsViewModel>(relaxed = true) {
            every { saveFailure } returns MutableStateFlow(null)
            every { settings } returns MutableStateFlow(SettingsModel.DEFAULT.copy(engineAutoPriority = emptyList()))
            every { servers } returns MutableStateFlow(OperaEngineSettingsViewModel.ServerListState(region = "EU"))
        }
        rule.setContent {
            view = LocalView.current
            OzeroTheme {
                Box(Modifier.size(360.dp, 640.dp).testTag("opera-production-viewport")) {
                    OperaEngineSettingsScreen(onBack = {}, viewModel = model)
                }
            }
        }
        val viewport = rule.onNodeWithTag("opera-production-viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        assertEquals(640.dp, size.bottom - size.top)
        rule.onNodeWithText("Opera Proxy").assertIsDisplayed()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "opera-production-360.png") }
    }
}
