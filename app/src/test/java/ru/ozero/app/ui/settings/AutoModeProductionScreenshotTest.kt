package ru.ozero.app.ui.settings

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
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-rRU-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AutoModeProductionScreenshotTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun manualModeWithSeparateTransportsAt360Dp() {
        lateinit var view: View
        val settings = SettingsModel.DEFAULT.copy(
            manualEngine = EngineId.FPTN,
            engineAutoPriority = listOf(EngineId.WARP, EngineId.FPTN, EngineId.MASQUE, EngineId.SINGBOX),
        )
        val model = mockk<SettingsViewModel>(relaxed = true) {
            every { uiState } returns MutableStateFlow<SettingsUiState>(SettingsUiState.Content(settings))
        }
        rule.setContent {
            view = LocalView.current
            OzeroTheme {
                Box(Modifier.size(360.dp, 640.dp).testTag("auto-mode-viewport")) {
                    AutoModeSettingsScreen(onBack = {}, viewModel = model)
                }
            }
        }
        val viewport = rule.onNodeWithTag("auto-mode-viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        assertEquals(640.dp, size.bottom - size.top)
        rule.onNodeWithText("Auto-режим").assertIsDisplayed()
        rule.onNodeWithTag(SettingsTestTags.AUTO_MODE_INACTIVE_WARNING).assertIsDisplayed()
        rule.onNodeWithText("1. WARP").assertIsDisplayed()
        rule.onNodeWithText("3. WARP (MASQUE)").assertIsDisplayed()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "auto-mode-production-360.png") }
    }
}
