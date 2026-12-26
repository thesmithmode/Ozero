package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.EngineSettingsComparisonFixture
import ru.ozero.app.ui.UrnetworkBalanceComparisonFixture
import ru.ozero.app.ui.settings.engines.GfVpnAdvancedButton
import ru.ozero.desktop.DesktopHeader
import ru.ozero.desktop.DesktopTab
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.SettingsDestination
import ru.ozero.desktop.desktopScreenTitle
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.saveComparisonScreenshot
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class EngineSettingsSharedScreenshotTest {
    @Test
    fun sharedEngineSettingsAt360Dp() = runComposeUiTest {
        val gf = mutableStateOf("auto")
        val ur = mutableStateOf("auto")
        val fixed = mutableStateOf(false)
        val direct = mutableStateOf(false)
        val region = mutableStateOf(false)
        setContent { OzeroDesktopTheme { EngineSettingsComparisonFixture(gf, ur, fixed, direct, region) } }
        val viewport = onNodeWithTag("engine_settings_360").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        saveComparisonScreenshot(viewport, "engine-settings-shared-360.png")

        onNodeWithTag("gf-mode-whitelist-ru").performClick().assertIsSelected()
        onNodeWithTag("ur-mode-quality").performClick().assertIsSelected()
        onNodeWithTag("urnetwork_toggle_fixed_ip").performClick().assertIsOn()
        onNodeWithTag("ur-region").performClick().assertIsSelected()
    }

    @Test
    fun productionGfVpnAt360Dp() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
                    Column(Modifier.size(360.dp, 640.dp).testTag("gfvpn-production-360")) {
                        DesktopHeader(
                            title = desktopScreenTitle(DesktopTab.Settings, SettingsDestination.GfVpn),
                            actions = { GfVpnAdvancedButton(desktopString("gfvpn_advanced_title")) {} },
                            onBack = {},
                        )
                        DesktopGfVpnSettingsScreen(
                            settings = GfVpnV2Settings(),
                            nodes = emptyList(),
                            latencies = emptyMap(),
                            autoEnabled = false,
                            state = DesktopVpnController.State.STOPPED,
                            actions = DesktopGfVpnActions(),
                            modifier = Modifier.weight(1f),
                            showTitle = false,
                            advanced = false,
                        )
                    }
                }
            }
        }
        val viewport = onNodeWithTag("gfvpn-production-360").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        assertEquals(640.dp, viewport.getUnclippedBoundsInRoot().bottom - viewport.getUnclippedBoundsInRoot().top)
        onNodeWithContentDescription("Дополнительные настройки gfVPN").assertIsDisplayed()
        onNodeWithText("Режим выбора сервера").assertIsDisplayed()
        saveComparisonScreenshot(viewport, "gfvpn-production-360.png")
    }

    @Test
    fun productionFptnAt360Dp() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
                    Column(Modifier.size(360.dp, 640.dp).testTag("fptn-production-360")) {
                        DesktopHeader(
                            title = desktopScreenTitle(DesktopTab.Settings, SettingsDestination.Fptn),
                            onBack = {},
                        )
                        FptnDesktopSettingsScreen(
                            modifier = Modifier.weight(1f),
                            servers = emptyList(),
                            selectedServer = null,
                            sniEditorState = FptnSniEditorUiState(
                                DEFAULT_FPTN_SNI_DOMAIN, DEFAULT_FPTN_SNI_DOMAIN, null,
                            ),
                            sniEditorActions = FptnSniEditorUiActions({}, {}, {}),
                            state = DesktopVpnController.State.STOPPED,
                            operationPending = false,
                            failure = null,
                            onSelectServer = {},
                        )
                    }
                }
            }
        }
        val viewport = onNodeWithTag("fptn-production-360").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        assertEquals(640.dp, viewport.getUnclippedBoundsInRoot().bottom - viewport.getUnclippedBoundsInRoot().top)
        onNodeWithTag("fptn_token_card").assertIsDisplayed()
        saveComparisonScreenshot(viewport, "fptn-production-360.png")
    }

    @Test
    fun sharedUrnetworkBalanceAt360Dp() = runComposeUiTest {
        setContent { OzeroDesktopTheme { UrnetworkBalanceComparisonFixture() } }
        val viewport = onNodeWithTag("urnetwork_balance_360").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        saveComparisonScreenshot(viewport, "urnetwork-balance-shared-360.png")
    }
}
