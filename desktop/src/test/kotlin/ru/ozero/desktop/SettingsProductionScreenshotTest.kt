package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.SettingsTestTags

@OptIn(ExperimentalTestApi::class)
class SettingsProductionScreenshotTest {
    @Test
    fun russianOverviewScrollsFromAutomaticTunToEnginesAndLanguage() = runComposeUiTest {
        val scroll = LazyListState()
        val routes = mutableListOf<SettingsDestination>()
        var exits = 0
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                Box(Modifier.size(360.dp, 640.dp).testTag("settings_production_viewport")) {
                    SettingsPage(
                        scrollState = scroll,
                        appearance = DesktopSettingsAppearance(languageTag = "ru"),
                        manualEngineId = null,
                        onManualEngineSelect = { error("Unexpected engine change") },
                        autoStartEnabled = false,
                        autoStartUnavailableReason = null,
                        autoStartError = null,
                        onAutoStartToggle = { error("Unexpected auto-start change") },
                        networkSettings = DesktopNetworkSettings(
                            ipv6 = DesktopIpv6Settings(enabled = false, available = true, onToggle = {}),
                            dnsPresetId = "cf",
                            gfVpnSupported = true,
                        ),
                        preferencesError = null,
                        onBack = { exits++ },
                        onOpenSplitTunnel = { error("Unexpected split tunnel navigation") },
                        onNavigate = routes::add,
                    )
                }
            }
        }
        val viewport = onNodeWithTag("settings_production_viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        assertEquals(640.dp, size.bottom - size.top)
        onNodeWithText("Настройки").assertIsDisplayed()
        onNodeWithTag("desktop-settings-traffic-tun").assertIsDisplayed().assertIsSelected()
        onNodeWithTag("desktop-settings-engine-auto").assertIsSelected()
        val list = onNodeWithTag(DesktopSettingsNavTestTags.SCROLL_CONTAINER)
        list.performScrollToIndex(2)
        for (tag in listOf("settings_byedpi_engine_row", "settings_urnetwork_row", "settings_warp_row")) {
            onNodeWithTag(tag).assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        }
        onNodeWithTag("settings_masque_row").assertDoesNotExist()
        saveComparisonScreenshot(viewport, "settings-production-360.png")
        onNodeWithTag("settings_warp_row").performClick()
        list.performScrollToNode(hasTestTag(DesktopSettingsNavTestTags.LANGUAGE))
        onNodeWithTag(DesktopSettingsNavTestTags.LANGUAGE).assertIsDisplayed().assertIsEnabled()
            .assertTextContains("Язык").assertTextContains("Русский").assertHasClickAction().performClick()
        onNodeWithTag(SettingsTestTags.BACK).assertContentDescriptionEquals("Назад")
            .assertIsDisplayed().assertHasClickAction().performClick()
        runOnIdle {
            assertEquals(listOf(SettingsDestination.Warp, SettingsDestination.Language), routes)
            assertEquals(1, exits)
        }
    }
}
