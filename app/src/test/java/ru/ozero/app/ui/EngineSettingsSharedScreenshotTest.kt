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
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
import ru.ozero.app.ui.settings.engines.FptnEngineSettingsScreen
import ru.ozero.app.ui.settings.engines.FptnEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.FptnSettingsUiState
import ru.ozero.app.ui.settings.engines.GfVpnSettingsScreen
import ru.ozero.app.ui.settings.engines.GfVpnSettingsViewModel
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.settings.SettingsModel

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EngineSettingsSharedScreenshotTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun sharedEngineSettingsAt360Dp() {
        lateinit var view: View
        val gf = mutableStateOf("auto")
        val ur = mutableStateOf("auto")
        val fixed = mutableStateOf(false)
        val direct = mutableStateOf(false)
        val region = mutableStateOf(false)
        rule.setContent {
            view = LocalView.current
            EngineSettingsComparisonFixture(gf, ur, fixed, direct, region)
        }
        val viewport = rule.onNodeWithTag("engine_settings_360").assertIsDisplayed()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "engine-settings-shared-360.png") }
        rule.onNodeWithTag("gf-mode-whitelist-ru").performClick().assertIsSelected()
        rule.onNodeWithTag("ur-mode-quality").performClick().assertIsSelected()
        rule.onNodeWithTag("urnetwork_toggle_fixed_ip").performClick().assertIsOn()
        rule.onNodeWithTag("ur-region").performClick().assertIsSelected()
    }

    @Test
    fun productionGfVpnAt360Dp() {
        lateinit var view: View
        val model = mockk<GfVpnSettingsViewModel>(relaxed = true) {
            every { settings } returns MutableStateFlow(SettingsModel.DEFAULT)
            every { editable } returns MutableStateFlow(true)
        }
        rule.setContent {
            view = LocalView.current
            OzeroTheme {
                Box(Modifier.size(360.dp, 640.dp).testTag("gfvpn-production-360")) {
                    GfVpnSettingsScreen(onBack = {}, onOpenSplitTunnel = {}, viewModel = model)
                }
            }
        }
        val viewport = rule.onNodeWithTag("gfvpn-production-360").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        assertEquals(640.dp, viewport.getUnclippedBoundsInRoot().bottom - viewport.getUnclippedBoundsInRoot().top)
        rule.onNodeWithContentDescription("Дополнительные настройки gfVPN").assertIsDisplayed()
        rule.onNodeWithText("Режим выбора сервера").assertIsDisplayed()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "gfvpn-production-360.png") }
    }

    @Test
    fun productionFptnAt360Dp() {
        lateinit var view: View
        var backs = 0
        val model = mockk<FptnEngineSettingsViewModel>(relaxed = true) {
            every { uiState } returns MutableStateFlow(FptnSettingsUiState())
        }
        rule.setContent {
            view = LocalView.current
            OzeroTheme {
                Box(Modifier.size(360.dp, 640.dp).testTag("fptn-production-360")) {
                    FptnEngineSettingsScreen(onBack = { backs++ }, viewModel = model)
                }
            }
        }
        val viewport = rule.onNodeWithTag("fptn-production-360").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        assertEquals(640.dp, viewport.getUnclippedBoundsInRoot().bottom - viewport.getUnclippedBoundsInRoot().top)
        rule.onNodeWithTag("fptn_token_card").assertIsDisplayed()
        rule.onNodeWithTag("fptn_about_card").assertDoesNotExist()
        rule.onNodeWithText("Импортировать токен").assertDoesNotExist()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "fptn-production-360.png") }
        rule.onNodeWithTag("fptn_bypass_card").performScrollTo().performClick()
        rule.onNodeWithTag("fptn_sni_field").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("fptn_sni_reset").assertIsEnabled()
        rule.onNodeWithTag("fptn_sni_save").assertIsEnabled()
        rule.onNodeWithTag("fptn_close").performScrollTo().performClick()
        rule.onNodeWithTag("fptn_back").performClick()
        rule.runOnIdle { assertEquals(1, backs) }
    }

    @Test
    fun sharedUrnetworkBalanceAt360Dp() {
        lateinit var view: View
        rule.setContent {
            view = LocalView.current
            UrnetworkBalanceComparisonFixture()
        }
        val viewport = rule.onNodeWithTag("urnetwork_balance_360").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "urnetwork-balance-shared-360.png") }
    }
}
