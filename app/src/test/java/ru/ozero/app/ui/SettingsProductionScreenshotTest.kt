package ru.ozero.app.ui

import android.app.Application
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.settings.SettingsScreen
import ru.ozero.app.ui.settings.SettingsTestTags
import ru.ozero.app.ui.settings.SettingsViewModel
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.TrafficMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-rRU-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsProductionScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun russianOverviewScrollsFromAutomaticTunToEnginesAndLanguage() {
        val initial = SettingsModel.DEFAULT.copy(
            appMode = AppMode.EXPERT,
            manualEngine = null,
            trafficMode = TrafficMode.TUN,
            ipv6Enabled = false,
            autoStart = false,
            killswitchEnabled = true,
            alwaysOnBannerDismissed = true,
            uiLocaleTag = "ru",
        )
        val repository = mockk<SettingsRepository> { every { settings } returns flowOf(initial) }
        val model = rule.runOnUiThread { SettingsViewModel(repository) }
        val routes = mutableListOf<String>()
        lateinit var view: View
        try {
            rule.setContent {
                view = LocalView.current
                OzeroTheme {
                    Box(Modifier.size(360.dp, 640.dp).testTag("settings_production_viewport")) {
                        SettingsScreen(
                            onBack = { routes += "back" },
                            onOpenAllowedApps = { routes += "apps" },
                            onOpenServers = { routes += "servers" },
                            onOpenWarpSettings = { routes += "warp" },
                            onOpenLanguage = { routes += "language" },
                            viewModel = model,
                        )
                    }
                }
            }
            val viewport = rule.onNodeWithTag("settings_production_viewport").assertIsDisplayed()
            val size = viewport.getUnclippedBoundsInRoot()
            assertEquals(360.dp, size.right - size.left)
            assertEquals(640.dp, size.bottom - size.top)
            rule.onNodeWithText("Настройки").assertIsDisplayed()
            rule.onNodeWithTag(SettingsTestTags.TRAFFIC_MODE_TUN).assertIsDisplayed().assertIsSelected()
            rule.onNodeWithTag(SettingsTestTags.MANUAL_ENGINE_AUTO).assertIsSelected()
            val list = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
            list.performScrollToIndex(2)
            for (tag in listOf("settings_byedpi_engine_row", "settings_urnetwork_row", "settings_warp_row")) {
                rule.onNodeWithTag(tag).assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            }
            rule.onNodeWithTag("settings_masque_row").assertDoesNotExist()
            val bounds = viewport.fetchSemanticsNode().boundsInRoot
            rule.runOnIdle { saveComparisonScreenshot(view, bounds, "settings-production-360.png") }
            rule.onNodeWithTag("settings_warp_row").performClick()
            list.performScrollToNode(hasTestTag(SettingsTestTags.LANGUAGE_ROW))
            rule.onNodeWithTag(SettingsTestTags.LANGUAGE_ROW).assertIsDisplayed().assertIsEnabled()
                .assertTextContains("Язык").assertTextContains("Русский").assertHasClickAction().performClick()
            rule.onNodeWithTag(SettingsTestTags.BACK).assertContentDescriptionEquals("Назад")
                .assertIsDisplayed().assertHasClickAction().performClick()
            rule.runOnIdle { assertEquals(listOf("warp", "language", "back"), routes) }
        } finally {
            model.viewModelScope.cancel()
        }
    }
}
